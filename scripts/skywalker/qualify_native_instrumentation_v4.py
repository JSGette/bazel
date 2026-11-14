"""V4 native endpoint qualification layered on the unchanged coarse A/A statistics.

Only this version's recorded native path is qualified. Frozen v3 measurements and
tools are not edited or treated as qualification for the added native recorder.
"""

import argparse
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import uuid

import native_timing_v4 as timing
import qualify_instrumentation as coarse


SCHEMA = "skywalker-m0-native-instrumentation-v4"
ARMS = coarse.ARMS
ROLES = coarse.ROLES
require = coarse.require
json_digest = coarse.json_digest
write_new = coarse.write_new


def native_contract():
    return {"version": 4, "wire_version": 1, "final_name": timing.FINAL_NAME,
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
        "offline_first_demand": True, "all_native_endpoints_qualified": False}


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
    require(registered.get("schema") == SCHEMA, "Wrong native v4 registration schema")
    coarse.validate_registration(_legacy_registration(registered))
    config = registered["config"]
    require(config.get("native_timing") == native_contract(), "Native endpoint contract changed")
    require(config.get("actions") == 4 and config.get("helper_cpu_ns") == 100000000,
            "Native fixture work changed")
    require(config.get("comparison") == "ordinary-cleanup-vs-observed-retention",
            "Native v4 requires ordinary cleanup control")
    require(config.get("common_path_overhead_qualified") is False,
            "V3 overhead cannot qualify the new native instrumentation")
    for name in ("run_native_instrumentation_v4.py", "native_timing_v4.py",
                 "qualify_native_instrumentation_v4.py", "qualify_instrumentation.py"):
        pin = config.get("source_pins", {}).get(name, {})
        require(isinstance(pin.get("sha256"), str) and len(pin["sha256"]) == 64,
                "Missing native v4 source pin: " + name)


def invocation_id(registered, stage, block, arm):
    require(stage in ("pilot", "confirmation") and arm in ARMS and type(block) is int,
            "Invalid scheduled native invocation")
    return str(uuid.uuid5(uuid.NAMESPACE_URL,
                         json_digest(registered) + ":%s:%d:%s" % (stage, block, arm)))


def validate_native_row(row, registered):
    require(row.get("preflight_only", False) is False, "Diagnostic preflight cannot enter study statistics")
    require(row.get("registration_sha256") == json_digest(registered), "Run registration changed")
    expected_invocation = invocation_id(registered, row["stage"], row["block"], row["arm"])
    require(row.get("native_invocation_id") == expected_invocation, "Native invocation binding changed")
    evidence = row.get("native_timing")
    if row["arm"] == "boundary_only":
        require(evidence == {"status": "DISABLED", "final_and_partial_absent": True},
                "Control arm must have native observer disabled and no trace")
        return
    require(isinstance(evidence, dict) and evidence.get("status") == "PASS",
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
    require(Path(evidence.get("final_path", "")).name == timing.FINAL_NAME,
            "Partial/unknown native trace path cannot qualify")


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
        report_semantics_revision="v4-common-path-scope-correction-1",
        common_path_scope="Identical coordinator, clone3 placement and payload self-report costs remain unqualified against uninstrumented execution",
        scope="Scoped native trace + cgroup observer/retention/logging path, same four-action fixture",
        native_endpoint_gate="PASS" if not errors and complete else "HOLD",
        remaining_native_endpoint_gates=[
            "Bounded cross-clock calibration; helper launch is not payload/worker exec",
            "Payload self-start is recorded/correlated, but execve/worker-start endpoint remains open",
            "Native result availability/publication timestamp is not recorded by this slice",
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
    root = args.evidence_root or Path(registered["config"]["run_root"])
    # A standalone reassessment verifies raw evidence again, rather than trusting a stored PASS.
    for row in rows:
        directory = root / ("%s-%03d-%s" % (row["stage"], row["block"], row["arm"]))
        raw = timing.recheck_run(directory, invocation_id(registered, row["stage"], row["block"], row["arm"]))
        stored = row["native_timing"]
        if row["arm"] == "observed":
            # A copied evidence root changes only this local path, never identities or bytes.
            raw["final_path"] = stored["final_path"]
        require(json_digest(raw) == json_digest(stored), "Raw native evidence differs from recorded oracle")
    result = assess(registered, rows)
    result["reassessment_provenance"] = {
        "source_path": str(Path(__file__).resolve()),
        "source_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "original_registration_sha256": json_digest(registered),
        "original_runs_sha256": hashlib.sha256(args.runs.read_bytes()).hexdigest(),
        "raw_native_evidence_rechecked": True,
        "correction": "Scope reporting only; frozen schedule, thresholds, samples and paired calculations unchanged"}
    write_new(args.output, result)
    print(json.dumps({"output": str(args.output), "status": result["status"]}))


if __name__ == "__main__":
    main()
