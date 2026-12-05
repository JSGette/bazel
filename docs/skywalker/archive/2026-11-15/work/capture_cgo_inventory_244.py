"""Preserve the completed action-only diagnostic replay; no build/test invocation."""
from collections import Counter
import json
from pathlib import Path
import shutil
import sys

from preserve_dual_zero_244_failure import dump, sha


def main():
    work = Path(__file__).resolve().parent
    source = Path("/mnt/skywalker-20261113/evidence/m3-test-capability-candidate-244bc474-action-zero-inventory-v2/rules_go_cgo_runfiles_test")
    frozen = work / "results/skywalker-paging/paging42-diagnostics-r2/frozen-harness"
    sys.path.insert(0, str(frozen))
    sys.path.insert(0, str(frozen / "skywalker/scripts/skywalker"))
    import paging_inventory_oracle
    import m3_test_capability
    registration_path = frozen / "cgo-action-zero-inventory-prepared.json"
    registration = json.loads(registration_path.read_text())
    result = json.loads((source / "result.json").read_text())
    assessment = json.loads((source / "paging-inventory-assessment.json").read_text())
    rechecked = paging_inventory_oracle.inspect(source / "console.log", False, True)
    if (result["status"] != "CAPABILITY_EVIDENCE_PASS" or result["returncode"] != 0
            or result["timed_out"] or not result["inputs_unchanged"] or not result["binary_unchanged"]
            or result["shutdown_returncode"] != 0 or assessment["status"] != "CAPABILITY_AND_DIAGNOSTIC_PASS"
            or rechecked["status"] != "DIAGNOSTIC_PASS"):
        raise ValueError("completed replay does not satisfy preserved gates")
    if m3_test_capability.inspect(source, result["returncode"])["status"] != "CAPABILITY_EVIDENCE_PASS":
        raise ValueError("read-only frozen test/header oracle recheck failed")
    if any("skywalker_page_package_values" in arg or "skywalker_package_payload_target_bytes" in arg
           for arg in registration["commands"][0]["argv"]):
        raise ValueError("package paging was unexpectedly registered")
    toolchain = work / "results/skywalker-m3-tests/candidate-244bc474-action-zero-inventory-toolchain-attestation"
    attestation = json.loads((toolchain / "attestation.json").read_text())
    if (attestation["sdk"]["recorded_input_conflicts"]
            or attestation["sdk"]["recorded_input_digest_mismatches"]
            or attestation["sdk"]["archive_vs_extracted_mismatches"]
            or not all(row["same_digest_now"] for row in attestation["host_candidate_prepost"])):
        raise ValueError("resolved toolchain content verification failed")
    destination = work / "results/skywalker-m3-tests/candidate-244bc474-action-zero-inventory-evidence"
    destination.mkdir(exist_ok=False)
    copied = {}

    def preserve(original, relative):
        if not original.is_file():
            raise ValueError("missing completed evidence: " + str(original))
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        before = sha(original)
        shutil.copyfile(original, target)
        if sha(original) != before or sha(target) != before:
            raise ValueError("completed evidence changed during copy")
        copied[relative] = {"source": str(original), "sha256": before, "bytes": target.stat().st_size}

    for name in ("paging-inventory-assessment.json", "sources-after.json", "sources-before.json",
                 "process-samples.json", "bep.jsonl", "execution.json", "console.log", "result.json",
                 "manifest.json", "host-toolchain-candidates.json", "profile.json.gz"):
        preserve(source / name, "raw/" + name)
    for name in ("result.json", "console.log", "process-samples.json"):
        preserve(source / "shutdown" / name, "raw/shutdown/" + name)
    tests = {}
    for label, row in result["test_oracle"]["tests"].items():
        xml = Path(row["path"])
        if not xml.resolve().is_relative_to(source) or sha(xml) != row["sha256"]:
            raise ValueError("recorded test XML changed or escapes replay")
        relative = "testlogs/" + label.removeprefix("//").replace(":", "/")
        for name in ("test.xml", "test.log"):
            preserve(xml.parent / name, relative + "/" + name)
        tests[label] = {"cases": row["cases"], "xml": relative + "/test.xml", "sha256": row["sha256"]}
    generated_headers = {}
    for name in result["test_oracle"]["header_producers"]["counts"]:
        matches = list((source / "base/execroot").glob("*/bazel-out/k8-fastbuild/bin/" + name))
        if len(matches) == 1:
            relative = "generated-headers/" + name
            preserve(matches[0], relative)
            generated_headers[name] = copied[relative]
        else:
            generated_headers[name] = {"status": "NOT_COPIED", "matches": len(matches)}
    for name in ("attestation.json", "native-header-inventory-after-run.json", "native-query-evidence.json",
                 "recorded-go-actions.json", "recorded-sdk-inputs.json", "sdk-archive-members.json"):
        preserve(toolchain / name, "toolchain/" + name)
    for name in ("cgo-action-zero-inventory-prepared.json", "paging42-binary.json", "bundle-sha256.json",
                 "paging_inventory_oracle.py", "run_cgo_inventory_replay.py", "run_m3_test_capability.py",
                 "skywalker/scripts/skywalker/m3_test_capability.py", "skywalker/scripts/skywalker/benchmark.py"):
        preserve(frozen / name, "registration/" + name)
    preserve(work / "attest_m3_toolchains.py", "toolchain/attestation-helper.py")
    inventory = rechecked["inventory"]
    raw = inventory["raw"]
    buckets = raw["buckets"]
    residency = Counter()
    metadata = Counter()
    for row in buckets:
        residency[row["residency"]] += row["nodes"]
        metadata[row["metadata"]] += row["nodes"]
    action_rows = [row for row in buckets if row["function"] == "ACTION_EXECUTION"]
    artifact_rows = [row for row in buckets if row["function"] == "ARTIFACT"]
    snapshot = rechecked["action"]["snapshot"]
    upstream = work / "results/skywalker-m3-tests/upstream-v2-toolchain-attestation"

    def read(folder, name):
        return json.loads((folder / name).read_text())

    def files(rows):
        return sorted((Path(row["path"]).name, row.get("sha256"), row.get("missing", False)) for row in rows)

    def sdk_inputs(folder):
        return sorted((row["relative_path"], row["recorded_digest"]["hash"])
                      for row in read(folder, "recorded-sdk-inputs.json"))

    def contexts(folder):
        return Counter(json.dumps({key: row.get(key) for key in
            ("mnemonic", "targetLabel", "commandArgs", "environmentVariables")}, sort_keys=True)
            for row in read(folder, "recorded-go-actions.json"))

    control = read(upstream, "attestation.json")
    comparison = {"go_archive_same": control["sdk"]["archive_file"]["sha256"] == attestation["sdk"]["archive_file"]["sha256"],
        "recorded_sdk_inputs_same": sdk_inputs(upstream) == sdk_inputs(toolchain),
        "native_config_basename_hash_multiset_same": files(control["native_config_files"]) == files(attestation["native_config_files"]),
        "native_tool_basename_hash_multiset_same": files(control["native_tools_after_run"]) == files(attestation["native_tools_after_run"]),
        "native_header_snapshot_same": control["header_manifest"]["sha256"] == attestation["header_manifest"]["sha256"],
        "runtime_candidate_basename_hash_multiset_same": files(control["runtime_candidates_after_run"]) == files(attestation["runtime_candidates_after_run"]),
        "go_command_environment_multiset_same": contexts(upstream) == contexts(toolchain),
        "logged_action_mnemonics_same": control["action_mnemonics"] == attestation["action_mnemonics"],
        "scope": "Recorded action/SDK evidence and partly post-run native file snapshots, not immutable sysroot admission or full file-open coverage"}
    dump(destination / "toolchain/upstream-comparison.json", comparison)
    summary = {"status": "CAPABILITY_AND_DIAGNOSTIC_PASS", "candidate_revision": registration["candidate_commit"],
        "binary_sha256": registration["binary_sha256"], "registration_sha256": sha(registration_path),
        "package_paging": "OFF", "tests": tests, "generated_header_producers": result["test_oracle"]["header_producers"],
        "generated_header_captures": generated_headers, "actual_test_spawns": result["test_oracle"]["test_spawns"],
        "source_unchanged": result["inputs_unchanged"], "binary_unchanged": result["binary_unchanged"],
        "shutdown_returncode": result["shutdown_returncode"],
        "inventory_validation": {"graph_size_before": raw["graphSizeBefore"], "graph_size_after": raw["graphSizeAfter"],
            "visited_nodes": raw["nodesVisited"], "bucket_count": len(buckets),
            "bucket_sum": sum(row["nodes"] for row in buckets), "overflow_nodes": raw["overflowNodes"],
            "oversized_metadata_nodes": raw["oversizedMetadataNodes"], "state_changes_during_sample": raw["stateChangedDuringSampleNodes"],
            "unknown_residency_nodes": residency["UNKNOWN"], "unavailable_residency_nodes": residency["UNAVAILABLE"],
            "unknown_metadata_nodes": sum(count for name, count in metadata.items() if "UNKNOWN" in name),
            "residency_counts": dict(residency), "scan_nanos": raw["scanNanos"],
            "all_nodes_done": inventory["nodes_by_lifecycle"] == {"DONE": raw["nodesVisited"]}},
        "retained_graph": {"nodes_by_function": inventory["nodes_by_function"],
            "nodes_by_raw_value_class": inventory["nodes_by_raw_value_class"],
            "action_execution_buckets": action_rows, "artifact_buckets": artifact_rows},
        "action_pager": {"snapshot": snapshot,
            "unsupported_registration_attempt_reasons": rechecked["action"]["unsupported_registration_attempts"],
            "attempts_equal_previous_c0a5_counts": rechecked["action"]["unsupported_registration_attempts"] == paging_inventory_oracle.PREVIOUS_CGO_REASONS},
        "toolchain_attestation": {"status": attestation["status"], "sdk_recorded_inputs": attestation["sdk"]["recorded_input_count"],
            "sdk_archive_members": attestation["sdk"]["archive_members"], "sdk_mismatches": [],
            "header_files_after_run": attestation["header_file_count"], "host_candidate_prepost": attestation["host_candidate_prepost"],
            "comparison_to_upstream": comparison, "gaps": attestation["gaps"]},
        "interpretation": [
            "46,164 is the retained native graph denominator at the diagnostic hook, not the current request semantic dependency closure or identity coverage.",
            "31 nonresident action handles and one nonresident tree projection occupy 32 graph nodes; the projection refers to its parent action page and is not an additional serialized page.",
            "Seven plain AEV graph nodes and seven unsupported registration attempts are separate observations; no per-key identity join was captured.",
            "Configured-target values, packages, ordinary artifact metadata and other graph records remain visible in this action-only run; node counts do not measure their heap sizes.",
            "82 hydration operations, 113 evictions and 52 observed cold synchronous compatibility reads are event counts, not unique identities, physical I/O counts or a performance comparison.",
            "The 244 dual-zero native failure remains a separate preserved failure; this action-only pass does not validate package paging."],
        "performance_claim": False, "semantic_identity_coverage_claim": False, "qualification": "M3_HOLD",
        "preservation": "Exclusive-create capture; raw files verified before/after copy; no instance/cache payload copies; read-only files plus SHA256 manifest, not WORM storage"}
    dump(destination / "summary.json", summary)
    dump(destination / "evidence-sha256.json", {"files": {
        path.relative_to(destination).as_posix(): {"sha256": sha(path), "bytes": path.stat().st_size}
        for path in destination.rglob("*") if path.is_file()}, "raw_copy_provenance": copied,
        "status": "PRESERVED_COMPLETED_REPLAY", "performance_claim": False})
    evidence_hash = sha(destination / "evidence-sha256.json")
    for folder in (destination, toolchain):
        for path in folder.rglob("*"):
            if path.is_file():
                path.chmod(path.stat().st_mode & ~0o222)
    print(json.dumps({"evidence": str(destination), "evidence_manifest_sha256": evidence_hash,
        "status": summary["status"], "inventory": summary["inventory_validation"], "toolchain_comparison": comparison}))


if __name__ == "__main__":
    main()
