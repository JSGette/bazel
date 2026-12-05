"""Write a non-runnable v2 proposal only; no builds, workload commands, or cache mutation."""
import copy
import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat

work = Path(__file__).resolve().parent
output = work / "results/skywalker-m3-wide-three"
v1_path = output / "upstream-wide-three-prepared-v1.json"
candidate_path = work / "results/skywalker-paging/paging36-binary.json"
v1 = json.loads(v1_path.read_text())
candidate = json.loads(candidate_path.read_text())
runtime = Path("/mnt/skywalker-20261113")
v1_command = v1["commands"][0]
v1_root = Path(v1["run_root"])
cache_paths = {"repository_cache": v1_root / "repo-cache",
               "repo_contents_cache": v1_root / "repo-contents"}
cache_observations = {}
for kind, path in cache_paths.items():
    resolved = path.resolve(strict=True)
    metadata = path.lstat()
    if (path.is_symlink() or not stat.S_ISDIR(metadata.st_mode)
            or resolved.parent != v1_root.resolve(strict=True)):
        raise ValueError("shared repository cache identity differs from owned v1 directory")
    flag = "--" + kind + "=" + str(path)
    if v1_command["argv"].count(flag) != 1:
        raise ValueError("shared cache differs from exact v1 registration")
    cache_observations[kind] = {
        "path": str(path), "realpath": str(resolved), "device": metadata.st_dev,
        "inode": metadata.st_ino, "uid": metadata.st_uid, "gid": metadata.st_gid,
        "mode": oct(stat.S_IMODE(metadata.st_mode)),
        "verification": "OWNED_DIRECTORY_IDENTITY_ONLY; contents mutable until v1 stops",
        "post_v1_content_manifest": None,
    }
memory = {}
for line in Path("/proc/meminfo").read_text().splitlines():
    key, value = line.split(":", 1)
    if key in ("MemAvailable", "MemTotal", "SwapFree", "SwapTotal"):
        memory[key] = int(value.split()[0]) * 1024
changes = {
    "--jobs=1": "--jobs=4", "--local_resources=cpu=1": "--local_resources=cpu=4",
    "--local_resources=memory=1024": "--local_resources=memory=4096",
    "--host_jvm_args=-Xmx512m": "--host_jvm_args=-Xmx1536m",
    "--host_jvm_args=-XX:ActiveProcessorCount=1": "--host_jvm_args=-XX:ActiveProcessorCount=4",
}
arms = []
for arm, binary, digest, revision, extra in (
    ("upstream", v1["binary"], v1["binary_sha256"], None, []),
    ("candidate-c0a5c4c4", candidate["binary"], candidate["binary_sha256"],
     candidate["revision"], ["--experimental_skywalker"])):
    run_root = runtime / "evidence" / ("m3-wide-three-" + arm + "-v2-proposed-20261114")
    if run_root.exists():
        raise ValueError("proposed output namespace already exists")
    if not Path(binary).is_file():
        raise ValueError("attested binary missing")
    def relocate(value):
        if isinstance(value, str):
            return value.replace(str(v1_root), str(run_root))
        if isinstance(value, list):
            return [relocate(item) for item in value]
        if isinstance(value, dict):
            return {key: relocate(item) for key, item in value.items()}
        return value
    command = relocate(copy.deepcopy(v1_command))
    for field in ("argv", "shutdown_argv"):
        command[field] = [changes.get(arg, arg) for arg in command[field]]
        command[field][0] = binary
    for kind, path in cache_paths.items():
        prefix = "--" + kind + "="
        command["argv"] = [prefix + str(path) if arg.startswith(prefix) else arg
                           for arg in command["argv"]]
    position = command["argv"].index("--")
    command["argv"][position:position] = extra
    command["create_new_directories"] = [str(run_root / "tmp"), str(run_root / "disk-cache")]
    command["environment"]["GOMAXPROCS"] = "1"
    command["executed"] = False
    arms.append({"status": "DRAFT_NOT_EXECUTABLE_PENDING_V1_OUTCOME", "arm": arm,
                 "binary": binary, "binary_sha256": digest, "candidate_commit": revision,
                 "binary_pin_source": str(candidate_path if revision else v1_path),
                 "binary_byte_recheck_before_freeze": "REQUIRED",
                 "commands": [command], "run_root": str(run_root),
                 "differences_between_matched_arms": ["Bazel binary", *extra]})
proposal = {
    "schema_version": 1, "status": "DRAFT_NOT_EXECUTABLE_PENDING_V1_OUTCOME",
    "observed_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "v1_outcome": None, "v1_diagnosis": None,
    "prior_evidence": {"registration": str(v1_path),
                       "registration_sha256": hashlib.sha256(v1_path.read_bytes()).hexdigest(),
                       "run_root": str(v1_root), "preserve": "all v1 outcomes, logs, outputs and source/cache provenance"},
    "candidate_provenance": {"path": str(candidate_path),
                             "sha256": hashlib.sha256(candidate_path.read_bytes()).hexdigest(),
                             "attestation": candidate},
    "source_pin": v1["source_pin"],
    "behavior_source_justification": v1["behavior_source_justification"],
    "expected_fields": v1["capability_protocol"]["expected_fields"],
    "behavior": v1["capability_protocol"]["behavior"],
    "gates_unchanged": v1["capability_protocol"]["gates"],
    "proposed_resource_envelope": {
        "jobs": 4, "local_cpu": 4, "local_memory_mib": 4096, "jvm_heap_mib": 1536,
        "active_processor_count": 4, "worker_max_instances": 1,
        "GOMAXPROCS_build_and_actions": "1 (unchanged inherited registered build env; verify actual action env)",
        "build_timeout_seconds": 3600, "version_timeout_seconds_each": 30,
        "shutdown_timeout_seconds": 60,
        "admission": "Root must recheck memory/disk and competing native builds before each arm; no admission asserted here"},
    "cache_state": "repository-warm/application-cold",
    "cache_topology": {
        "shared": cache_observations,
        "fresh_per_arm": ["output_user_root", "output_base", "Bazel action cache", "disk action cache", "tmp"],
        "never_shared": ["v1 output base", "v1 disk/action cache", "running server", "analysis graph"],
        "no_copy_or_move": "Reuse only the two exact verified repository paths in place; v1 ownership/evidence remain intact",
        "warmth_limit": "Downloaded/fetched inputs only; not all requests guaranteed cache hits. First arm may add entries; record before/after. No performance comparison.",
        "gc_limit": "Repo contents cache maintains recorded-input mtimes and shared/exclusive GC locks; content GC remains Bazel-owned. Do not delete or move shared roots."},
    "resource_observation": {"free_disk_bytes": shutil.disk_usage(runtime).free,
                             "memory_bytes": memory, "claim": "point-in-time observation only"},
    "toolchain_implications": [
        "Pinned source, all-rc-disabled configuration, build tags and behavior oracle unchanged.",
        "Default SDK remains go_work_sdk from pinned go.work (go1.26.10); actual resolved SDK/toolchain provenance remains required.",
        "Bazel download cache validates content keys/checksums on reads; repo-content reuse validates predeclared and recorded inputs, including Starlark semantics.",
        "Reuse may create new versions if repo rules observe changed environment, JVM CPU, host paths or output-base-dependent inputs. Do not force reuse or infer full toolchain equivalence from cache path equality.",
        "Repository contents are shared fetched trees referenced through external symlinks, not action results. OS page cache is uncontrolled.",
        "Larger concurrency/heap and warmer repositories change the v1 experiment; v1 remains a separate preserved outcome."
    ],
    "required_before_final_freeze": [
        "Root records actual v1 terminal result and diagnosis; preserve v1 unchanged.",
        "V1 owned server/actions quiesced; successful shutdown or explicit cleanup diagnosis recorded.",
        "Recheck both binary SHA256 pins and full frozen source inventory.",
        "Capture verified repository cache path/device/inode plus content/recorded-input provenance after v1 quiescence; no active mutable cache attestation.",
        "Extend runner with explicit preregistered build timeout=3600 and strict shared-repository-path verification; current frozen r2 runner hardcodes900 and must not run this draft.",
        "Freeze matched runnable manifests and updated runner hashes only after these checks; run roots must still be unused."
    ],
    "performance_claim": False, "qualification": "M3_HOLD",
    "not_proven": v1["capability_protocol"]["not_proven"],
}
path = output / "wide-three-v2-proposal.json"
with path.open("x", encoding="utf-8") as stream:
    json.dump(proposal, stream, indent=2, sort_keys=True)
    stream.write("\n")
print(json.dumps({"status": proposal["status"], "proposal": str(path),
                  "free_disk_bytes": proposal["resource_observation"]["free_disk_bytes"]}))
