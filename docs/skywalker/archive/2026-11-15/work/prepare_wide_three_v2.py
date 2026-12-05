"""Freeze matched v2 capability inputs after preserved v1 timeout; executes no workload."""
import copy
import datetime
import json
from pathlib import Path
import shutil
import sys

work = Path(__file__).resolve().parent
sys.path.insert(0, str(work / "skywalker/scripts/skywalker"))
import benchmark
import m3_wide_three
import workload_cache
import workload_commands
import workload_smoke


def main():
    output = work / "results/skywalker-m3-wide-three"
    v1_path = output / "upstream-wide-three-prepared-v1.json"
    candidate_path = work / "results/skywalker-paging/paging36-binary.json"
    v1, candidate = json.loads(v1_path.read_text()), json.loads(candidate_path.read_text())
    v1_root = Path(v1["run_root"])
    result_path, shutdown_path = v1_root / "result.json", v1_root / "shutdown/result.json"
    result, shutdown = json.loads(result_path.read_text()), json.loads(shutdown_path.read_text())
    if not (result.get("timed_out") is True and result.get("returncode") == -9
            and result.get("shutdown_returncode") == 0 and shutdown.get("returncode") == 0
            and result.get("inputs_unchanged") is True and result.get("binary_unchanged") is True
            and result.get("output_oracle", {}).get("status") == "NOT_RUN"):
        raise ValueError("v1 does not match the preserved timeout diagnosis")
    active = []
    for process in Path("/proc").iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / "cmdline").read_bytes().split(b"\0")
            if ("--output_base=" + str(v1_root / "base")).encode() in argv:
                active.append(process.name)
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
    if active:
        raise ValueError("v1 server/client still active: " + str(active))
    source = v1["commands"][0]
    workload_commands.verify_snapshot({"snapshot": source["cwd"], "readonly": True,
        "inventory": source["inventory"], "inventory_sha256": source["inventory_sha256"]})
    for name, row in v1["behavior_source_justification"].items():
        if benchmark.sha(Path(source["cwd"]) / name) != row["sha256"]:
            raise ValueError("behavior source changed")
    for binary, digest in ((v1["binary"], v1["binary_sha256"]),
                           (candidate["binary"], candidate["binary_sha256"])):
        if benchmark.sha(binary) != digest:
            raise ValueError("registered binary changed")
    shared = {}
    for flag, child in (("repository_cache", "repo-cache"), ("repo_contents_cache", "repo-contents")):
        path = v1_root / child
        if source["argv"].count("--" + flag + "=" + str(path)) != 1:
            raise ValueError("cache differs from exact v1 registration")
        shared[flag] = workload_cache.capture(path, output / ("v2-" + child + "-baseline.jsonl"))
        print(json.dumps({"captured": flag, **shared[flag]["counts"]}), flush=True)
    protocol = copy.deepcopy(v1["capability_protocol"])
    protocol.update(protocol_version=2, prior_registration_sha256=benchmark.sha(output / "protocol-registration-v1.json"))
    protocol["resource_envelope"].update(jobs=4, local_cpu=4, local_memory_mib=4096,
        jvm_heap_mib=1536, active_processor_count=4, GOMAXPROCS_action_env="1",
        build_timeout_seconds=3600,
        caches="verified shared v1 repository download/content caches; fresh per-arm application/output/action/disk caches")
    protocol["cache_state"] = "repository-warm/application-cold"
    protocol["cache_topology"] = {
        "shared": {name: record["identity"]["path"] for name, record in shared.items()},
        "baseline": "Every captured entry rehashed before each arm; later additions allowed and post-run full inventory captured",
        "mtime": "Ignored because Bazel touches recorded-input metadata on cache hits",
        "fresh": ["output_user_root", "output_base", "action cache", "disk action cache", "tmp"],
        "not_shared": ["v1 output base", "v1 disk cache", "analysis graph", "server"],
        "source_of_validity": "Bazel still verifies download checksums and repository predeclared/recorded inputs; inventories attest bytes, not semantic reuse eligibility",
        "symlink_scope": "Records link text only; no claim to pin external symlink target bytes or full hermetic toolchain closure",
        "warmth": "Both arms use identical paths; first arm may add entries. Cache hit equality and OS page-cache equality are not asserted"}
    protocol["changes_from_v1"] = [
        "jobs/local CPU 1 to 4; local memory 1024 to 4096 MiB; JVM heap 512 to 1536 MiB; ActiveProcessorCount 1 to 4",
        "Build timeout 900 to 3600 seconds; worker_max_instances=1 and enormous foreign_cc CPU=1 unchanged",
        "Explicit --action_env=GOMAXPROCS=1 added to both arms; v1 only set client environment",
        "Reuse verified repository download/content caches only; fresh application namespaces",
        "Candidate c0a5c4c48e95349e6c477799171d20549b38876f; v1 candidate682 was prepared but not executed"]
    protocol["v1_outcome"] = {
        "result": str(result_path), "result_sha256": benchmark.sha(result_path),
        "shutdown": str(shutdown_path), "shutdown_sha256": benchmark.sha(shutdown_path),
        "timed_out": True, "returncode": -9, "shutdown_returncode": 0,
        "wall_seconds": result.get("wall_seconds"), "lifecycle_seconds": result.get("lifecycle_seconds"),
        "source_and_binary_unchanged": True, "behavior": "NOT_RUN", "missing_target_completions": 3,
        "diagnosis": "900-second watchdog interrupted foreign_cc openssl build; no observed source-compatibility error. Timeout is an incomplete capability outcome, not success.",
        "capacity_intervention": "Runtime disk capacity expanded from 64 to 80 GiB during v1; preserve as uncontrolled v1 resource intervention",
        "preserved": "All v1 evidence, output base and action cache remain untouched; no performance or economic comparison"}
    protocol_path = output / "protocol-registration-v2.json"
    benchmark.dump(protocol_path, protocol)
    changes = {"--jobs=1": "--jobs=4", "--local_resources=cpu=1": "--local_resources=cpu=4",
        "--local_resources=memory=1024": "--local_resources=memory=4096",
        "--host_jvm_args=-Xmx512m": "--host_jvm_args=-Xmx1536m",
        "--host_jvm_args=-XX:ActiveProcessorCount=1": "--host_jvm_args=-XX:ActiveProcessorCount=4"}
    paths = []
    for arm, binary, digest, revision, extra in (
        ("upstream", v1["binary"], v1["binary_sha256"], None, []),
        ("candidate-c0a5c4c4", candidate["binary"], candidate["binary_sha256"], candidate["revision"],
         ["--experimental_skywalker"])):
        root = Path("/mnt/skywalker-20261113/evidence/m3-wide-three-" + arm + "-v2-20261114")
        if root.exists():
            raise ValueError("output namespace already exists")
        def relocate(value):
            if isinstance(value, str):
                return value.replace(str(v1_root), str(root))
            if isinstance(value, list):
                return [relocate(item) for item in value]
            if isinstance(value, dict):
                return {key: relocate(item) for key, item in value.items()}
            return value
        command = relocate(copy.deepcopy(source))
        for field in ("argv", "shutdown_argv"):
            command[field] = [changes.get(arg, arg) for arg in command[field]]
            command[field][0] = binary
        for flag, record in shared.items():
            prefix = "--" + flag + "="
            command["argv"] = [prefix + record["identity"]["path"] if arg.startswith(prefix) else arg
                               for arg in command["argv"]]
        at = command["argv"].index("--")
        command["argv"][at:at] = ["--action_env=GOMAXPROCS=1", *extra]
        command["create_new_directories"] = [str(root / "tmp"), str(root / "disk-cache")]
        command["environment"]["GOMAXPROCS"] = "1"
        if command["argv"][command["argv"].index("--") + 1:] != list(m3_wide_three.TARGETS):
            raise ValueError("requested target set changed")
        manifest = copy.deepcopy(v1)
        manifest.update(arm=arm, binary=binary, binary_sha256=digest, candidate_commit=revision,
            candidate_provenance_sha256=benchmark.sha(candidate_path) if revision else None,
            build_timeout_seconds=3600, run_root=str(root), commands=[command],
            capability_protocol=protocol, protocol_sha256=benchmark.sha(protocol_path),
            shared_repository_caches=shared, differences_from_upstream_control=extra,
            resource_observation={"utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                "free_disk_bytes": shutil.disk_usage(root.parent).free,
                "runtime_disk_capacity_bytes": shutil.disk_usage(root.parent).total},
            required_before_run=["root resource admission and no overlapping native builds",
                "unused application roots", "frozen harness hash verification", "full source/binary/cache baseline verification by runner"],
            preparation_scope="No build or executable behavior invoked; actual per-arm SDK/toolchain provenance remains required")
        if workload_smoke.build_timeout(manifest) != 3600:
            raise AssertionError("timeout registration")
        path = output / (arm + "-wide-three-prepared-v2.json")
        benchmark.dump(path, manifest)
        paths.append(path)
    frozen = output / "frozen-harness-c0a5c4c4-v2"
    frozen.mkdir(exist_ok=False)
    files = ["skywalker/scripts/skywalker/" + name for name in (
        "benchmark.py", "workload_commands.py", "workload_smoke.py", "workload_cache.py",
        "m3_normalizer.py", "m3_wide_three.py", "test_m3_normalizer.py", "test_m3_wide_three.py", "test_workload_cache.py")]
    files += ["skywalker/docs/skywalker/benchmark-contract.json", "prepare_wide_three_v2.py"]
    hashes = {}
    for name in files:
        destination = frozen / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(work / name, destination)
        hashes[name] = benchmark.sha(destination)
    for path in paths + [protocol_path, output / "protocol-v2-unit-tests.log"]:
        shutil.copyfile(path, frozen / path.name)
        hashes[path.name] = benchmark.sha(path)
    benchmark.dump(frozen / "bundle-sha256.json", {"files": hashes, "qualification": "M3_HOLD",
        "external_cache_inventories": shared, "scope": "Prepared only; preserves failed v1; repository-warm/application-cold; no economics",
        "command": "python3 skywalker/scripts/skywalker/workload_smoke.py <manifest> datadog_wide_three"})
    print(json.dumps({"prepared": [str(path) for path in paths], "frozen": str(frozen),
        "bundle_sha256": benchmark.sha(frozen / "bundle-sha256.json")}))


if __name__ == "__main__":
    main()
