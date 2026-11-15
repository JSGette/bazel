"""V5 native completion endpoint qualification layered on the unchanged coarse A/A statistics.

Only this version's recorded native path is qualified. Frozen v4 measurements and
tools are neither edited nor transferred to this independent qualification.
"""

import argparse
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import stat
from types import SimpleNamespace
import uuid

import native_timing_v5 as timing
import qualify_bazel_cgroups as native
import qualify_instrumentation as coarse


SCHEMA = "skywalker-m0-native-instrumentation-v5"
ARMS = coarse.ARMS
ROLES = coarse.ROLES
require = coarse.require
json_digest = coarse.json_digest
write_new = coarse.write_new
SOURCE_FILES = (
    "run_native_instrumentation_v5.py", "qualify_native_instrumentation_v5.py",
    "native_timing_v5.py", "native_timing_v4.py", "run_native_instrumentation_v4.py",
    "qualify_native_instrumentation_v4.py", "qualify_instrumentation.py", "benchmark.py",
    "cgroup_accounting.py", "qualify_bazel_cgroups.py",
)


def reset_contract():
    return {
        "application": "new workspace, output base, user root and HOME for every invocation",
        "repository": "independent exact copy of the pinned <=100 MiB fixture-only seed",
        "repository_contents": "new empty directory",
        "action_cache": "new output base; external disk and remote caches disabled",
        "outputs": "initially absent; four exclusive attempt markers and exact outputs required",
        "daemon": "new server followed by successful owned shutdown",
        "os_cache": "uncontrolled; no global cache flush",
        "evidence": "new invocation directory; no resume, overwrite or preflight pooling",
    }


def native_contract():
    return {"version": 5, "wire_version": 2, "final_name": timing.FINAL_NAME,
        "max_trace_bytes": timing.MAX_BYTES, "max_records": timing.MAX_RECORDS,
        "max_frame_bytes": timing.MAX_FRAME,
        "max_events_per_identity": 512,
        "identities": ["%03d" % index for index in range(4)],
        "required_actions": "Four distinct main-repository root-package genrules, native action index 0",
        "auxiliary_actions": "Only optional BUILD_INFO_KEY index0, unshareable, nonspawn",
        "command_bytes_less_than": 1024, "source_helpers_only": True,
        "configuration_identity": "Full key equality fields; checksum, execution platform, transition, action index and shareability",
        "accepted_cache_state": "Application cold; every demanded fixture action must MISS",
        "runner": "linux-sandbox", "remote_analysis_cache": "off",
        "invocation_binding": "UUID5 from frozen registration digest/stage/block/arm",
        "native_clock": timing.CLOCK, "cross_clock_alignment": "UNQUALIFIED",
        "payload_clock": "Python time.monotonic_ns:external-coordinator-domain",
        "payload_correlation": "Exact fixture ID to native identity and execution-log output oracle",
        "helper_launch_is_payload_start": False,
        "offline_first_demand": True, "all_native_endpoints_qualified": False,
        "required_completion_events": [timing.ACCEPTED, timing.COMMITTED],
        "completion_generations": "exactly one accepted and committed result per computed identity",
        "graph_commit_is_durability": False,
        "overflow_or_unsupported_footer": "reject; no partial or diagnostic evidence qualifies"}


def _legacy_registration(registered):
    legacy = deepcopy(registered)
    legacy["schema"] = coarse.SCHEMA
    return legacy


def registration(config, confirmation_blocks=20, seed=20261114, created_ns=None):
    result = coarse.registration(config, confirmation_blocks, seed, created_ns)
    result["schema"] = SCHEMA
    validate_registration(result)
    return result


def validate_registration(registered):
    require(registered.get("schema") == SCHEMA, "Wrong native v5 registration schema")
    coarse.validate_registration(_legacy_registration(registered))
    require(registered["confirmation_blocks"] == 20 and registered["resamples"] == 10000,
            "V5 fixes 6 pilot and 20 confirmation blocks with 10000 resamples")
    config = registered["config"]
    require(config.get("native_timing") == native_contract(), "Native endpoint contract changed")
    require(config.get("reset_contract") == reset_contract(), "Per-arm cache/reset contract changed")
    require(config.get("cache_state_id") == "fresh-application-identical-small-repository-seed-v1",
            "Application-cold cache population changed")
    require(config.get("actions") == 4 and config.get("helper_cpu_ns") == 100000000,
            "Native fixture work changed")
    require(config.get("comparison") == "ordinary-cleanup-vs-observed-retention",
            "Native v5 requires ordinary cleanup control")
    require(config.get("common_path_overhead_qualified") is False,
            "Earlier overhead cannot qualify the new native instrumentation")
    require(config.get("resources") == {"cpu_quota_us": 200000, "cpu_period_us": 100000,
            "memory_max_bytes": 2 * 1024**3, "timeout_seconds": 120},
            "Fixed four-action resource envelope changed")
    for name, expected in (("jobs", 2), ("heap_mb", 512), ("local_memory_mb", 1024),
                           ("action_memory_mb", 256),
                           ("minimum_available_memory_bytes", 2 * 1024**3),
                           ("minimum_free_disk_bytes", 32 * 1024**3)):
        require(type(config.get(name)) is int and config[name] == expected,
                "Fixed admission/resource setting changed: " + name)
    require(config.get("observer_mode") == "cgroup-placement"
            and config.get("observer_interval_seconds") == 0.25,
            "V5 registers only the fixed 250 ms cgroup-placement observer")
    require(set(config.get("source_pins", {})) == set(SOURCE_FILES),
            "Runtime source closure differs from the versioned protocol")
    for name in SOURCE_FILES:
        pin = config.get("source_pins", {}).get(name, {})
        require(isinstance(pin.get("sha256"), str) and len(pin["sha256"]) == 64
                and all(c in "0123456789abcdef" for c in pin["sha256"])
                and PurePosixPath(pin.get("path", "")).is_absolute()
                and PurePosixPath(pin["path"]).name == name,
                "Missing native v5 source pin: " + name)
    require(config["pins"]["harness"] == config["source_pins"]["run_native_instrumentation_v5.py"],
            "Harness pin does not identify the exact v5 runner")
    run_root = config.get("run_root", "")
    require(run_root.startswith("/home/jgett/skywalker-m0-v5-")
            and str(PurePosixPath(run_root)) == run_root
            and ".." not in PurePosixPath(run_root).parts and len(run_root) < 256,
            "Use a fresh canonical v5 Linux-home measurement namespace")


def run_directory(registered, stage, block, arm):
    invocation_id(registered, stage, block, arm)
    return Path(registered["config"]["run_root"]) / ("%s-%03d-%s" % (stage, block, arm))


def reset_evidence(registered, root):
    return {"root": str(root), "initial_root_absent": True,
            "repository_seed_sha256": registered["config"]["repository_seed"]["sha256"],
            "copied_repository_seed_equal": True, "reset_contract_sha256": json_digest(reset_contract())}


def expected_commands(config, root, arm, invocation):
    """Exact per-arm argv, reused native fixture resources and isolated path layout."""
    args = SimpleNamespace(binary=Path(config["pins"]["binary"]["path"]), jobs=config["jobs"],
        heap_mb=config["heap_mb"], local_memory_mb=config["local_memory_mb"],
        action_memory_mb=config["action_memory_mb"], skywalker=False)
    build, shutdown = native.argv_for(root, args, native_contract()["identities"])
    excluded = (("--execution_log_json_file=", "--build_event_json_file=")
                if arm == "boundary_only" else ("--build_event_json_file=",))
    build = [arg for arg in build if not arg.startswith(excluded)]
    build[build.index("--"):build.index("--")] = ["--invocation_id=" + invocation,
        "--experimental_remote_analysis_cache_mode=off",
        "--experimental_skywalker_native_trace=" +
        (str(root / timing.FINAL_NAME) if arm == "observed" else ""),
        "--repository_disable_download"]
    return build, shutdown


def controlled_environment(root):
    return {"PATH": "/usr/bin:/bin", "HOME": str(root / "home"), "LANG": "C.UTF-8",
            "TMPDIR": str(root / "tmp"), "XDG_CACHE_HOME": str(root / "home/cache")}


def verify_source_pins(registered):
    """Check registered inputs and the actual imported helper closure before replay/run."""
    config = registered["config"]
    for name, pin in config["source_pins"].items():
        require(native.digest(pin["path"]) == pin["sha256"], "Pinned source changed: " + name)
        require(native.digest(Path(__file__).with_name(name)) == pin["sha256"],
                "Loaded runtime source differs from registered source: " + name)


def bounded_bytes(path, maximum):
    with Path(path).open("rb") as stream:
        data = stream.read(maximum + 1)
    require(len(data) <= maximum, "Raw evidence exceeds registered fixture cap: " + str(path))
    return data


def recheck_run(root, registered, row):
    """Replay immutable native bytes and exact per-arm input/output contracts, without a build."""
    root = Path(root)
    original = run_directory(registered, row["stage"], row["block"], row["arm"])
    invocation = invocation_id(registered, row["stage"], row["block"], row["arm"])
    config = registered["config"]
    manifest = json.loads(bounded_bytes(root / "run.json", 65536))
    control = json.loads(bounded_bytes(root / "control-result.json", 65536))
    build, shutdown = expected_commands(config, original, row["arm"], invocation)
    require(manifest.get("build") == build and manifest.get("shutdown") == shutdown,
            "Registered build/shutdown argv changed")
    require(manifest.get("environment") == controlled_environment(original),
            "Controlled environment/cache paths changed")
    require(manifest.get("registration_sha256") == json_digest(registered)
            and manifest.get("native_invocation_id") == invocation
            and manifest.get("native_trace_enabled") is (row["arm"] == "observed")
            and manifest.get("timeout_seconds") == config["resources"]["timeout_seconds"],
            "Run manifest is not bound to the registered invocation")
    require(manifest.get("reset_evidence") == row.get("reset_evidence") ==
            reset_evidence(registered, original), "Per-arm reset evidence changed")
    require(control.get("commands") == [{"kind": "build", "returncode": 0},
                                        {"kind": "shutdown", "returncode": 0}],
            "Recorded build/shutdown failed")
    expected_placement = manifest.get("control_placement")
    # /proc/self/cgroup has exactly one LF-terminated v2 line; the manifest's
    # generated placement has no terminator. Do not strip arbitrary whitespace.
    require(isinstance(expected_placement, str) and expected_placement.startswith("0::/")
            and not any(character.isspace() for character in expected_placement)
            and control.get("placement") == expected_placement + "\n"
            and type(control.get("server_pid")) is int and control["server_pid"] > 0,
            "Control process/cgroup provenance changed")
    parent = PurePosixPath(expected_placement.removeprefix("0::")).parent
    parent /= "blaze_%d_spawns.slice" % control["server_pid"]
    identities = native_contract()["identities"]
    require({p.name for p in (root / "gates").iterdir()} == {i + ".attempt" for i in identities},
            "Missing or extra exclusive producer attempt")
    outputs = []
    for identity in identities:
        require(bounded_bytes(root / "gates" / (identity + ".attempt"), 3) == identity.encode(),
                "Producer attempt identity changed")
        output = json.loads(bounded_bytes(root / "links/bazel-bin" / ("record_" + identity + ".json"),
                                          32768))
        require(output.get("identity") == identity
                and output.get("final_placement") == output.get("placement"),
                "Payload identity or final placement changed")
        placements = output.get("placement", "").strip().splitlines()
        require(len(placements) == 1 and placements[0].startswith("0::/"),
                "Ambiguous payload cgroup placement")
        placement = PurePosixPath(placements[0].removeprefix("0::"))
        require(placement.parent == parent and native.ACTION_SCOPE.fullmatch(placement.name),
                "Payload escaped its owned action parent")
        children = output.get("children", [])
        require(len(children) == 3 and all(child.get("placement") == output["placement"]
                and type(child.get("cpu_ns")) is int and child["cpu_ns"] >= config["helper_cpu_ns"]
                for child in children), "Missing helper work/placement evidence")
        outputs.append(output)
    if row["arm"] == "boundary_only":
        require(not (root / timing.FINAL_NAME).exists() and not (root / timing.FINAL_NAME).is_symlink()
                and not any(root.glob(timing.FINAL_NAME + ".partial.*")),
                "Control unexpectedly produced native evidence")
        return {"status": "DISABLED", "final_and_partial_absent": True}
    data = bounded_bytes(root / "execution.json", 1024 * 1024).decode("utf-8")
    decoder, records, offset = json.JSONDecoder(), [], 0
    while offset < len(data):
        if data[offset].isspace():
            offset += 1
            continue
        require(len(records) < 4, "Unexpected extra execution record")
        record, offset = decoder.raw_decode(data, offset)
        require(isinstance(record, dict), "Execution record must be an object")
        records.append(record)
    native.execution_oracle(records, identities)
    return published_evidence(root, invocation, identities, 0, outputs)


def published_evidence(root, invocation, identities, returncode, outputs):
    require(returncode == 0, "Native evidence command did not succeed")
    root = Path(root)
    path = Path(root) / timing.FINAL_NAME
    require(not path.is_symlink(), "Native evidence final path is a symlink")
    before = path.stat()
    require(stat.S_ISREG(before.st_mode) and before.st_nlink == 1
            and 0 < before.st_size <= timing.MAX_BYTES,
            "Native evidence must be a bounded separately published regular file")
    require(not any(root.glob(timing.FINAL_NAME + ".partial.*")), "Unretired partial native evidence")
    descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    with os.fdopen(descriptor, "rb") as stream:
        opened = os.fstat(stream.fileno())
        require((opened.st_dev, opened.st_ino) == (before.st_dev, before.st_ino),
                "Native evidence replaced before open")
        data = stream.read(timing.MAX_BYTES + 1)
    after = path.stat()
    require((before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns) ==
            (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns),
            "Native evidence changed during bounded verification")
    proof = timing.fixture_oracle(timing.parse(data, invocation), identities)
    digest = hashlib.sha256(data).hexdigest()
    proof.update(final_path=str(path), final_published=True, command_returncode=returncode,
                 invocation_id=invocation, sha256=digest, trace_sha256=digest, bytes=len(data))
    return timing.v4.attach_payloads(proof, outputs)


def invocation_id(registered, stage, block, arm):
    require(stage in ("pilot", "confirmation") and arm in ARMS and type(block) is int
            and 0 <= block < len(registered["schedule"][stage])
            and arm in registered["schedule"][stage][block],
            "Invalid scheduled native invocation")
    return str(uuid.uuid5(uuid.NAMESPACE_URL,
                         json_digest(registered) + ":%s:%d:%s" % (stage, block, arm)))


def validate_native_row(row, registered):
    require(row.get("preflight_only", False) is False, "Diagnostic preflight cannot enter study statistics")
    require(row.get("registration_sha256") == json_digest(registered), "Run registration changed")
    expected_invocation = invocation_id(registered, row["stage"], row["block"], row["arm"])
    require(row.get("native_invocation_id") == expected_invocation, "Native invocation binding changed")
    root = run_directory(registered, row["stage"], row["block"], row["arm"])
    require(row.get("reset_evidence") == reset_evidence(registered, root),
            "Fresh per-arm cache/reset evidence changed")
    evidence = row.get("native_timing")
    if row["arm"] == "boundary_only":
        require(evidence == {"status": "DISABLED", "final_and_partial_absent": True},
                "Control arm must have native observer disabled and no trace")
        return
    require(isinstance(evidence, dict)
            and evidence.get("status") == "NATIVE_COMPLETION_CAPABILITY_PASS"
            and evidence.get("format_version") == 2,
            "Native lifecycle oracle did not pass")
    require(evidence.get("final_published") is True and evidence.get("command_returncode") == 0,
            "Native evidence final publication/command success missing")
    require(evidence.get("invocation_id") == expected_invocation, "Native trace UUID changed")
    require(evidence.get("required_actions") == evidence.get("covered_actions") == 4
            and evidence.get("physical_spawns") == 4, "Native action coverage incomplete")
    require(evidence.get("clock_domain") == timing.CLOCK
            and evidence.get("cross_clock_alignment") == "UNQUALIFIED"
            and evidence.get("all_native_endpoints_qualified") is False,
            "Unqualified native/cross-clock claim")
    require(type(evidence.get("bytes")) is int and 0 < evidence["bytes"] <= timing.MAX_BYTES,
            "Missing bounded native trace size")
    require(isinstance(evidence.get("sha256"), str) and len(evidence["sha256"]) == 64,
            "Missing native trace digest")
    require(evidence.get("trace_sha256") == evidence["sha256"], "Native trace digests disagree")
    require(type(evidence.get("record_count")) is int
            and 0 < evidence["record_count"] <= timing.MAX_RECORDS,
            "Missing bounded native record count")
    require(evidence.get("performance_claim") is False, "Capability cannot claim a performance advantage")
    actions = evidence.get("actions", [])
    require(4 <= len(actions) <= 5, "Unexpected native action closure")
    for action in actions:
        accepted, committed = action.get("accepted_result_ns"), action.get("graph_value_committed_ns")
        require(action.get("compute_attempts", 0) > 0
                and type(accepted) is int and type(committed) is int
                and 0 <= action["first_compute_ns"] <= accepted <= committed,
                "Computed identity lacks ordered accepted/committed endpoints")
        require(action.get("acceptance_to_graph_callback_ns") == committed - accepted
                and action.get("durable_publication_ns") is None,
                "Graph callback interval changed or became a durability claim")
        require(all(spawn["helper_launch_return_ns"] <= accepted for spawn in action["spawns"]),
                "Result precedes native helper launch return")
    payloads = evidence.get("payloads", [])
    require(len(payloads) == 4
            and {value["fixture_identity"] for value in payloads} == set(native_contract()["identities"]),
            "Payload/native correlation coverage incomplete")
    for payload in payloads:
        require(payload.get("native_to_payload_latency_ns") is None and payload.get("helpers") == 3,
                "Unqualified cross-clock subtraction or omitted payload helpers")
        require(payload.get("clock_domain") == native_contract()["payload_clock"],
                "Payload clock domain changed")
        start, end = payload.get("started_monotonic_ns"), payload.get("finished_monotonic_ns")
        require(type(start) is int and type(end) is int and 0 < start <= end,
                "Payload self-start/finish missing")
        matches = [action["identity"] for action in evidence.get("actions", [])
                   if action["identity"]["kind"] == 1
                   and action["identity"]["label"][2] == "action_" + payload["fixture_identity"]]
        require(matches == [payload.get("native_identity")], "Payload exact native identity differs")
    require(evidence.get("final_path") == str(root / timing.FINAL_NAME),
            "Native final trace does not belong to its exact registered invocation directory")


def assess(registered, rows):
    validate_registration(registered)
    legacy = _legacy_registration(registered)
    converted, errors = [], []
    for row in rows:
        try:
            validate_native_row(row, registered)
            copy = deepcopy(row)
            copy["registration_sha256"] = json_digest(legacy)
            converted.append(copy)
        except (ValueError, KeyError, TypeError) as error:
            errors.append({"stage": row.get("stage"), "block": row.get("block"),
                           "arm": row.get("arm"), "reason": str(error)})
    if errors:
        result = {"status": "HOLD", "reasons": errors}
    else:
        result = coarse.assess(legacy, converted)
    expected = [(stage, block, arm) for stage in ("pilot", "confirmation")
                for block, arms in enumerate(registered["schedule"][stage]) for arm in arms]
    complete = [(row.get("stage"), row.get("block"), row.get("arm")) for row in rows] == expected
    result.update(schema=SCHEMA, registration_sha256=json_digest(registered),
        M0_complete=False, performance_advantage_claim=False,
        # The coarse evaluator's scaffold flag also accepts this comparison because it measures
        # the retention treatment. That permits the paired gate; it does not measure instrumentation
        # shared by both arms against an uninstrumented invocation.
        common_path_overhead_qualified=False,
        retention_scaffold_included_in_paired_comparison=True,
        report_semantics_revision="v5-completion-observer-1",
        common_path_scope="Identical coordinator, clone3 placement and payload self-report costs remain unqualified against uninstrumented execution",
        scope="Scoped native trace + cgroup observer/retention/logging path, same four-action fixture",
        native_endpoint_gate="PASS" if not errors and complete else "HOLD",
        remaining_native_endpoint_gates=[
            "Bounded cross-clock calibration; helper launch is not payload/worker exec",
            "Payload self-start is recorded/correlated, but execve/worker-start endpoint remains open",
            "Graph-value commit is recorded; durable-ready/publication timing remains open",
            "Mandatory M0 corpus, memory attribution and source/publication boundary qualification remain open"])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--registration", type=Path, required=True)
    parser.add_argument("--runs", type=Path, required=True)
    parser.add_argument("--evidence-root", type=Path,
                        help="Retained run directories; defaults to the preregistered run root")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    registered = json.loads(args.registration.read_text())
    rows = json.loads(args.runs.read_text())
    validate_registration(registered)
    verify_source_pins(registered)
    root = args.evidence_root or Path(registered["config"]["run_root"])
    # A standalone reassessment verifies raw evidence again, rather than trusting a stored PASS.
    for row in rows:
        directory = root / ("%s-%03d-%s" % (row["stage"], row["block"], row["arm"]))
        raw = recheck_run(directory, registered, row)
        stored = row["native_timing"]
        if row["arm"] == "observed":
            # A copied evidence root changes only this local path, never identities or bytes.
            raw["final_path"] = stored["final_path"]
        require(json_digest(raw) == json_digest(stored), "Raw native evidence differs from recorded oracle")
    verify_source_pins(registered)
    result = assess(registered, rows)
    result["reassessment_provenance"] = {
        "source_path": str(Path(__file__).resolve()),
        "source_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "original_registration_sha256": json_digest(registered),
        "original_runs_sha256": hashlib.sha256(args.runs.read_bytes()).hexdigest(),
        "raw_native_evidence_rechecked": True,
        "scope": "Independent v5 replay; no qualification is transferred from earlier protocol versions"}
    write_new(args.output, result)
    print(json.dumps({"output": str(args.output), "status": result["status"]}))


if __name__ == "__main__":
    main()
