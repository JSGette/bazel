"""Freeze three fresh wide capability arms; performs no build or executable behavior."""
import copy
import datetime
import json
from pathlib import Path
import re
import shutil
import sys

sys.dont_write_bytecode = True
work = Path(__file__).resolve().parent
sys.path.insert(0, str(work / "skywalker/scripts/skywalker"))
import benchmark
import m3_wide_three as wide
import workload_commands
import workload_smoke
import run_verified_wide_f862_v3 as admission


def main():
    admission.require(sys.platform == "linux", "preparation requires the Linux snapshot paths")
    output = work / "results/skywalker-m3-wide-three/f862b1ba-v3"
    admission.require(not output.exists(), "v3 evidence directory already exists")
    base_path = work / "results/skywalker-go/registrations/replay-upstream_skymeld-v2.json"
    candidate_path = work / "results/skywalker-paging/paging160-binary.json"
    prior_path = work / "results/skywalker-m3-wide-three/protocol-registration-v2.json"
    previous_manifest_path = work / "results/skywalker-m3-wide-three/upstream-wide-three-prepared-v1.json"
    cancellation_path = work / "results/skywalker-m3-wide-three/upstream-v2-user-purge-cancellation.json"
    contract_path = work / "skywalker/docs/skywalker/benchmark-contract.json"
    base, candidate, prior, previous, contract = [json.loads(path.read_text(encoding="utf-8"))
        for path in (base_path, candidate_path, prior_path, previous_manifest_path, contract_path)]
    admission.require(base["binary"] == admission.UPSTREAM
        and base["binary_sha256"] == admission.UPSTREAM_SHA, "upstream registration differs")
    admission.require(candidate["binary"] == admission.CANDIDATE
        and candidate["binary_sha256"] == admission.CANDIDATE_SHA
        and candidate["revision"] == admission.REVISION, "candidate provenance differs")
    for binary, digest in ((admission.UPSTREAM, admission.UPSTREAM_SHA),
                           (admission.CANDIDATE, admission.CANDIDATE_SHA)):
        admission.require(benchmark.sha(binary) == digest, "registered binary changed")
    matches = [command for command in base["commands"] if command["name"] == "datadog_wide_three"]
    admission.require(len(matches) == 1, "expected one wide source command")
    source_command = matches[0]
    pin = contract["workloads"]["datadog_wide_three"]
    admission.require(source_command["source_revision"] == pin["revision"]
        and source_command["git_tree"] == pin["git_tree"]
        and pin["revision"] == "c20cfc1c158a71fab3be6e53515d1a18cfb0b220"
        and pin["git_tree"] == "f8c826f2939c3e235da64e94dc374c7a2d856f33",
        "wide source differs from frozen contract")
    admission.require(source_command["inventory_sha256"] ==
        "5008eceb1d088a27cd7716c2df0867e7faeb6d1404cdcecba55e40683f32a233", "source inventory differs")
    workload_commands.verify_snapshot({"snapshot": source_command["cwd"], "readonly": True,
        "inventory": source_command["inventory"], "inventory_sha256": source_command["inventory_sha256"]})
    source = Path(source_command["cwd"])
    justifications = previous["behavior_source_justification"]
    for name, row in justifications.items():
        admission.require(benchmark.sha(source / name) == row["sha256"], "behavior source changed: " + name)
    milestone = json.loads((source / "release.json").read_text())["current_milestone"]
    sdk = re.search(r"^go (\S+)$", (source / "go.work").read_text(), re.MULTILINE).group(1)
    payload = re.search(r'AGENT_PAYLOAD_VERSION = "([^"]+)"',
                        (source / "tasks/agent_payload_version.bzl").read_text()).group(1)
    expected = {"version": milestone + "-localbuild", "commit": "dev",
                "serialization": payload, "go": "go" + sdk}
    admission.require(expected == wide.EXPECTED == prior["expected_fields"], "version oracle differs")
    admission.require(list(wide.TARGETS) == admission.TARGETS, "target oracle differs")
    cancellation = json.loads(cancellation_path.read_text())
    admission.require(cancellation["registration_valid_for_resume"] is False
        and cancellation["build_outcome"].startswith("NOT_RUN"), "v2 purge record differs")
    provenance = {"base-registration.json": base_path, "candidate-binary.json": candidate_path,
                  "prior-protocol-v2.json": prior_path, "prior-upstream-v1.json": previous_manifest_path,
                  "v2-purge-cancellation.json": cancellation_path}
    for field in ("build_log", "commit_proof", "source_verification"):
        path = Path(candidate[field])
        admission.require(benchmark.sha(path) == candidate[field + "_sha256"], "candidate evidence changed: " + field)
        provenance["candidate-" + field.replace("_", "-") + path.suffix] = path
    protocol = {
        "protocol_version": 3, "status": "REGISTERED_BEFORE_WORKLOAD_EXECUTION",
        "workload": "datadog_wide_three", "source_revision": pin["revision"],
        "source_git_tree": pin["git_tree"], "targets": admission.TARGETS,
        "expected_fields": expected, "behavior": prior["behavior"],
        "arm_order": list(admission.ARMS), "candidate_revision": admission.REVISION,
        "prior_registration_sha256": benchmark.sha(prior_path),
        "prior_outcome": "v1 timed out; v2 cancelled before build for cache purge; neither is a successful baseline",
        "cache_state": "repository-cold/application-cold",
        "cache_topology": {"shared": [], "fresh_per_arm": ["output_user_root", "output_base",
            "repository_cache", "repo_contents_cache", "action cache", "disk action cache", "tmp"],
            "os_cache": "warm/uncontrolled; no global cache flush", "seeding": "none",
            "source_of_validity": "Bazel verifies repository downloads/recorded inputs; namespace isolation is not a hermetic closure proof"},
        "resource_envelope": {"jobs": 4, "local_cpu": 4, "local_memory_mib": 4096,
            "jvm_heap_mib": 1536, "active_processor_count": 4, "worker_max_instances": 1,
            "foreign_cc_enormous_cpu": 1, "GOMAXPROCS_client_env": "1", "GOMAXPROCS_action_env": "1",
            "build_timeout_seconds": 3600, "shutdown_timeout_seconds": 60, "version_timeout_seconds_each": 30,
            "minimum_free_disk_gib": 40, "minimum_available_memory_gib": 6,
            "enforcement_scope": "Bazel scheduling/JVM flags, not hard CPU/memory cgroup limits",
            "rc": "all rc files disabled", "overlap": "no other native build/test client observed at admission"},
        "changes_from_v2": ["Current f862b1ba candidate binary; upstream unchanged",
            "Fresh isolated repository/output/action caches on the /home filesystem; purged v1 caches are not reused",
            "Three arms: ordinary candidate, upstream, candidate with action payload target zero",
            "Candidate target window one and progress trace explicitly registered; trace is an instrumentation difference",
            "v2 scheduling/JVM resources and 3600-second watchdog retained"],
        "gates": prior["gates"] + ["candidate trace has contiguous sequence, start/end endpoints, and exactly one admission/completion per target",
            "trace never has more than one active target and ends with none",
            "forced action paging emits exactly one parsed runtime snapshot with positive hydration/eviction, zero target bytes, and zero failure counters; unsupported counts remain visible"],
        "not_proven": prior["not_proven"] + ["complete identity/observation denominator",
            "all seven M3 cache/edit/newcomer cohorts", "minimal-output unnecessary byte count",
            "cross-arm byte equality", "storage traces and aggregate memory/CPU qualification"],
        "post_failure_policy": prior["post_failure_policy"], "qualification": "M3_HOLD", "performance_claim": False}
    manifests = {}
    changes = {"--jobs=1": "--jobs=4", "--local_resources=cpu=1": "--local_resources=cpu=4",
        "--local_resources=memory=1024": "--local_resources=memory=4096",
        "--host_jvm_args=-Xmx512m": "--host_jvm_args=-Xmx1536m",
        "--host_jvm_args=-XX:ActiveProcessorCount=1": "--host_jvm_args=-XX:ActiveProcessorCount=4"}
    old_root = str(Path(source_command["create_new_directories"][0]).parent)
    for arm in admission.ARMS:
        root = admission.NAMESPACE / arm
        admission.canonical_unused_root(root, arm)
        def relocate(value):
            if isinstance(value, str):
                return value.replace(old_root, str(root))
            if isinstance(value, list):
                return [relocate(item) for item in value]
            if isinstance(value, dict):
                return {key: relocate(item) for key, item in value.items()}
            return value
        command = relocate(copy.deepcopy(source_command))
        binary, digest = ((admission.UPSTREAM, admission.UPSTREAM_SHA) if arm == "upstream"
                          else (admission.CANDIDATE, admission.CANDIDATE_SHA))
        for field in ("argv", "shutdown_argv"):
            command[field] = [changes.get(arg, arg) for arg in command[field]]
            command[field][0] = binary
        at = command["argv"].index("--")
        command["argv"][at:at] = ["--action_env=GOMAXPROCS=1", *admission.extra_flags(arm)]
        command["create_new_directories"] = [str(root / name) for name in admission.CHILDREN]
        command["environment"]["GOMAXPROCS"] = "1"
        manifest = {"schema_version": 3, "status": "PREPARED_NOT_EXECUTED", "arm": arm,
            "binary": binary, "binary_sha256": digest,
            "candidate_commit": None if arm == "upstream" else admission.REVISION,
            "source_base": base["source_base"], "source_pin": pin, "run_root": str(root),
            "commands": [command], "build_timeout_seconds": 3600, "capability_protocol": protocol,
            "base_registration_sha256": benchmark.sha(base_path), "contract_sha256": benchmark.sha(contract_path),
            "candidate_provenance_sha256": None if arm == "upstream" else benchmark.sha(candidate_path),
            "behavior_source_justification": justifications, "differences_from_upstream_control": admission.extra_flags(arm),
            "toolchain_scope": "Source declarations pinned; resolved SDK/compiler/sysroot/platform attestation pending",
            "build_environment_scope": "benchmark SAFE_ENV plus registered environment, captured at run; not hermetic",
            "required_before_run": ["frozen bundle verification", "fresh canonical owned namespaces",
                "binary and read-only snapshot verification", "resource admission and no concurrent native build clients"],
            "qualification": "M3_HOLD", "performance_claim": False}
        admission.validate_manifest(manifest, arm)
        admission.require(workload_smoke.build_timeout(manifest) == 3600, "timeout validation differs")
        manifests[arm] = manifest
    frozen = output / "frozen"
    frozen.mkdir(parents=True, exist_ok=False)
    protocol_path = frozen / "protocol-registration-v3.json"
    benchmark.dump(protocol_path, protocol)
    for arm, manifest in manifests.items():
        manifest["protocol_sha256"] = benchmark.sha(protocol_path)
        benchmark.dump(frozen / (arm + "-prepared.json"), manifest)
    files = ["skywalker/scripts/skywalker/" + name for name in (
        "benchmark.py", "workload_commands.py", "workload_smoke.py", "workload_cache.py",
        "m3_normalizer.py", "m3_wide_three.py", "test_m3_normalizer.py", "test_m3_wide_three.py",
        "test_workload_cache.py")]
    files += ["skywalker/docs/skywalker/benchmark-contract.json", "prepare_wide_three_f862_v3.py",
              "run_verified_wide_f862_v3.py"]
    for name in files:
        destination = frozen / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(work / name, destination)
    for name, source_path in provenance.items():
        destination = frozen / "provenance" / name
        destination.parent.mkdir(exist_ok=True)
        shutil.copyfile(source_path, destination)
    hashes = {path.relative_to(frozen).as_posix(): benchmark.sha(path)
              for path in sorted(frozen.rglob("*")) if path.is_file()}
    benchmark.dump(frozen / "bundle-sha256.json", {"schema_version": 1, "files": hashes,
        "prepared_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "arm_order": list(admission.ARMS), "qualification": "M3_HOLD", "performance_claim": False,
        "scope": "Immutable preparation inputs only; no workload, behavior, or unit test executed by preparer",
        "dynamic_evidence_location": "Sibling admission/result files and each registered /home run root"})
    print(json.dumps({"prepared": list(manifests), "frozen": str(frozen),
        "bundle_sha256": benchmark.sha(frozen / "bundle-sha256.json"),
        "scope": "PREPARED_NOT_EXECUTED", "qualification": "M3_HOLD"}), flush=True)


if __name__ == "__main__":
    main()
