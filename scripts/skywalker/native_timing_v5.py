"""Strict bounded reader for native result-acceptance and graph-commit observations.

Format 2 preserves the v4 identity/owner fields and appends two requested-node
events. A graph callback is not a durable storage commit or a physical execution.
Only JVM-local differences are reported. This module does not qualify overhead,
payload start, cross-clock alignment, full closure, or an economic advantage.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import stat
import uuid

import native_timing_v4 as v4


MAGIC = v4.MAGIC
VERSION = 2
CLOCK = v4.CLOCK
FINAL_NAME = "native-timing-v5.trace"
MAX_BYTES = v4.MAX_BYTES
MAX_RECORDS = v4.MAX_RECORDS
MAX_FRAME = v4.MAX_FRAME
ACCEPTED = "ACTION_RESULT_ACCEPTED_FOR_PUBLICATION"
COMMITTED = "ACTION_GRAPH_VALUE_COMMITTED"
EVENTS = v4.EVENTS + (ACCEPTED, COMMITTED)
Identity, Event, Trace = v4.Identity, v4.Event, v4.Trace
require = v4.require


def parse(data, invocation):
    require(isinstance(data, bytes) and len(data) <= MAX_BYTES, "Native trace exceeds offline byte cap")
    require(str(uuid.UUID(invocation)) == invocation, "Expected invocation must be canonical UUID")
    reader = v4.Reader(data)
    require(reader.number("I") == MAGIC and reader.number("i") == VERSION,
            "Unknown native completion trace format")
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
        frame = v4.Reader(reader.take(length))
        ordinal = frame.number("B")
        require(ordinal < len(EVENTS), "Unknown native event")
        kind = EVENTS[ordinal]
        nanos, thread, spawn = frame.number("q"), frame.number("q"), frame.number("i")
        runner = frame.text()
        identity = frame.identity()
        related = frame.identity() if frame.boolean() else None
        require(frame.exhausted(), "Trailing native frame bytes")
        require(thread > 0, "Invalid native thread identity")
        require((related is not None) == (kind in v4.RELATED_EVENTS),
                "Missing or unexpected native relation")
        if kind in v4.SPAWN_EVENTS:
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
    return Trace(invocation, start, end, tuple(sorted(events, key=lambda event: event.nanos)))


def analyze_lifecycles(trace, *, require_committed=True):
    """One accepted result per requested identity; rewind generations remain unsupported here.

    The recorder preserves repeated events, but this finite protocol rejects them
    rather than guessing which result a late callback belongs to. Shared aliases
    retain separate node endpoints and reuse v4's exact physical-owner relation.
    """
    groups = {}
    for event in trace.events:
        groups.setdefault(event.identity, []).append(event)
    for events in groups.values():
        require(not any(event.kind in (ACCEPTED, COMMITTED) for event in events)
                or any(event.kind == "COMPUTE_ATTEMPT" for event in events),
                "Completion endpoint lacks exact requested-node computation")
    reports = v4.analyze_lifecycles(trace)
    by_identity = {Identity(**report["identity"]): report for report in reports}
    for report in reports:
        identity = Identity(**report["identity"])
        events = groups[identity]
        accepted = [event for event in events if event.kind == ACCEPTED]
        committed = [event for event in events if event.kind == COMMITTED]
        computes = [event for event in events if event.kind == "COMPUTE_ATTEMPT"]
        require(len(accepted) <= 1 and len(committed) <= 1,
                "Repeated result/publication generation outside registered cohort")
        if not computes:
            require(not accepted and not committed, "DONE/registration-only identity emitted completion")
        if accepted:
            require(computes, "Accepted result lacks computation")
            require(any(event.thread == accepted[0].thread and event.nanos <= accepted[0].nanos
                        for event in computes), "Accepted result lacks same-thread compute")
            require(all(event.nanos <= accepted[0].nanos for event in computes),
                    "Computation restarted after accepted result")
            require(all(event.nanos <= accepted[0].nanos for event in events
                        if event.kind in ("ACTION_BINDING", "ACTION_CACHE_HIT", "ACTION_CACHE_MISS",
                                          "EXECUTION_OWNER_SELECTION")),
                    "Result accepted before native action lifecycle")
            selected = report.get("selected_owner")
            if selected is not None:
                owner = by_identity[Identity(**selected)]
                require(all(spawn["helper_launch_return_ns"] <= accepted[0].nanos
                            for spawn in owner["spawns"]),
                        "Result accepted before selected owner's helper launch returned")
        if committed:
            require(accepted and accepted[0].nanos <= committed[0].nanos,
                    "Graph commit lacks earlier accepted result")
        if require_committed and computes:
            require(accepted and committed, "Successful lifecycle lacks accepted result/graph commit")
        report.update(
            accepted_result_ns=accepted[0].nanos if accepted else None,
            graph_value_committed_ns=committed[0].nanos if committed else None,
            acceptance_to_graph_callback_ns=(committed[0].nanos - accepted[0].nanos
                                             if committed else None),
            node_completion_scope="requested Skyframe action node, including cache hits and aliases",
            durable_publication_ns=None,
        )
    return reports


def assess(trace, *, require_committed=True):
    actions = analyze_lifecycles(trace, require_committed=require_committed)
    require(any(action.get("compute_attempts", 0) for action in actions),
            "No computed lifecycle in native completion evidence")
    return {
        "status": "NATIVE_COMPLETION_CAPABILITY_PASS" if require_committed else "DIAGNOSTIC_ONLY",
        "format_version": VERSION,
        "record_count": len(trace.events),
        "actions": actions,
        "clock_domain": CLOCK,
        "cross_clock_alignment": "UNQUALIFIED",
        "all_native_endpoints_qualified": False,
        "performance_claim": False,
        "result_acceptance_scope": "non-null/non-reset result after native dependency readiness checks",
        "graph_commit_scope": "successful native NodeEntry.setValue callback; not durable storage commit",
        "physical_owner_scope": "explicit selection and spawn correlation; node commits are not producer counts",
        "excluded": ["rewind-generation correlation", "durable-ready timing", "payload exec start",
                     "full closure", "instrumentation overhead qualification", "M0-M3 promotion"],
    }


def fixture_oracle(trace, identities):
    # Reuse the frozen four-action identity/dispatch contract, adding required node endpoints.
    closure = v4.fixture_oracle(trace, identities)
    result = assess(trace)
    for name in ("required_actions", "covered_actions", "physical_spawns", "auxiliary_nonspawn_actions"):
        result[name] = closure[name]
    return result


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
            (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns),
            "Native evidence changed during verification")
    result = fixture_oracle(parse(data, invocation), identities)
    result["trace_sha256"] = hashlib.sha256(data).hexdigest()
    result["final_published"] = True
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-root", type=Path, required=True)
    parser.add_argument("--invocation", required=True)
    parser.add_argument("--command-returncode", type=int, required=True)
    parser.add_argument("--identities", nargs=4, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    result = validate_published(args.run_root, args.invocation, args.identities, args.command_returncode)
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, sort_keys=True)
        stream.write("\n")


if __name__ == "__main__":
    main()
