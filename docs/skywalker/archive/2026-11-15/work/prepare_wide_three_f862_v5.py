"""Freeze an unsorted-log capability experiment after v4's preserved server OOM."""
import copy
import datetime
import gzip
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import types

sys.dont_write_bytecode = True
WORK = Path(__file__).resolve().parent
V4_SHA = "6f935de1f9bd42d22417bc3f153b37106a5d642082cc5b291c345bc234daa8b0"
OLD_NAMESPACE = "/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v4"
NEW_NAMESPACE = "/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v5"
ARMS = ("upstream", "candidate", "candidate_action_paging_zero")
BASE = "86c127470f4b0ab25a066788d8436e5cde1e9a0d"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def dump(path, value):
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def replace_once(text, old, new):
    require(text.count(old) == 1, "runner adaptation anchor changed: " + old)
    return text.replace(old, new, 1)


def git_source_command(repository):
    """Read a Windows-managed worktree from WSL without changing its .git pointer."""
    metadata = repository / ".git"
    if metadata.is_file():
        pointer = metadata.read_text().strip()
        require(pointer.startswith("gitdir: "), "unrecognized worktree git metadata pointer")
        target = pointer.removeprefix("gitdir: ")
        if len(target) >= 3 and target[1] == ":" and target[2] in "/\\":
            converted = subprocess.run(["wslpath", "-u", target], capture_output=True, text=True)
            require(converted.returncode == 0,
                    "failed to map Windows gitdir into WSL: " + converted.stderr.strip())
            target = converted.stdout.strip()
        metadata = Path(target)
        if not metadata.is_absolute():
            metadata = repository / metadata
    metadata = metadata.resolve()
    require(metadata.is_dir(), "resolved git metadata directory is unavailable: " + str(metadata))
    return ["git", "-c", "safe.directory=" + str(repository),
            "--git-dir=" + str(metadata), "--work-tree=" + str(repository)]


def main():
    require(sys.platform == "linux", "Linux source/evidence paths required")
    previous = WORK / "results/skywalker-m3-wide-three/f862b1ba-v4"
    prior = previous / "frozen"
    output = WORK / "results/skywalker-m3-wide-three/f862b1ba-v5"
    frozen = output / "frozen"
    require(not output.exists(), "v5 evidence directory must be unused")
    require(sha(prior / "bundle-sha256.json") == V4_SHA, "v4 bundle index changed")
    bundle = read(prior / "bundle-sha256.json")
    for name, digest in bundle["files"].items():
        path = prior / name
        require(not Path(name).is_absolute() and ".." not in Path(name).parts
                and path.resolve().is_relative_to(prior.resolve()) and sha(path) == digest,
                "v4 frozen member changed: " + name)
    require({p.relative_to(prior).as_posix() for p in prior.rglob("*")
             if p.is_file() and p != prior / "bundle-sha256.json"} == set(bundle["files"]),
            "v4 bundle has unregistered or missing files")
    sys.path.insert(0, str(prior / "skywalker/scripts/skywalker"))
    import workload_commands
    import workload_smoke
    old_manifests = {arm: read(prior / (arm + "-prepared.json")) for arm in ARMS}
    command = old_manifests["upstream"]["commands"][0]
    require(old_manifests["upstream"]["source_base"] == BASE, "upstream source base differs")
    workload_commands.verify_snapshot({"snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    for manifest in old_manifests.values():
        require(sha(manifest["binary"]) == manifest["binary_sha256"], "registered executable changed")
    root = Path(OLD_NAMESPACE) / "upstream"
    result = read(root / "result.json")
    wrapper = read(previous / "upstream-registered-result.json")
    require(result["status"] == "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE" and result["returncode"] == 33
            and result["timed_out"] is False and result["inputs_unchanged"] is True
            and result["binary_unchanged"] is True and result["shutdown_returncode"] == 0
            and result["output_oracle"]["status"] == "NOT_RUN" and result["bep"]["complete"] is False,
            "v4 upstream no longer matches preserved OOM outcome")
    require(wrapper["status"] == "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE"
            and wrapper["runner_returncode"] == 1
            and wrapper["workload_result_sha256"] == sha(root / "result.json")
            and read(root / "manifest.json")["prepared"] == old_manifests["upstream"],
            "v4 outcome is not bound to its frozen registration")
    require(read(root / "shutdown/result.json")["returncode"] == 0
            and read(root / "shutdown/process-samples.json")[-1]["processes"] == [],
            "v4 shutdown or observed owned-process quiescence differs")
    require(sha(root / "sources-before.json") == sha(root / "sources-after.json"), "v4 source inventories differ")
    console = (root / "console.log").read_text(errors="replace")
    jvm = (root / "base/server/jvm.out").read_text(errors="replace")
    require("Build completed successfully, 15604 total actions" in console
            and "Server terminated abruptly" in console and "Java heap space" in jvm
            and "bep-local-writer" in jvm and (root / "execution.json").stat().st_size == 0,
            "v4 observed completion/OOM/evidence state differs")
    events = [json.loads(line) for line in (root / "bep.jsonl").read_text().splitlines()]
    completions = [e for e in events if "targetCompleted" in e.get("id", {})]
    targets = command["argv"][command["argv"].index("--") + 1:]
    require(len(completions) == 3 and {e["id"]["targetCompleted"]["label"] for e in completions} == set(targets)
            and all(e.get("completed", {}).get("success") is True for e in completions)
            and not any("buildFinished" in e.get("id", {}) for e in events), "v4 BEP fragment differs")
    trace = json.loads(gzip.decompress((root / "profile.json.gz").read_bytes()))["traceEvents"]
    heaps = [e for e in trace if e.get("name") == "Memory usage (Bazel)"]
    samples = read(root / "process-samples.json")
    server_pss = []
    for sample in samples:
        pid = (sample.get("server") or {}).get("pid")
        row = next((row for row in sample["processes"] if row["pid"] == pid), None)
        if row and row["pss_bytes"] is not None:
            server_pss.append({"elapsed_ns": sample["elapsed_ns"], "pss_bytes": row["pss_bytes"]})
    require(heaps and server_pss, "v4 diagnostic memory observations missing")
    diagnostics = {"status": "FAILED_INVOCATION_WITH_INCOMPLETE_EVIDENCE", "returncode": 33,
        "console_reported_total_actions": 15604, "console_reported_build_success": True,
        "successful_target_completion_events": [e["id"] for e in completions],
        "build_finished_event_present": False, "execution_json_bytes": 0, "behavior": "NOT_RUN",
        "client_wall_seconds": result["wall_seconds"], "profile_last_timestamp": max(e.get("ts", 0) for e in trace),
        "last_profile_event": max(trace, key=lambda e: e.get("ts", 0)),
        "profile_heap_counter_max": max(heaps, key=lambda e: e["args"]["memory"]),
        "profile_heap_counter_last": heaps[-1], "sampled_server_pss_peak": max(server_pss, key=lambda row: row["pss_bytes"]),
        "memory_scope": "Diagnostic profile/process samples only; PSS is not Java heap; profile ends before failed finalization and does not bound its peak",
        "diagnosis": "Server Java heap exhaustion during command finalization; retaining owner and allocation site are not established",
        "bep_writer_root_cause_proven": False, "sorted_execution_log_root_cause_proven": False,
        "shutdown_returncode": 0, "observed_owned_processes_after_shutdown": 0,
        "source_and_binary_unchanged": True, "qualification": "M3_HOLD", "performance_claim": False}
    decisions = {"upstream": diagnostics}
    for arm in ARMS[1:]:
        require(not (Path(OLD_NAMESPACE) / arm).exists()
                and not (previous / (arm + "-resource-admission.json")).exists()
                and not (previous / (arm + "-registered-result.json")).exists(), "v4 arm was executed: " + arm)
        decisions[arm] = {"status": "NOT_RUN_AFTER_UPSTREAM_FINALIZATION_OOM", "build_outcome": "NOT_RUN",
            "is_build_failure": False, "prepared_manifest_sha256": sha(prior / (arm + "-prepared.json")),
            "reason": "Preserve the failed control; register the same evidence-writing intervention for all v5 arms"}
    source_paths = ["exec/StableSort.java", "exec/ExecutionOptions.java", "exec/ExpandedSpawnLogContext.java",
                    "bazel/SpawnLogModule.java", "buildeventstream/transports/FileTransport.java",
                    "buildeventstream/transports/JsonFormatFileTransport.java"]
    native_sources = {}
    repository = WORK / "skywalker"
    git_command = git_source_command(repository)
    for suffix in source_paths:
        name = "src/main/java/com/google/devtools/build/lib/" + suffix
        captured = subprocess.run(git_command + ["show", BASE + ":" + name],
                                  cwd=repository, capture_output=True)
        require(captured.returncode == 0, "git show failed for " + BASE + ":" + name
                + " (exit " + str(captured.returncode) + "): "
                + captured.stderr.decode(errors="replace").strip())
        native_sources[name] = captured.stdout
    stable = native_sources["src/main/java/com/google/devtools/build/lib/exec/StableSort.java"].decode()
    options = native_sources["src/main/java/com/google/devtools/build/lib/exec/ExecutionOptions.java"].decode()
    expanded = native_sources["src/main/java/com/google/devtools/build/lib/exec/ExpandedSpawnLogContext.java"].decode()
    require("ArrayList<SpawnExec> inputs = new ArrayList<>();" in stable and "inputs.add(ex);" in stable
            and 'name = "execution_log_sort"' in options and 'defaultValue = "true"' in options
            and "Set to false to avoid potentially significant CPU and memory usage at the end of" in options
            and "StableSort.stableSort(rawInputStream, convertedOutputStream);" in expanded
            and "while ((ex = rawInputStream.read()) != null)" in expanded,
            "pinned source no longer supports the registered intervention")
    intervention = {"matched_added_flag": "--noexecution_log_sort", "source_revision": BASE,
        "question": "Does bypassing final execution-log sorting permit complete evidence at the unchanged 1536 MiB heap?",
        "source_evidence": "Expanded JSON is converted at close; sorted mode materializes all SpawnExec records plus dependency indexes; unsorted conversion writes records sequentially",
        "oracle_order_independence": "Frozen producer oracle parses every record, checks all spawn statuses, counts uncached compilation, and selects each link by output identity/owner/digest; no check depends on record order",
        "oracle_limits": "Existing Python oracle still reads expanded JSON into memory; no claim that all evidence processing is bounded",
        "replaces_proposed_heap_increase": {"proposed_jvm_heap_mib": 4096, "proposal_executed": False,
            "selected_jvm_heap_mib": 1536, "selected_minimum_available_memory_gib": 6},
        "oom_retaining_owner_proven": False, "instrumentation_overhead_qualified": False,
        "compiler_flags_changed": False, "source_or_toolchain_modified": False}
    runner_source = prior / "run_verified_wide_f862_v4.py"
    runner = runner_source.read_text(encoding="utf-8")
    strict_flag = ('    require([arg for arg in argv if arg.startswith("--execution_log_sort")\n'
        '             or arg.startswith("--noexecution_log_sort")] == ["--noexecution_log_sort"]\n'
        '            and argv[argv.index("--noexecution_log_sort") + 1] == "--",\n'
        '            "execution log sorting flag must be the single bare negative flag before targets")\n')
    adaptations = [
        ('NAMESPACE = Path("' + OLD_NAMESPACE + '")', 'NAMESPACE = Path("' + NEW_NAMESPACE + '")'),
        ('bundle["files"]["run_verified_wide_f862_v4.py"]', 'bundle["files"]["run_verified_wide_f862_v5.py"]'),
        ('    exact_option(argv, "host_linkopt", "-lstdc++")', strict_flag + '    exact_option(argv, "host_linkopt", "-lstdc++")'),
    ]
    for old, new in adaptations:
        runner = replace_once(runner, old, new)
    admission = types.ModuleType("frozen_v5_admission")
    admission.__file__ = str(frozen / "run_verified_wide_f862_v5.py")
    exec(compile(runner, admission.__file__, "exec"), admission.__dict__)
    protocol = copy.deepcopy(read(prior / "protocol-registration-v4.json"))
    protocol.pop("changes_from_v3")
    protocol.update(protocol_version=5, prior_registration_sha256=sha(prior / "protocol-registration-v4.json"),
        prior_bundle_sha256=V4_SHA, evidence_writing_intervention=intervention,
        prior_outcome="Upstream reported build success but exited33 with Java heap OOM, incomplete BEP, and empty execution JSON; candidate arms not run",
        changes_from_v4=["Add matched --noexecution_log_sort only; preserve JSON records and all original behavior/producer oracles",
            "Keep JVM1536 MiB, minimum available memory6 GiB, jobs4/CPU4/local memory4096 MiB and timeout3600s",
            "Fresh isolated v5 namespaces; no previous cache populations reused; upstream remains first"])
    require(protocol["resource_envelope"]["jvm_heap_mib"] == 1536
            and protocol["resource_envelope"]["minimum_available_memory_gib"] == 6, "resource envelope drifted")
    manifests = {}
    for arm in ARMS:
        original = old_manifests[arm]
        root_new = Path(NEW_NAMESPACE) / arm
        def relocate(value):
            if isinstance(value, str):
                return value.replace(original["run_root"], str(root_new))
            if isinstance(value, list):
                return [relocate(item) for item in value]
            if isinstance(value, dict):
                return {key: relocate(item) for key, item in value.items()}
            return value
        manifest = copy.deepcopy(original)
        command_new = relocate(original["commands"][0])
        command_new["argv"].insert(command_new["argv"].index("--"), "--noexecution_log_sort")
        manifest.update(schema_version=5, commands=[command_new], run_root=str(root_new), capability_protocol=protocol,
            prior_prepared_manifest_sha256=sha(prior / (arm + "-prepared.json")), prior_bundle_sha256=V4_SHA,
            matched_configuration_flags=["--host_linkopt=-lstdc++", "--noexecution_log_sort"],
            evidence_writing_intervention=intervention)
        manifest.pop("protocol_sha256")
        admission.validate_manifest(manifest, arm)
        require(workload_smoke.build_timeout(manifest) == 3600, "watchdog changed")
        manifests[arm] = manifest
    frozen.mkdir(parents=True, exist_ok=False)
    dump(frozen / "protocol-registration-v5.json", protocol)
    dump(frozen / "v4-outcomes-and-v5-decision.json", {"v4_bundle_sha256": V4_SHA, "arms": decisions,
        "evidence_writing_intervention": intervention, "qualification": "M3_HOLD", "performance_claim": False})
    dump(frozen / "runner-adaptation.json", {"source": str(runner_source), "source_sha256": sha(runner_source),
        "replacements": [{"old": old, "new": new} for old, new in adaptations], "all_other_runner_bytes_unchanged": True})
    for arm, manifest in manifests.items():
        manifest["protocol_sha256"] = sha(frozen / "protocol-registration-v5.json")
        dump(frozen / (arm + "-prepared.json"), manifest)
    (frozen / "run_verified_wide_f862_v5.py").write_text(runner, encoding="utf-8")
    shutil.copyfile(__file__, frozen / "prepare_wide_three_f862_v5.py")
    for name in bundle["files"]:
        destination = frozen / name if name.startswith(("skywalker/", "provenance/")) else frozen / "provenance/v4-frozen" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(prior / name, destination)
    shutil.copyfile(prior / "bundle-sha256.json", frozen / "provenance/v4-frozen/v4-bundle-sha256.json")
    evidence_names = ["manifest.json", "result.json", "console.log", "bep.jsonl", "execution.json",
        "profile.json.gz", "process-samples.json", "sources-before.json", "sources-after.json",
        "shutdown/result.json", "shutdown/console.log", "shutdown/process-samples.json",
        "base/server/jvm.out", "base/java.log", "base/failure_detail.rawproto", "base/blaze_oomed"]
    proof = {}
    for name in evidence_names:
        source = root / name
        destination = frozen / "provenance/v4-upstream-failure" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        expected = sha(source)
        shutil.copyfile(source, destination)
        require(sha(destination) == expected, "v4 failure evidence changed while preserving: " + name)
        proof[name] = {"original": str(source), "sha256": expected, "bytes": destination.stat().st_size}
    for name in ("upstream-registered-result.json", "upstream-resource-admission.json"):
        shutil.copyfile(previous / name, frozen / "provenance/v4-upstream-failure" / name)
    dump(frozen / "v4-failure-evidence-index.json", proof)
    source_index = {}
    for name, contents in native_sources.items():
        destination = frozen / "provenance/upstream-source" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(contents)
        source_index[name] = {"git_revision": BASE, "sha256": sha(destination), "bytes": len(contents)}
    dump(frozen / "upstream-source-evidence.json", {"files": source_index,
        "access": {"repository": str(repository), "git_options": git_command[1:],
                   "worktree_pointer_modified": False, "source_revision": BASE}})
    hashes = {p.relative_to(frozen).as_posix(): sha(p) for p in sorted(frozen.rglob("*")) if p.is_file()}
    dump(frozen / "bundle-sha256.json", {"files": hashes, "prior_bundle_sha256": V4_SHA,
        "prepared_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "arm_order": list(ARMS),
        "qualification": "M3_HOLD", "performance_claim": False,
        "scope": "Preparation only; source-supported evidence-writing experiment; no heap increase, workload execution, or oracle relaxation",
        "dynamic_evidence_location": "Sibling admission/result files and registered fresh /home v5 roots"})
    print(json.dumps({"prepared": list(ARMS), "frozen": str(frozen), "bundle_sha256": sha(frozen / "bundle-sha256.json"),
        "status": "PREPARED_NOT_EXECUTED", "qualification": "M3_HOLD"}), flush=True)


if __name__ == "__main__":
    main()
