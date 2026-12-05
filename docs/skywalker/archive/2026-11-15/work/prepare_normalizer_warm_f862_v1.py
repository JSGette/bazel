"""Freeze six fresh disk-cache materialization cases from the proven upstream seed."""
import datetime
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time
import types

sys.dont_write_bytecode = True
import run_normalizer_warm_f862_v1 as admission

COLD_SHA = "b3cb270c8ae3faadff2c5fa9b88f950cd534c595a87e1f0b3eb42a3fed5b7c95"
COLD_ROOT = Path("/home/jgett/skywalker-m3-normalizer-20261114/f862b1ba-v3")


def load_source(name, path):
    module = types.ModuleType(name)
    module.__file__ = str(path)
    sys.modules[name] = module
    exec(compile(path.read_bytes(), str(path), "exec"), module.__dict__)
    return module


def load_helpers(work, cold):
    # Execute only verified source; do not allow unrelated .pyc or live helper revisions.
    for name in ("benchmark", "workload_commands", "m3_normalizer"):
        load_source(name, cold / "skywalker/scripts/skywalker" / (name + ".py"))
    return load_source("m3_normalizer_warm", work / "skywalker/scripts/skywalker/m3_normalizer_warm.py")


def validate_seed(cold, warm):
    """Delegate the unchanged seed contract with this cohort's pinned provenance."""
    return warm.validate_seed(cold, COLD_ROOT / "upstream", COLD_SHA)


def main():
    started = time.monotonic_ns()
    work = Path(__file__).resolve().parent
    cold = work / "results/skywalker-m3-normalizer/f862b1ba-v3/frozen"
    cold_index = admission.verify_bundle(cold, COLD_SHA)
    warm = load_helpers(work, cold)
    warm.require(sys.platform == "linux", "Linux preparation required")
    proof = validate_seed(cold, warm)
    benchmark = warm.benchmark
    output = work / "results/skywalker-m3-normalizer-warm/f862b1ba-v1"
    frozen = output / "frozen"
    baseline = warm.NAMESPACE / "seed-disk-cache"
    warm.require(not output.exists() and not warm.NAMESPACE.exists()
        and warm.NAMESPACE.resolve() == warm.NAMESPACE, "warm registration/output namespace must be unused and canonical")
    for arm in warm.ARMS:
        manifest = warm.read(cold / (arm + "-prepared.json"))
        warm.require(manifest["arm"] == arm and manifest["run_root"] == str(COLD_ROOT / arm)
            and benchmark.sha(manifest["binary"]) == manifest["binary_sha256"], "cold arm or binary changed")
    test_code = (
        "import pathlib,sys,unittest; import prepare_normalizer_warm_f862_v1 as p; "
        "w=pathlib.Path.cwd(); c=w/'results/skywalker-m3-normalizer/f862b1ba-v3/frozen'; "
        "p.admission.verify_bundle(c,p.COLD_SHA); p.load_helpers(w,c); "
        "t=p.load_source('test_m3_normalizer_warm',w/'skywalker/scripts/skywalker/test_m3_normalizer_warm.py'); "
        "r=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromModule(t)); "
        "sys.exit(not r.wasSuccessful())")
    tests = subprocess.run([sys.executable, "-B", "-c", test_code], cwd=work, capture_output=True, text=True)
    warm.require(tests.returncode == 0, "warm oracle tests failed:\n" + tests.stdout + tests.stderr)
    root = Path(proof["root"])
    payload = sum(p.stat().st_size for p in (root / "disk-cache").rglob("*") if p.is_file())
    free = shutil.disk_usage(warm.NAMESPACE.parent.parent).free
    warm.require(free >= payload + 25 * 1024**3, "insufficient baseline copy headroom plus25GiB")
    frozen.mkdir(parents=True)
    (frozen / "provenance").mkdir()
    inventory = frozen / "provenance/seed-disk-cache.jsonl"
    cache = warm.capture_cache(root / "disk-cache", inventory)
    warm.require(cache["files"] > 0, "seed disk cache is empty")
    clone = warm.clone_cache(root / "disk-cache", baseline, inventory, cache["inventory_sha256"], freeze=True)
    warm.verify_cache(root / "disk-cache", inventory, cache["inventory_sha256"])
    cache["seed_source_allocated_bytes"] = cache.pop("allocated_bytes")
    baseline_record = dict(cache, root=str(baseline), clone=clone,
        allocated_bytes=clone["allocated_bytes"],
        source_root=str(root / "disk-cache"), policy="Read-only baseline; each case receives an independent byte copy, no hardlinks")
    proof["baseline"] = baseline_record
    proof["preparation_seconds"] = (time.monotonic_ns() - started) / 1e9
    protocol = {"version": 1, "status": "REGISTERED_BEFORE_WARM_WORKLOAD_EXECUTION", "case_order": list(warm.CASES),
        "seed_proof": "provenance/seed-proof.json", "cold_bundle_sha256": COLD_SHA,
        "scope": "One proven normalizer executable: exact disk-hit digest plus physical absence/presence at the observation boundary",
        "cache_state": "Equal independently copied action-cache payloads; new output bases, JVMs, repository and repo-content caches; OS page cache uncontrolled",
        "resources": warm.read(cold / "protocol-registration-v3.json")["resource_envelope"],
        "required": ["Exact target-owned GoLink disk cache hit with proven digest/size in each initial invocation",
            "Complete successful reachable target BEP and matching default-output metadata",
            "Physical lstat saved before any executable read: minimal absent; toplevel exact regular bytes",
            "Minimal late toplevel retrieval separately timed in the same output base, then original behavior oracle",
            "Candidate window-one trace; paging snapshot failure counters zero (hydration/eviction may be zero on cache hits)",
            "Source/binary/baseline/frozen-bundle unchanged and owned shutdown0"],
        "accounting": "Seed, baseline setup/verification/copy, each native invocation, late retrieval, and behavior charged separately; allocated blocks never added to logical bytes",
        "not_proven": ["Transient writes", "Full closure or unnecessary materialization bytes", "Remote-executor behavior",
            "Graph reuse or native eviction economics", "General semantic coverage", "Performance", "M3 completion"],
        "qualification": "M3_HOLD", "performance_claim": False}
    benchmark.dump(frozen / "protocol-registration-v1.json", protocol)
    benchmark.dump(frozen / "provenance/seed-proof.json", proof)
    (frozen / "provenance/oracle-tests.txt").write_text(tests.stdout + tests.stderr)
    for arm in warm.ARMS:
        cold_manifest = warm.read(cold / (arm + "-prepared.json"))
        shutil.copyfile(cold / (arm + "-prepared.json"), frozen / "provenance" / (arm + "-cold-prepared.json"))
        for mode in warm.MODES:
            case = arm + "-" + mode
            run_root = warm.NAMESPACE / case
            manifest = {"case": case, "arm": arm, "mode": mode, "run_root": str(run_root),
                "binary": cold_manifest["binary"], "binary_sha256": cold_manifest["binary_sha256"],
                "initial": warm.phase_command(cold_manifest["commands"][0], run_root, mode, "initial"),
                "late_retrieval": warm.phase_command(cold_manifest["commands"][0], run_root, "toplevel", "late-retrieval") if mode == "minimal" else None,
                "seed_artifact": proof["artifact"], "baseline": baseline_record,
                "cold_bundle_sha256": COLD_SHA, "seed_proof_sha256": benchmark.sha(frozen / "provenance/seed-proof.json"),
                "protocol_sha256": benchmark.sha(frozen / "protocol-registration-v1.json"),
                "status": "PREPARED_NOT_EXECUTED", "qualification": "M3_HOLD", "performance_claim": False}
            warm.validate_case(manifest, cold_manifest)
            benchmark.dump(frozen / (case + ".json"), manifest)
    for name in list(cold_index["files"]) + ["bundle-sha256.json"]:
        destination = frozen / "provenance/cold-bundle" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(cold / name, destination)
        if name.startswith("skywalker/"):
            destination = frozen / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(cold / name, destination)
    evidence = ["manifest.json", "result.json", "bep.jsonl", "execution.json", "console.log",
        "sources-before.json", "sources-after.json", "shutdown/result.json", "shutdown/console.log",
        "normalizer-behavior/result.json", "normalizer-behavior/switch.yaml", "normalizer-behavior/stdout",
        "normalizer-behavior/stderr", "normalizer-behavior/output/switch.json"]
    for name in evidence:
        destination = frozen / "provenance/seed" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(root / name, destination)
    shutil.copyfile(cold.parent / "upstream-registered-result.json", frozen / "provenance/seed/registered-result.json")
    for name in ("prepare_normalizer_warm_f862_v1.py", "run_normalizer_warm_f862_v1.py",
                 "skywalker/scripts/skywalker/m3_normalizer_warm.py", "skywalker/scripts/skywalker/test_m3_normalizer_warm.py"):
        shutil.copyfile(work / name, frozen / name)
    warm.require(validate_seed(cold, warm) == {key: value for key, value in proof.items()
        if key not in ("baseline", "preparation_seconds")}, "seed proof changed during preparation")
    admission.verify_bundle(cold, COLD_SHA)
    hashes = {p.relative_to(frozen).as_posix(): benchmark.sha(p) for p in sorted(frozen.rglob("*")) if p.is_file()}
    benchmark.dump(frozen / "bundle-sha256.json", {"files": hashes, "prepared_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "qualification": "M3_HOLD", "performance_claim": False, "case_order": list(warm.CASES),
        "dynamic_evidence_location": "Each separately owned warm case root; never inside this frozen bundle"})
    print(json.dumps({"frozen": str(frozen), "bundle_sha256": benchmark.sha(frozen / "bundle-sha256.json"),
        "seed_files": cache["files"], "seed_logical_bytes": cache["logical_bytes"], "cases": list(warm.CASES), "qualification": "M3_HOLD"}), flush=True)


if __name__ == "__main__":
    main()
