"""Update source-only invocation status after a committed, verified passing snapshot.

Usage: python work/update_invocation_status.py SNAPSHOT FOCUSED_LABEL REGRESSION_LABEL
This does not build, create evidence, update the source checkout, or alter packaged artifacts.
"""

import argparse
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET


WORK = Path(__file__).resolve().parent
EVIDENCE = WORK / "results/skywalker-paging"
STATUS = WORK.parent / "outputs/SkyWalker-status.json"
VALIDATION_STATE = "/home/jgett/skywalker-validation-20261114"
REQUIRED_FOCUSED = {
    "skyframe/InvocationDependencyTest",
    "skyframe/InvocationExternalDependencyTest",
    "skyframe/DiskBackedProcessableGraphTest",
    "lib/skyframe/SkyWalkerRequestStoreTest",
    "lib/buildtool/SkyWalkerRequestRetirementIntegrationTest",
}
RETENTION_TARGET = "lib/buildtool/SkyWalkerGraphRetentionIntegrationTest"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def link(path):
    return "../" + path.relative_to(WORK.parent).as_posix()


def child(directory, relative):
    name = PurePosixPath(relative)
    require(not name.is_absolute() and ".." not in name.parts, "Unsafe evidence path")
    result = directory.joinpath(*name.parts)
    require(result.resolve().is_relative_to(directory.resolve()), "Evidence path escapes root")
    return result


def validate_run(label, commit):
    directory = EVIDENCE / label
    summary_path = directory / "summary.json"
    summary = read_json(summary_path)
    require(summary.get("snapshot") == label, "Evidence label does not match summary")
    attestation = commit.get("validation", {}).get(label)
    require(isinstance(attestation, dict), f"Commit does not attest {label}")
    require(attestation.get("summary_sha256") == digest(summary_path), "Summary hash mismatch")
    rows = summary.get("targets", [])
    require(bool(rows), "Empty test summary")
    names = set()
    identities = set()
    skipped_identities = set()
    total = skipped = 0
    for row in rows:
        target = row["target"]
        require(target not in names, "Duplicate target in summary")
        names.add(target)
        require(row.get("status") == "PASS", f"Nonpassing target: {label}/{target}")
        require(row.get("testcases", 0) > 0, f"No cases: {label}/{target}")
        require(row.get("failed_testcases") == 0, "Failed testcase count is not zero")
        require(row.get("failure_elements") == 0, "Failure/error element count is not zero")
        target_dir = child(directory, target)
        xmls = []
        for relative, expected in row["files"].items():
            captured = child(target_dir, relative)
            require(digest(captured) == expected, f"Captured file hash mismatch: {captured}")
            if captured.name == "test.xml":
                xmls.append(captured)
        require(set(xmls) == set(target_dir.rglob("test.xml")), "Unmanifested XML evidence")
        cases = []
        for xml in xmls:
            root = ET.parse(xml).getroot()
            require(not list(root.iter("failure")) and not list(root.iter("error")), "JUnit failure")
            cases.extend(root.iter("testcase"))
        require(len(cases) == row["testcases"], "Summary and XML case counts differ")
        for case in cases:
            identity = (case.get("classname"), case.get("name"))
            require(all(identity), "JUnit testcase lacks classname or name")
            identities.add(identity)
            if list(case.iter("skipped")):
                skipped += 1
                skipped_identities.add(identity)
        total += len(cases)
    require(total > 0 and attestation.get("cases") == total, "Commit case count mismatch")
    kind = summary.get("evidence_kind", "bazel_junit")
    if kind == "python_unittest":
        require(summary.get("output_base") is None, "Python evidence must not claim a Bazel output base")
        require(names == {"scripts/skywalker/NativeInstrumentationV4ProtocolTests"},
                "Unknown Python evidence cohort")
        target_dir = child(directory, next(iter(names)))
        sources = read_json(target_dir / "sources.json")
        require(sources.get("source_snapshot") == summary.get("source_snapshot"),
                "Python source snapshot mismatch")
        require(sources.get("runner_sha256") == digest(WORK / "validate_m0_v4_sources.py"),
                "Python evidence runner changed")
        require(bool(sources.get("sources")), "Python source provenance is empty")
        for relative, expected in sources["sources"].items():
            child(WORK / "skywalker", relative)
            require(relative.startswith("scripts/skywalker/") and relative.endswith(".py"),
                    "Unexpected Python evidence source")
            data = subprocess.check_output([
                "git", "-C", str(WORK / "skywalker"), "show", commit["revision"] + ":" + relative,
            ])
            require(hashlib.sha256(data).hexdigest() == expected,
                    "Python evidence differs from committed source: " + relative)
    else:
        require(kind == "bazel_junit", "Unknown evidence kind")
        require(summary.get("output_base") == VALIDATION_STATE + "/output-base",
                "Evidence is not from the isolated validation state")
    return {
        "label": label,
        "evidence_kind": kind,
        "summary": link(summary_path),
        "summary_sha256": digest(summary_path),
        "targets": len(rows),
        "cases": total,
        "failures": 0,
        "skipped_cases": skipped,
        "executed_cases": total - skipped,
        "unique_junit_cases": len(identities),
        "count_scope": "JUnit entries include skipped cases; skips are reported separately.",
    }, identities, skipped_identities, names


def validate_snapshot(snapshot):
    commit_path = EVIDENCE / f"{snapshot}-commit.json"
    commit = read_json(commit_path)
    require(commit.get("snapshot") == snapshot, "Commit snapshot mismatch")
    revision = commit.get("revision", "")
    require(re.fullmatch(r"[0-9a-f]{40}", revision), "Invalid committed revision")
    tree = subprocess.check_output(
        ["git", "-C", str(WORK / "skywalker"), "rev-parse", revision + "^{tree}"],
    ).decode().strip()
    require(tree == commit.get("tree"), "Commit tree mismatch")
    manifest_path = WORK / "build-snapshots" / snapshot / "candidate-snapshot.json"
    manifest = read_json(manifest_path)
    manifest_hash = digest(manifest_path)
    require(commit.get("snapshot_manifest_sha256") == manifest_hash, "Snapshot manifest mismatch")
    overlay_path = EVIDENCE / f"{snapshot}-overlay-verification.json"
    overlay = read_json(overlay_path)
    require(overlay.get("snapshot") == snapshot, "Overlay snapshot mismatch")
    require(overlay.get("manifest_sha256") == manifest_hash, "Overlay manifest mismatch")
    require(overlay.get("failures") == [], "Overlay verification did not pass")
    require(overlay.get("files") == len(manifest["files"]) > 0, "Overlay file count mismatch")
    mirror_path = EVIDENCE / f"{snapshot}-git-mirror-verification.json"
    mirror = read_json(mirror_path)
    require(mirror.get("revision") == revision, "Git/mirror revision mismatch")
    require(mirror.get("substantive_source_mismatches") == [], "Substantive source mismatch")
    require(mirror.get("tracked_entries", 0) > 0, "Empty Git/mirror verification")
    return commit, {
        "commit": link(commit_path),
        "manifest": link(manifest_path),
        "manifest_sha256": manifest_hash,
        "overlay_verification": link(overlay_path),
        "git_mirror_verification": link(mirror_path),
        "line_ending_only_differences": mirror.get("line_ending_only_differences", []),
    }


def retention_records(regression_label):
    path = EVIDENCE / regression_label / RETENTION_TARGET / "test.log"
    records = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.startswith("SKYWALKER_RETENTION "):
            row = json.loads(line.removeprefix("SKYWALKER_RETENTION "))
            require(all(isinstance(v, int) and v >= 0 for v in row.values()), "Invalid retention row")
            require(row["target_window"] == 8, "Unexpected retention window")
            require(row["active_high_water"] <= row["target_window"], "Retention window exceeded")
            records.append(row)
    require(sorted(row["roots"] for row in records) == [64, 256, 1024], "Incomplete retention cohort")
    return sorted(records, key=lambda row: row["roots"]), link(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot")
    parser.add_argument("focused_label")
    parser.add_argument("regression_label")
    args = parser.parse_args()
    for label in vars(args).values():
        require(re.fullmatch(r"[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*", label), "Invalid evidence label")
    require(args.focused_label != args.regression_label, "Focused and regression labels must differ")
    commit, provenance = validate_snapshot(args.snapshot)
    focused, focused_ids, focused_skips, focused_targets = validate_run(args.focused_label, commit)
    regression, regression_ids, regression_skips, regression_targets = validate_run(
        args.regression_label, commit)
    require(REQUIRED_FOCUSED <= focused_targets, "Required invocation targets missing from focused run")
    require(RETENTION_TARGET in regression_targets, "Regression lacks retention test")
    retention, retention_log = retention_records(args.regression_label)
    previous_bytes = STATUS.read_bytes()
    status = json.loads(previous_bytes)
    protected_names = ("revision", "deliverable_artifacts", "latest_tested_checkpoint", "source_tree")
    protected = {key: deepcopy(status[key]) for key in protected_names}
    require(status["revision"].startswith("a6fbcd6e"), "Unexpected packaged checkpoint")
    revision = commit["revision"]
    unique = len(focused_ids | regression_ids)
    integration = {
        "snapshot": args.snapshot,
        "source_revision": revision,
        "source_committed": True,
        "status": "SOURCE_ONLY_NATIVE_INTEGRATION_PASS; M0-M3 remain partial",
        "production_selected": True,
        "production_request_wired": True,
        "selection_scope": "Experimental SkyWalker Request path; packaged a6 executable unchanged.",
        "production_disk_graph_factory_wired": False,
        "focused_run": focused,
        "regression_run": regression,
        "unique_cases_across_both_runs": unique,
        "unique_skipped_case_identities": len(focused_skips | regression_skips),
        "provenance": provenance,
        "retention_records": retention,
        "retention_log": retention_log,
        "scope": "Mixed semantic dependencies and completion-only native work receipts; bounded pending receipts do not bound the graph or whole heap.",
        "limits": [
            "Code complexity analysis: IncrementalInMemoryNodeEntry.retireInvocationDependencies and GroupedDeps.WithHashSet.toSet scan/copy all retained semantic dependency groups per completion batch; the disk graph also re-encodes remaining keys. With one new package per target and fixed window W, this can yield O(T^2) semantic-copy work. This is not a measured runtime claim; indexed/chunked or partitioned retirement and structural operation-count scaling proof are required before speed claims.",
            "Production native graph factory does not select the disk-backed graph.",
            "Final result collections, discovery history and the native graph remain unbounded.",
            "Graph-owned payload lifetime and persistent native identities remain incomplete.",
            "Source tests are not a rebuilt packaged executable or a wider workload benchmark.",
        ],
        "performance_claim": False,
    }
    prototypes = status["post_checkpoint_prototypes"]
    old = prototypes.get("invocation_dependency_retirement")
    if old and old.get("source_revision") != revision:
        integration["previous_source_status"] = old
    elif old and "previous_source_status" in old:
        integration["previous_source_status"] = old["previous_source_status"]
    prototypes["invocation_dependency_retirement"] = integration
    prototypes["scope"] = "Source-only work after packaged a6fbcd6e; each entry names its own revision and scope. No milestone completion claim."
    prototypes["active_state_limits_and_cold_graph_inventory"] = "Source invocation integration validated; production disk graph and total memory/identity coverage remain incomplete."
    status["latest_source_revision"] = revision
    status["overall_status"] = "INCOMPLETE: source-only production Request invocation integration validated; all M0-M3 gates remain partial"
    status["source_state"] = (
        f"Packaged a6fbcd6e remains unchanged. Source {revision} wires invocation completion retirement "
        "into the experimental SkyWalker Request path. The production disk graph factory remains "
        "unwired; final results, discovery history and the native graph remain unbounded. No performance claim.")
    status["validation_totals"].update({
        "latest_source_focused_cases": focused["cases"],
        "latest_source_broad_cases": regression["cases"],
        "latest_source_unique_junit_cases": unique,
        "latest_source_focused_skipped_cases": focused["skipped_cases"],
        "latest_source_broad_skipped_cases": regression["skipped_cases"],
    })
    status["latest_evidence"].update({
        "latest_source_focused": focused["summary"],
        "latest_source_regression": regression["summary"],
        "latest_source_commit": provenance["commit"],
        "latest_source_retention": retention_log,
    })
    m1 = status["milestones"]["M1"]
    m1["source_retention_records"] = retention
    m1["source_retention_evidence"] = retention_log
    m1["source_retention_scope"] = "Current source post-build counts at W8; historical retention_records are preserved. These are structural counts, not heap/RSS measurements or a bounded-memory proof."
    status["milestones"]["M3"]["status"] = "PARTIAL CAPABILITY PROBES; closure gate NOT MET"
    for milestone in status["milestones"].values():
        milestone["performance_claim"] = False
    status["next_required_implementation"] = [
        "Implement indexed/chunked or partitioned completion retirement without copying all retained semantic dependencies per batch; prove operation-count scaling as target count grows at fixed window before speed claims.",
        "Bridge graph-owned page lifetimes to every live semantic consumer, including command results and observers.",
        "Complete persistent native graph identities and integrate the production graph factory with recovery/invalidation proof.",
        "Account for all growing ownership and pass integrated 8/32/128 MiB pressure, recovery and oversized-working-set gates.",
        "Create a fresh wider Datadog cache-state registration after the purge; v2 remains cancelled and no wider benchmark has resumed.",
        "Complete M0 attribution, observer cost, A/A overhead and preregistered statistical qualification before performance claims.",
    ]
    status["next_slice_details"] = {
        "first_slice": "Indexed/chunked completion retirement and structural operation-count scaling proof",
        "second_slice": "Graph-owned page lifetime bridge",
        "complexity_analysis": "Current mixed-root compaction can perform O(T^2) semantic-copy work at fixed window when each target introduces a new package; disk retirement also re-encodes remaining keys. Code analysis only, not measured runtime.",
        "remaining_gates": status["next_required_implementation"],
        "all_milestones_partial": True,
        "performance_claim": False,
    }
    for label in ("paging48r2", "paging49", "paging50", "paging51-full-focused"):
        failed_path = EVIDENCE / label / "summary.json"
        failed = read_json(failed_path)
        require(any(row.get("status") != "PASS" for row in failed["targets"]),
                f"Expected preserved nonpassing evidence: {label}")
        record = f"{label} nonpassing invocation integration evidence preserved: {link(failed_path)}"
        if record not in status["prior_failures_preserved"]:
            status["prior_failures_preserved"].append(record)
    build_failure_path = EVIDENCE / "paging52-build-failure.json"
    build_failure = read_json(build_failure_path)
    require(build_failure.get("snapshot") == "paging52"
            and build_failure.get("status") == "FAILED_TO_BUILD"
            and build_failure.get("exit_code") != 0,
            "Expected preserved paging52 compile failure")
    record = (
        "paging52 failed compilation because the cleanup retry test lacked a direct "
        "vfs:pathfragment dependency; raw build failure preserved, no XML captured because "
        f"prior target XML was stale: {link(build_failure_path)}")
    if record not in status["prior_failures_preserved"]:
        status["prior_failures_preserved"].append(record)
    status["cache_purge"].update({
        "status": "COMPLETED",
        "benchmark_restart": "No wider benchmark resumed. Focused/regression validation resumed in an isolated state; wider Datadog requires a new registration after purge, not cancelled v2.",
        "validation_state": VALIDATION_STATE,
    })
    status["runtime_storage"]["isolated_validation"] = {
        "state": VALIDATION_STATE,
        "status": "FOCUSED_AND_REGRESSION_VALIDATION_RESUMED",
        "disk_cache_enabled": False,
        "wider_benchmark_resumed": False,
    }
    for key in protected_names:
        require(status[key] == protected[key], f"Packaged field changed: {key}")
    require(STATUS.read_bytes() == previous_bytes, "Status changed concurrently")
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="\n",
                                         dir=STATUS.parent, prefix=".SkyWalker-status-",
                                         suffix=".tmp", delete=False) as stream:
            temporary = Path(stream.name)
            json.dump(status, stream, indent=2)
            stream.write("\n")
        require(STATUS.read_bytes() == previous_bytes, "Status changed concurrently")
        os.replace(temporary, STATUS)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    print(json.dumps({"status": str(STATUS), "source_revision": revision,
                      "focused_cases": focused["cases"], "regression_cases": regression["cases"],
                      "unique_junit_cases": unique, "packaged_revision": status["revision"]}))


if __name__ == "__main__":
    main()
