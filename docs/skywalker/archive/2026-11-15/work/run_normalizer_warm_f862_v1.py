"""Run one preregistered top-level materialization case; no full M3/performance claim."""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

COLD_SHA = "b3cb270c8ae3faadff2c5fa9b88f950cd534c595a87e1f0b3eb42a3fed5b7c95"


def verify_bundle(root, digest):
    if root.resolve() != root:
        raise ValueError("noncanonical bundle path")
    def sha(path):
        with path.open("rb") as stream:
            return hashlib.file_digest(stream, "sha256").hexdigest()
    if sha(root / "bundle-sha256.json") != digest:
        raise ValueError("bundle index changed")
    bundle = json.loads((root / "bundle-sha256.json").read_text())
    for name, expected in bundle["files"].items():
        path = root / name
        if Path(name).is_absolute() or ".." in Path(name).parts or not path.resolve().is_relative_to(root) or sha(path) != expected:
            raise ValueError("bundle member changed or escaped: " + name)
    actual = {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file() and p != root / "bundle-sha256.json"}
    if actual != set(bundle["files"]):
        raise ValueError("unregistered/missing bundle files")
    return bundle


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case")
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--bundle-sha256", required=True)
    args = parser.parse_args()
    sys.dont_write_bytecode = True
    frozen = args.bundle.absolute()
    bundle = verify_bundle(frozen, args.bundle_sha256)
    sys.path.insert(0, str(frozen / "skywalker/scripts/skywalker"))
    import benchmark
    import m3_normalizer_warm as warm
    import workload_commands
    warm.require(sys.platform == "linux", "Linux cohort required")
    warm.require(benchmark.sha(__file__) == bundle["files"]["run_normalizer_warm_f862_v1.py"], "runner differs from frozen bytes")
    warm.require(args.case in warm.CASES, "unknown case")
    manifest_path = frozen / (args.case + ".json")
    manifest = warm.read(manifest_path)
    warm.require(manifest["arm"] in warm.ARMS, "unknown registered arm")
    cold = warm.read(frozen / "provenance" / (manifest["arm"] + "-cold-prepared.json"))
    cold_bundle = frozen / "provenance/cold-bundle"
    verify_bundle(cold_bundle, COLD_SHA)
    warm.require(cold == warm.read(cold_bundle / (manifest["arm"] + "-prepared.json"))
        and manifest["cold_bundle_sha256"] == COLD_SHA, "cold command provenance differs")
    proof_path = frozen / "provenance/seed-proof.json"
    proof = warm.read(proof_path)
    warm.require(manifest["seed_proof_sha256"] == benchmark.sha(proof_path)
        and manifest["protocol_sha256"] == benchmark.sha(frozen / "protocol-registration-v1.json")
        and manifest["seed_artifact"] == proof["artifact"] and manifest["baseline"] == proof["baseline"]
        and proof["cold_bundle_sha256"] == COLD_SHA
        and proof["seed_result_sha256"] == benchmark.sha(frozen / "provenance/seed/result.json")
        and proof["registered_result_sha256"] == benchmark.sha(frozen / "provenance/seed/registered-result.json"),
        "warm manifest is not bound to frozen seed proof")
    root = warm.validate_case(manifest, cold)
    baseline = manifest["baseline"]
    inventory = frozen / "provenance/seed-disk-cache.jsonl"
    warm.require(Path(baseline["root"]) == warm.NAMESPACE / "seed-disk-cache", "baseline root differs")
    warm.verify_cache(baseline["root"], inventory, baseline["inventory_sha256"], readonly=True)
    command = manifest["initial"]
    workload_commands.verify_snapshot({"snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    warm.require(benchmark.sha(manifest["binary"]) == manifest["binary_sha256"], "binary changed")
    ancestor = root.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    free = shutil.disk_usage(ancestor).free
    warm.require(free >= 25 * 1024**3 + baseline["logical_bytes"], "insufficient disk headroom for clone plus25GiB")
    active = []
    for process in Path("/proc").iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / "cmdline").read_bytes().split(b"\0")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if any(a in (b"build", b"test") for a in argv) and any(a.startswith(b"--output_base=") for a in argv):
            active.append(process.name)
    warm.require(not active, "another native build/test is active: " + str(active))
    lifecycle = time.monotonic_ns()
    root.mkdir(parents=True)
    benchmark.dump(root / "admission.json", {"utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "free_disk_bytes": free, "bundle_sha256": args.bundle_sha256, "manifest_sha256": benchmark.sha(manifest_path),
        "resource_scope": "Original scheduling flags; no cgroup qualification", "performance_claim": False})
    for child in ("tmp", "repo-cache", "repo-contents", "initial"):
        (root / child).mkdir()
    cloned = warm.clone_cache(baseline["root"], root / "disk-cache", inventory, baseline["inventory_sha256"])
    benchmark.dump(root / "cache-clone.json", cloned)
    before = benchmark.snapshot(command["cwd"])
    benchmark.dump(root / "sources-before.json", before)
    env = {key: os.environ[key] for key in benchmark.SAFE_ENV if key in os.environ}
    env.update(command["environment"])
    benchmark.dump(root / "manifest.json", {"prepared": manifest, "environment": env,
        "bundle_sha256": args.bundle_sha256, "performance_claim": False})
    result = {"status": "FAILED_OR_INCOMPLETE", "case": args.case, "qualification": "M3_HOLD",
        "performance_claim": False, "clone": cloned, "seed_cost_record": "provenance/seed-proof.json"}
    try:
        initial = benchmark.execute(command["argv"], command["cwd"], env, root / "initial", 900, str(root / "base"), 0.5)
        benchmark.dump(root / "initial/result.json", initial)
        result["initial"] = {"returncode": initial["returncode"], "wall_seconds": initial["wall_seconds"]}
        warm.require(initial["returncode"] == 0, "initial native invocation failed")
        result["initial"]["oracle"] = warm.inspect_phase(root, root / "initial", manifest["seed_artifact"], manifest["mode"])
        result["initial"]["activation"] = warm.activation_evidence(root / "initial", manifest["arm"])
        if manifest["late_retrieval"] is not None:
            # The initial physical-absence record and oracle are already written and never overwritten.
            late_dir = root / "late-retrieval"
            late_dir.mkdir()
            late_command = manifest["late_retrieval"]
            late = benchmark.execute(late_command["argv"], late_command["cwd"], env, late_dir, 900, str(root / "base"), 0.5)
            benchmark.dump(late_dir / "result.json", late)
            result["late_retrieval"] = {"returncode": late["returncode"], "wall_seconds": late["wall_seconds"],
                "cost_scope": "Separate second native invocation; excluded from the initial mode observation"}
            warm.require(late["returncode"] == 0, "late retrieval invocation failed")
            result["late_retrieval"]["oracle"] = warm.inspect_phase(root, late_dir, manifest["seed_artifact"], "toplevel", require_link=False)
            result["late_retrieval"]["activation"] = warm.activation_evidence(late_dir, manifest["arm"])
        result["behavior"] = warm.run_behavior(root, manifest["seed_artifact"], env)
        result["checks_passed"] = True
    except Exception as error:
        result["error"] = type(error).__name__ + ": " + str(error)
    finally:
        stopped = {"returncode": None}
        try:
            (root / "shutdown").mkdir()
            warm.require(benchmark.sha(manifest["binary"]) == manifest["binary_sha256"], "refused changed shutdown binary")
            stopped = benchmark.execute(command["shutdown_argv"], command["cwd"], env, root / "shutdown", 60, str(root / "base"), 0.5)
            benchmark.dump(root / "shutdown/result.json", stopped)
            after = benchmark.snapshot(command["cwd"])
            benchmark.dump(root / "sources-after.json", after)
            result["inputs_unchanged"] = before == after
            result["binary_unchanged"] = benchmark.sha(manifest["binary"]) == manifest["binary_sha256"]
            verify_bundle(frozen, args.bundle_sha256)
            warm.verify_cache(baseline["root"], inventory, baseline["inventory_sha256"], readonly=True)
            result["baseline_and_bundle_unchanged"] = True
        except Exception as error:
            result["cleanup_or_provenance_error"] = type(error).__name__ + ": " + str(error)
        result["shutdown_returncode"] = stopped["returncode"]
        result["lifecycle_seconds"] = (time.monotonic_ns() - lifecycle) / 1e9
        if (result.get("checks_passed") and result.get("inputs_unchanged") and result.get("binary_unchanged")
                and result.get("baseline_and_bundle_unchanged") and stopped["returncode"] == 0):
            result["status"] = "TOPLEVEL_MATERIALIZATION_CAPABILITY_PASS"
        benchmark.dump(root / "result.json", result)
        print(json.dumps({"case": args.case, "status": result["status"], "evidence": str(root)}), flush=True)
    return 0 if result["status"] == "TOPLEVEL_MATERIALIZATION_CAPABILITY_PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
