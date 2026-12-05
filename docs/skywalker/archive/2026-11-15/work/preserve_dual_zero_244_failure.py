"""Copy the completed failed native replay only; no builds, reruns, or cache copies."""
import copy
import hashlib
import json
from pathlib import Path
import shutil


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def dump(path, value):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def main():
    work = Path(__file__).resolve().parent
    source = Path("/mnt/skywalker-20261113/evidence/native-dual-paging-zero-inventory-244bc474-v2")
    frozen = work / "results/skywalker-paging/paging42-diagnostics-r2/frozen-harness"
    registration_path = frozen / "native-controls-prepared.json"
    registration = json.loads(registration_path.read_text())
    report = json.loads((source / "diagnostic-summary.json").read_text())
    stage = "cold/b000-skywalker_dual_paging_zero_inventory/measured"
    result = json.loads((source / stage / "result.json").read_text())
    console = (source / stage / "console.log").read_text()
    if (report["status"] != "FAIL" or [r["cohort"] for r in report["cohorts"]] != ["cold"]
            or result["returncode"] != 37 or result["timed_out"] is not False
            or "--batch" not in result["argv"]
            or "java.lang.NullPointerException" not in console
            or "BuildDriverFunction.announceTopLevelConfiguredTargetAnalyzed(BuildDriverFunction.java:428)" not in console
            or "Environment.getValue" not in console
            or "SKYWALKER_RETAINED_GRAPH " in console):
        raise ValueError("native replay does not match the specified completed failure")
    for name in ("warm", "restart", "recursive-no-root"):
        if (source / name).exists():
            raise ValueError("remaining cohort unexpectedly has artifacts: " + name)
    destination = work / "results/skywalker-paging/244bc474-dual-zero-failure-v2"
    destination.mkdir(exist_ok=False)
    selected = ["diagnostic-summary.json"]
    selected += ["cold/" + name for name in (
        "results.json", "schedule.json", "source-before.json", "source-after.json",
        "host-before.json", "host-after.json", "manifest.json", "harness-benchmark.py", "ownership.json")]
    selected += [stage + "/" + name for name in (
        "paging-inventory-assessment.json", "process-samples.json", "bep.jsonl", "execution.json",
        "console.log", "result.json", "profile.json.gz")]
    copied = {}
    for name in selected:
        original = source / name
        if not original.is_file() or original.is_symlink() or not original.resolve().is_relative_to(source):
            raise ValueError("evidence file is missing, aliased, or outside native replay")
        before = sha(original)
        target = destination / "raw" / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(original, target)
        if sha(target) != before or sha(original) != before:
            raise ValueError("raw evidence changed during capture: " + name)
        copied["raw/" + name] = {"source": str(original), "sha256": before, "bytes": target.stat().st_size}
    for name in ("native-controls-prepared.json", "bundle-sha256.json", "paging42-binary.json",
                 "paging_inventory_oracle.py", "run_native_paging_inventory_controls.py",
                 "diagnostic-protocol-tests.log"):
        original = frozen / name
        target = destination / "registration" / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(original, target)
        if sha(original) != sha(target):
            raise ValueError("registration changed while copying")
        copied["registration/" + name] = {"source": str(original), "sha256": sha(target), "bytes": target.stat().st_size}
    observed = report["cohorts"][0]["observations"][0]
    summary = {
        "status": "FAIL_NATIVE_IMPLEMENTATION", "binary_provenance": registration["binary_provenance"],
        "source_evidence": str(source), "registration_sha256": sha(registration_path),
        "primary_failure": {"type": "java.lang.NullPointerException",
            "location": "BuildDriverFunction.announceTopLevelConfiguredTargetAnalyzed:428 in revision 244bc474",
            "trigger": "Native PACKAGE dependency read returned null while the cold page was being restored; caller dereferenced it instead of returning for Skyframe restart",
            "classification": "Native paging integration bug, not an oracle defect",
            "returncode": result["returncode"], "timed_out": result["timed_out"],
            "wall_seconds": result["wall_seconds"]},
        "inventory": {"status": "ABSENT_CATASTROPHE_GUARD", "diagnostic_gate": "FAIL_UNCHANGED",
            "reason": "Catastrophic native evaluation correctly skipped the retained-graph scan; no denominator can be inferred"},
        "cohorts": [{"name": "cold", "status": "FAIL", "stages_run": ["measured"]}]
            + [{"name": name, "status": "NOT_RUN", "reason": "Stopped after first failing cohort"}
               for name in ("warm", "restart", "recursive-no-root")],
        "action": observed["action"], "package": observed["package"],
        "bep": result["bep"], "oracle_errors": result["oracle_errors"],
        "source_unchanged": json.loads((source / "cold/source-before.json").read_text())
            == json.loads((source / "cold/source-after.json").read_text()),
        "shutdown": {"status": "NOT_APPLICABLE_BATCH_COLD_ARM", "artifacts": [],
            "basis": "Actual argv contains --batch; failed cohort did not start a persistent server; no shutdown command is registered for this batch arm",
            "separate_daemon_liveness_check_performed": False},
        "preservation": {"instances_and_caches_copied": False, "old_r1_and_r2_unchanged": True,
            "raw_hashes_verified_before_and_after_copy": True,
            "immutability": "Exclusive-create capture, read-only copied files and SHA256 manifest; not a WORM storage claim"},
        "cgo_action_only_replay": "Not inspected; separate in-progress root-owned run",
        "performance_claim": False, "semantic_identity_coverage_claim": False, "qualification": "M3_HOLD"}
    dump(destination / "failure-summary.json", summary)
    template = copy.deepcopy(registration)
    template.update(status="TEMPLATE_NOT_RUNNABLE_REQUIRES_FIXED_BINARY_ATTESTATION",
        binary_provenance=None, output_root=None,
        predecessor_failure={"revision": registration["binary_provenance"]["revision"],
            "binary_sha256": registration["binary_provenance"]["binary_sha256"],
            "registration_sha256": sha(registration_path),
            "failure_summary_sha256": sha(destination / "failure-summary.json")},
        required_binding={"binary": None, "binary_sha256": None, "full_source_revision": None,
            "source_tree": None, "build_attestation_path": None, "build_attestation_sha256": None,
            "native_regression_evidence": None, "fresh_output_root": None},
        binding_rules=["Bind a newly built fixed binary and full 40-character source revision; neither may identify failed 244bc474",
            "Verify actual binary SHA256, source/build attestation and focused cold PACKAGE restart regression",
            "Preserve all original fixture pins, flags, cache cohorts and functional/diagnostic gates",
            "Activate both zero targets and inventory from the first build, including preparation",
            "Use a fresh unused output namespace; never rerun or overwrite failed 244bc474 roots",
            "Missing inventory remains failure; do not bypass paging, suppress identity refusals, or demand resident package count zero",
            "Freeze a new matched registration/harness hash before execution; this template is not executable"])
    for cohort in template["cohorts"]:
        for arm in cohort["manifest"]["arms"]:
            arm.update(binary=None, sha256=None, source_revision=None,
                       source_manifest={"path": None, "sha256": None}, source_provenance="UNBOUND")
    dump(destination / "fixed-binary-retry-template.json", template)
    manifest = {"schema_version": 1, "status": "PRESERVED_FAILED_REPLAY", "raw_files": copied,
        "files": {path.relative_to(destination).as_posix(): {"sha256": sha(path), "bytes": path.stat().st_size}
                  for path in destination.rglob("*") if path.is_file()},
        "raw_capture_complete_for_allowlist": True, "performance_claim": False}
    dump(destination / "evidence-sha256.json", manifest)
    digest = sha(destination / "evidence-sha256.json")
    for path in destination.rglob("*"):
        if path.is_file():
            path.chmod(path.stat().st_mode & ~0o222)
    print(json.dumps({"destination": str(destination), "files": len(manifest["files"]) + 1,
        "raw_files": len(copied), "evidence_manifest_sha256": digest, "status": summary["status"]}))


if __name__ == "__main__":
    main()
