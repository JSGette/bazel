"""Strict offline reader/oracle for the scoped native JVM timing protocol.

Native timestamps stay in System.nanoTime's JVM-local domain. Payload self-starts
and cgroup/coordinator timestamps are never subtracted from them. A complete footer
is necessary but insufficient: only the expected final published path, matching
invocation ID, successful command and complete declared lifecycle qualify.
"""

from dataclasses import asdict, dataclass
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat
import struct
import uuid


MAGIC = 0x53574E54
VERSION = 1
CLOCK = "java.lang.System.nanoTime:JVM-local"
FINAL_NAME = "native-timing-v4.trace"
MAX_BYTES = 8 * 1024**2
MAX_RECORDS = 4096
MAX_FRAME = 16384
EVENTS = (
    "ROOT_DEMAND", "DEPENDENCY_DEMAND", "DEPENDENCY_REGISTRATION", "COMPUTE_ATTEMPT",
    "ACTION_BINDING", "EXECUTION_OWNER_SELECTION", "ACTION_CACHE_HIT", "ACTION_CACHE_MISS",
    "SPAWN_STRATEGY_ENTER", "SPAWN_CACHE_HIT", "RUNNER_DISPATCH",
    "SANDBOX_HELPER_LAUNCH_BEGIN", "SANDBOX_HELPER_LAUNCH_RETURN",
)
SPAWN_EVENTS = frozenset(EVENTS[8:])
RELATED_EVENTS = frozenset(("ACTION_BINDING", "EXECUTION_OWNER_SELECTION"))
DEMANDS = frozenset(("ROOT_DEMAND", "DEPENDENCY_DEMAND"))


def require(condition, message):
    if not condition:
        raise ValueError(message)


@dataclass(frozen=True)
class Identity:
    kind: int
    label: tuple = ()
    configuration: str | None = None
    platform: tuple = ()
    transition: bool = False
    index: int = 0
    shareable: bool = False


@dataclass(frozen=True)
class Event:
    kind: str
    nanos: int
    thread: int
    spawn: int
    runner: str
    identity: Identity
    related: Identity | None = None


@dataclass(frozen=True)
class Trace:
    invocation: str
    start: int
    end: int
    events: tuple


class Reader:
    def __init__(self, data):
        self.stream = io.BytesIO(data)
        self.size = len(data)

    def take(self, count):
        require(0 <= count <= self.size - self.stream.tell(), "Truncated native trace")
        return self.stream.read(count)

    def number(self, format):
        return struct.unpack(">" + format, self.take(struct.calcsize(">" + format)))[0]

    def boolean(self):
        value = self.number("B")
        require(value in (0, 1), "Noncanonical native trace boolean")
        return bool(value)

    def header_text(self):
        # Production writeUTF header fields are UUID and a fixed ASCII clock name. Do not silently
        # interpret arbitrary Java modified UTF-8 as UTF-8 or accept alternative encodings.
        data = self.take(self.number("H"))
        require(all(0 < value < 128 for value in data), "Non-ASCII native trace header")
        return data.decode("ascii")

    def text(self):
        count = self.number("i")
        require(0 <= count <= MAX_FRAME, "Invalid native trace text length")
        try:
            return self.take(count).decode("utf-8", errors="strict")
        except UnicodeDecodeError as error:
            raise ValueError("Malformed native trace UTF-8") from error

    def label(self):
        result = (self.text(), self.text(), self.text())
        require(result[2] and all("\x00" not in part for part in result), "Invalid native label")
        return result

    def identity(self):
        kind = self.number("B")
        require(kind in (1, 2), "Unsupported native action-owner tag")
        label, config, platform, transition = (), None, (), False
        if kind == 1:
            label = self.label()
            config = self.text() if self.boolean() else None
            require(config is None or re.fullmatch("[0-9a-f]{64}", config),
                    "Invalid native configuration checksum")
            platform = self.label() if self.boolean() else ()
            transition = self.boolean()
            require(config is not None or transition, "Final configuration flag on null configuration")
        index, shareable = self.number("i"), self.boolean()
        require(index >= 0, "Negative native action index")
        if kind == 2:
            require(index == 0 and not shareable, "Unknown workspace-status action identity")
        return Identity(kind, label, config, platform, transition, index, shareable)

    def exhausted(self):
        return self.stream.tell() == self.size


def parse(data, invocation):
    require(isinstance(data, bytes) and len(data) <= MAX_BYTES, "Native trace exceeds offline byte cap")
    require(str(uuid.UUID(invocation)) == invocation, "Expected invocation must be canonical UUID")
    reader = Reader(data)
    require(reader.number("I") == MAGIC and reader.number("i") == VERSION,
            "Unknown native trace format")
    require(reader.header_text() == invocation, "Native trace belongs to a different invocation")
    require(reader.header_text() == CLOCK, "Unqualified native clock domain")
    start = reader.number("q")
    events = []
    while True:
        length = reader.number("i")
        if length == -1:
            break
        require(0 < length <= MAX_FRAME, "Invalid native trace frame length")
        require(len(events) < MAX_RECORDS, "Native trace exceeds offline record cap")
        frame = Reader(reader.take(length))
        ordinal = frame.number("B")
        require(ordinal < len(EVENTS), "Unknown native event")
        kind = EVENTS[ordinal]
        nanos, thread, spawn = frame.number("q"), frame.number("q"), frame.number("i")
        runner = frame.text()
        identity = frame.identity()
        related = frame.identity() if frame.boolean() else None
        require(frame.exhausted(), "Trailing native frame bytes")
        require(thread > 0, "Invalid native thread identity")
        require((related is not None) == (kind in RELATED_EVENTS), "Missing or unexpected native relation")
        if kind in SPAWN_EVENTS:
            require(spawn >= 0 and runner == "linux-sandbox", "Unsupported native runner/spawn identity")
        else:
            require(spawn == -1 and not runner, "Non-spawn event has dispatch fields")
        events.append(Event(kind, nanos, thread, spawn, runner, identity, related))
    require(reader.boolean(), "Native trace overflow/unsupported event/writer failure footer")
    require(reader.number("q") == len(events), "Native footer record count differs")
    end = reader.number("q")
    require(reader.exhausted(), "Trailing native trace bytes")
    require(0 <= end - start <= 180 * 10**9, "Native observation outside registered bounded duration")
    require(all(start <= event.nanos <= end for event in events), "Native event outside observation cut")
    # Producers timestamp before queue insertion. Queue order is not a causal timestamp order.
    return Trace(invocation, start, end, tuple(sorted(events, key=lambda event: event.nanos)))


def _before(events, kind, event):
    return [item for item in events if item.kind == kind and item.thread == event.thread
            and item.nanos <= event.nanos]


def analyze_lifecycles(trace):
    """Preserve exact identities and explicit selections; never infer aliases from output owners."""
    groups = {}
    for event in trace.events:
        groups.setdefault(event.identity, []).append(event)
    states = {}
    for identity, events in groups.items():
        demands = [event for event in events if event.kind in DEMANDS]
        computes = [event for event in events if event.kind == "COMPUTE_ATTEMPT"]
        bindings = [event for event in events if event.kind == "ACTION_BINDING"]
        decisions = [event for event in events if event.kind in ("ACTION_CACHE_HIT", "ACTION_CACHE_MISS")]
        selections = [event for event in events if event.kind == "EXECUTION_OWNER_SELECTION"]
        nonrequests = [event for event in events if event.kind not in DEMANDS
                       and event.kind != "DEPENDENCY_REGISTRATION"]
        # Spawn observations are keyed by primary-output owner. They are related to the exact
        # selected request below, not treated as proof that this output owner was requested.
        own = [event for event in nonrequests if event.kind not in SPAWN_EVENTS]
        if own:
            require(demands and computes, "Missing demand/compute for native requested lifecycle")
            require(demands[0].nanos <= computes[0].nanos, "Compute preceded native demand")
            require(bindings, "Missing action binding (including unsupported remote-analysis early return)")
            for event in bindings:
                require(_before(events, "COMPUTE_ATTEMPT", event), "Binding lacks same-thread compute attempt")
            for event in decisions + selections:
                preceding = _before(events, "ACTION_BINDING", event)
                attempts = _before(events, "COMPUTE_ATTEMPT", event)
                require(preceding and attempts and preceding[-1].nanos >= attempts[-1].nanos,
                        "Decision/selection lacks requested action binding for its compute attempt")
            require(decisions or selections, "Missing accepted cache decision or selected execution owner")
            require(max(event.nanos for event in decisions + selections) >= computes[-1].nanos,
                    "Final compute attempt lacks accepted cache decision or selection")
            require(len(decisions) <= 1, "Multiple cache decisions/rewinds outside registered cohort")
            require(len({event.related for event in bindings}) == 1,
                    "Action output-owner binding changed within invocation")
            require(len({event.related for event in selections}) <= 1,
                    "Physical owner changed/rewind outside registered cohort")
            if decisions and decisions[0].kind == "ACTION_CACHE_HIT":
                require(not selections, "Accepted cache hit also selects physical execution")
            else:
                require(selections, "Cache miss lacks explicit physical owner selection")
        states[identity] = {"events": events, "demands": demands, "computes": computes,
                            "bindings": bindings, "decisions": decisions, "selections": selections,
                            "spawns": []}

    # Assign each spawn to the one self-selected execution request on that thread. This is needed
    # when an action representation's primary generating owner differs from the request key.
    spawns = {}
    for event in trace.events:
        if event.kind in SPAWN_EVENTS:
            spawns.setdefault(event.spawn, []).append(event)
    for spawn_id, events in spawns.items():
        require(len({event.identity for event in events}) == 1, "Spawn identity was conflated across owners")
        require(len({event.thread for event in events}) == 1, "Asynchronous runner thread transfer is unqualified")
        kinds = [event.kind for event in events]
        require(kinds == ["SPAWN_STRATEGY_ENTER", "RUNNER_DISPATCH",
                          "SANDBOX_HELPER_LAUNCH_BEGIN", "SANDBOX_HELPER_LAUNCH_RETURN"],
                "Missing/duplicate/out-of-order native dispatch/helper endpoint or spawn cache hit")
        begin = events[0]
        candidates = []
        for identity, state in states.items():
            if not state["bindings"] or state["bindings"][0].related != begin.identity:
                continue
            candidates.extend((selection.nanos, identity) for selection in state["selections"]
                              if selection.related == identity and selection.thread == begin.thread
                              and selection.nanos <= begin.nanos)
        require(candidates, "Dispatch lacks an exact self-selected physical execution owner")
        latest = max(time for time, unused in candidates)
        owners = {identity for time, identity in candidates if time == latest}
        require(len(owners) == 1, "Ambiguous native spawn owner selection")
        owner = next(iter(owners))
        states[owner]["spawns"].append({"id": spawn_id, "output_owner": asdict(begin.identity),
            "strategy_enter_ns": events[0].nanos, "runner_dispatch_ns": events[1].nanos,
            "helper_launch_begin_ns": events[2].nanos, "helper_launch_return_ns": events[3].nanos})

    reports = []
    for identity, state in states.items():
        if not state["demands"] and not state["computes"]:
            # An output-owner identity used only by spawn metadata is accounted by its selected
            # request. A registration without demand is not invented as a cache hit or execution.
            if any(event.kind == "DEPENDENCY_REGISTRATION" for event in state["events"]):
                reports.append({"identity": asdict(identity), "outcome": "registration_without_demand"})
            continue
        decisions, selections, spawns = state["decisions"], state["selections"], state["spawns"]
        first = state["demands"][0].nanos if state["demands"] else None
        selected = selections[0].related if selections else None
        if selected is not None:
            require(selected in states, "Selected physical owner has no native lifecycle")
            winner = states[selected]
            require(winner["decisions"] and winner["decisions"][0].kind == "ACTION_CACHE_MISS",
                    "Selected owner lacks its own accepted cache miss")
            require(winner["selections"] and all(e.related == selected for e in winner["selections"]),
                    "Missing self-selection or cyclic/conflated native alias relation")
            require(not spawns or selected == identity, "A shared alias also dispatches physical work")
        if not state["computes"]:
            outcome = "demand_without_compute"
        elif decisions and decisions[0].kind == "ACTION_CACHE_HIT":
            outcome = "accepted_cache_hit"
        elif selected != identity:
            outcome = "shared_selection"
        elif spawns:
            outcome = "local_sandbox_dispatch"
        else:
            outcome = "nonspawn_execution_selection"
        report = {"identity": asdict(identity), "outcome": outcome,
            "request_count": len(state["demands"]), "compute_attempts": len(state["computes"]),
            "restarted_compute_attempts": max(0, len(state["computes"]) - 1),
            "first_demand_ns": first,
            "first_compute_ns": state["computes"][0].nanos if state["computes"] else None,
            "output_owner": asdict(state["bindings"][0].related) if state["bindings"] else None,
            "cache_decision": decisions[0].kind if decisions else None,
            "cache_decision_ns": decisions[0].nanos if decisions else None,
            "selected_owner": asdict(selected) if selected else None, "spawns": spawns,
            "clock_domain": CLOCK, "payload_exec_start_ns": None,
            "native_to_payload_latency_ns": None}
        if decisions:
            report["demand_to_cache_decision_ns"] = decisions[0].nanos - first
        if spawns:
            report["demand_to_first_dispatch_ns"] = spawns[0]["runner_dispatch_ns"] - first
        reports.append(report)
    return reports


def fixture_oracle(trace, identities):
    """Exact cold four-genrule closure; workspace status is an explicit optional nonspawn singleton."""
    expected = {(1, ("", "", "action_" + identity), 0) for identity in identities}
    require(len(expected) == len(identities) == 4, "V4 requires exactly four distinct fixture actions")
    # Reject unknown closure/identity expansion before the per-action relationship analysis. These
    # fixed-input limits bound offline work too; they are not claims about retained native graph RAM.
    representatives = {}
    counts = {}
    for event in trace.events:
        for identity in (event.identity, event.related):
            if identity is None or identity.kind == 2:
                continue
            selector = (identity.kind, identity.label, identity.index)
            require(selector in expected, "Unexpected/ambiguous configured action identity")
            require(representatives.setdefault(selector, identity) == identity,
                    "Unexpected/ambiguous configured action identity")
        counts[event.identity] = counts.get(event.identity, 0) + 1
        require(counts[event.identity] <= 512, "Native fixture per-identity event cap exceeded")
    reports = analyze_lifecycles(trace)
    seen = set()
    auxiliary = []
    for report in reports:
        identity = report["identity"]
        selector = (identity["kind"], tuple(identity["label"]), identity["index"])
        if identity["kind"] == 2:
            require(report["outcome"] == "nonspawn_execution_selection"
                    and report["cache_decision"] == "ACTION_CACHE_MISS",
                    "Unqualified workspace-status lifecycle")
            auxiliary.append(report)
            continue
        require(selector in expected and selector not in seen, "Unexpected/ambiguous configured action identity")
        require(identity["shareable"] and identity["configuration"] is not None,
                "Unexpected genrule configuration/shareability")
        require(report["outcome"] == "local_sandbox_dispatch"
                and report["cache_decision"] == "ACTION_CACHE_MISS"
                and len(report["spawns"]) == 1, "Missing cold genrule lifecycle or unsupported alias/cache/extra spawn")
        require(report["output_owner"] == identity and report["selected_owner"] == identity,
                "Unexpected alias in the fixed distinct-output genrule fixture")
        seen.add(selector)
    require(seen == expected, "Missing required native fixture action lifecycle")
    require(len(auxiliary) <= 1, "Duplicate workspace-status identity")
    return {"status": "PASS", "required_actions": 4, "covered_actions": len(seen),
            "physical_spawns": 4, "auxiliary_nonspawn_actions": len(auxiliary),
            "record_count": len(trace.events), "actions": reports,
            "clock_domain": CLOCK, "cross_clock_alignment": "UNQUALIFIED",
            "payload_exec_start_scope": "Separate Python payload self-start; not sandbox helper launch",
            "demand_without_compute_policy": "Distinct from compute restart; rejected in this application-cold cohort",
            "result_availability_scope": "Payload output/client-return oracle; no native value-publication timestamp",
            "all_native_endpoints_qualified": False}


def validate_published(root, invocation, identities, command_returncode):
    require(command_returncode == 0, "Native evidence command did not succeed")
    root = Path(root)
    path = root / FINAL_NAME
    require(not path.is_symlink(), "Native evidence final path is a symlink")
    before = path.stat()
    require(stat.S_ISREG(before.st_mode) and before.st_nlink == 1,
            "Native evidence must be a separately published regular final file")
    require(0 < before.st_size <= MAX_BYTES, "Native trace exceeds offline byte cap")
    require(not any(root.glob(FINAL_NAME + ".partial.*")), "Unretired partial native evidence")
    descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    with os.fdopen(descriptor, "rb") as stream:
        opened = os.fstat(stream.fileno())
        require((opened.st_dev, opened.st_ino) == (before.st_dev, before.st_ino),
                "Native evidence replaced before open")
        data = stream.read(MAX_BYTES + 1)
    after = path.stat()
    require((before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns) ==
            (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns), "Native evidence changed while reading")
    result = fixture_oracle(parse(data, invocation), identities)
    result.update(final_path=str(path), final_published=True, command_returncode=0,
                  invocation_id=invocation, sha256=hashlib.sha256(data).hexdigest(), bytes=len(data))
    return result


def attach_payloads(evidence, outputs):
    """Correlate exact action identities without treating the two clock domains as identical."""
    actions = {report["identity"]["label"][2].removeprefix("action_"): report["identity"]
               for report in evidence["actions"] if report["identity"]["kind"] == 1}
    require(len(outputs) == len(actions) == 4, "Missing payload start/finish coverage")
    payloads = []
    seen = set()
    for output in outputs:
        identity = output.get("identity")
        require(identity in actions and identity not in seen, "Payload/native action correlation differs")
        seen.add(identity)
        start, end = output.get("started_monotonic_ns"), output.get("finished_monotonic_ns")
        require(type(start) is int and type(end) is int and 0 < start <= end,
                "Missing or invalid actual payload self-start/finish")
        require(len(output.get("children", [])) == 3, "Missing payload helper accounting")
        payloads.append({"fixture_identity": identity, "native_identity": actions[identity],
            "started_monotonic_ns": start, "finished_monotonic_ns": end,
            "clock_domain": "Python time.monotonic_ns:external-coordinator-domain",
            "endpoint_scope": "First Python payload instruction after imports; not execve or worker start",
            "helpers": 3, "native_to_payload_latency_ns": None})
    evidence["payloads"] = payloads
    return evidence


def recheck_run(root, invocation):
    """Reread retained raw run evidence; no process, build, cgroup or clock manipulation."""
    import qualify_bazel_cgroups as native

    root = Path(root)
    manifest = json.loads((root / "run.json").read_text())
    control = json.loads((root / "control-result.json").read_text())
    require(manifest.get("native_invocation_id") == invocation, "Run manifest invocation changed")
    require([row.get("kind") for row in control["commands"]] == ["build", "shutdown"]
            and all(row.get("returncode") == 0 for row in control["commands"]),
            "Recorded build/shutdown failed")
    flags = [arg for arg in manifest["build"] if arg.startswith("--experimental_skywalker_native_trace=")]
    ids = [arg for arg in manifest["build"] if arg.startswith("--invocation_id=")]
    require(ids == ["--invocation_id=" + invocation], "Build argv invocation changed")
    require("--experimental_remote_analysis_cache_mode=off" in manifest["build"],
            "Remote-analysis retrieval is not disabled")
    if manifest.get("native_trace_enabled") is False:
        require(flags == ["--experimental_skywalker_native_trace="], "Control argv enabled native observer")
        require(not (root / FINAL_NAME).exists() and not (root / FINAL_NAME).is_symlink()
                and not any(root.glob(FINAL_NAME + ".partial.*")), "Unexpected control native evidence")
        return {"status": "DISABLED", "final_and_partial_absent": True}
    require(manifest.get("native_trace_enabled") is True, "Native observer mode missing")
    require(len(flags) == 1 and Path(flags[0].split("=", 1)[1]).name == FINAL_NAME,
            "Observed argv final native evidence path changed")
    identities = ["%03d" % index for index in range(4)]
    native.execution_oracle(native.read_json_stream(root / "execution.json"), identities)
    outputs = []
    for identity in identities:
        with (root / "links/bazel-bin" / ("record_" + identity + ".json")).open("rb") as stream:
            data = stream.read(32769)
        require(len(data) <= 32768, "Payload evidence exceeds fixture cap")
        outputs.append(json.loads(data))
    return attach_payloads(validate_published(root, invocation, identities, 0), outputs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-root", type=Path, required=True)
    parser.add_argument("--invocation", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    result = recheck_run(args.run_root, args.invocation)
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, sort_keys=True)
        stream.write("\n")
    print(json.dumps({"status": result["status"], "output": str(args.output)}))


if __name__ == "__main__":
    main()
