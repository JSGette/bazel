"""Admit one frozen f862b1ba wide capability arm; never qualify M3 or performance."""
import argparse
from collections import Counter
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys


REVISION = "37efb74ca9479cfa0f5d36ee421a35f3cbc44ec5"
CANDIDATE = "/home/jgett/skywalker-binaries-20261114/skywalker-37efb74c-linux-x86_64"
CANDIDATE_SHA = "95b842bd87d66bd2c68cd7efc65234fd084bc0b8394cbf617e2225679346c39d"
UPSTREAM = "/mnt/skywalker-20261113/binaries/bazel-upstream-86c127"
UPSTREAM_SHA = "b8270f1250db2a69e2a437bb989de9c5b052954752d0c19e5f44374effd31d7b"
NAMESPACE = Path("/home/jgett/skywalker-m3-wide-20261114/37efb74c-page-coverage-v1")
ARMS = ("candidate_action_paging_zero",)
TARGETS = ["//cmd/cluster-agent:cluster-agent", "//cmd/process-agent:process-agent",
           "//cmd/trace-agent:trace-agent", "//skywalker_late_tools:verify"]
CHILDREN = ("tmp", "repo-cache", "repo-contents", "disk-cache")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def dump(path, value):
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def extra_flags(arm):
    require(arm in ARMS, "unknown arm")
    if arm == "upstream":
        return []
    flags = ["--experimental_skywalker", "--experimental_skywalker_trace",
             "--experimental_skywalker_target_window=1"]
    if arm == "candidate_action_paging_zero":
        flags += ["--experimental_skywalker_page_action_values",
                  "--experimental_skywalker_action_payload_target_bytes=0"]
    return flags + ['--experimental_skywalker_page_runfiles_values', '--experimental_skywalker_runfiles_profile=wide-census-v1', '--experimental_skywalker_paging_budget_bytes=1073741824', '--experimental_skywalker_configured_target_census']


def canonical_unused_root(root, arm):
    require(root == NAMESPACE / arm and root.is_absolute(), "unexpected owned run root")
    require(root.resolve() == root, "run root contains a symlink or noncanonical component")
    require(not root.exists() and not root.is_symlink(), "run root must be unused")


def exact_option(argv, name, value):
    prefix = "--" + name + "="
    require("--" + name not in argv, "split option is not registered: " + name)
    require([arg for arg in argv if arg.startswith(prefix)] == [prefix + str(value)],
            "missing, duplicate, or changed option: " + name)


def validate_manifest(manifest, arm):
    """Validate the cold cache namespace even though the shared-cache helper skips it."""
    require(manifest["arm"] == arm and manifest["status"] == "PREPARED_NOT_EXECUTED",
            "arm or preparation status differs")
    require(manifest.get("performance_claim") is False and manifest["qualification"] == "M3_HOLD",
            "capability scope differs")
    require("shared_repository_caches" not in manifest, "v3 must not inherit shared v1/v2 caches")
    require(len(manifest["commands"]) == 1, "expected one registered command")
    command = manifest["commands"][0]
    require(command["name"] == "datadog_wide_three" and command["executed"] is False,
            "unexpected workload command")
    root = Path(manifest["run_root"])
    canonical_unused_root(root, arm)
    require(command["create_new_directories"] == [str(root / name) for name in CHILDREN],
            "fresh cache/temp directories differ")
    binary, digest = ((UPSTREAM, UPSTREAM_SHA) if arm == "upstream"
                      else (CANDIDATE, CANDIDATE_SHA))
    require(manifest["binary"] == binary and manifest["binary_sha256"] == digest,
            "binary identity differs")
    require(manifest.get("candidate_commit") == (None if arm == "upstream" else REVISION),
            "candidate source revision differs")
    argv, shutdown = command["argv"], command["shutdown_argv"]
    require(argv.count("build") == 1 and argv.count("--") == 1, "unexpected build command")
    require(argv[argv.index("--") + 1:] == TARGETS, "requested targets differ")
    require(shutdown[-1] == "shutdown" and "build" not in shutdown, "unexpected shutdown command")
    for args in (argv, shutdown):
        require(args[0] == binary and args.count("--ignore_all_rc_files") == 1,
                "binary/rc isolation differs")
        exact_option(args, "output_user_root", root / "user")
        exact_option(args, "output_base", root / "base")
        require([arg for arg in args if arg.startswith("--host_jvm_args=")] == [
            "--host_jvm_args=-Xmx1536m", "--host_jvm_args=-XX:ActiveProcessorCount=4",
            "--host_jvm_args=-Djava.io.tmpdir=" + str(root / "tmp")], "JVM settings differ")
    require(argv[1:argv.index("build")] == shutdown[1:-1], "startup/shutdown settings differ")
    for flag, child in (("repository_cache", "repo-cache"), ("repo_contents_cache", "repo-contents"),
                        ("disk_cache", "disk-cache"), ("build_event_json_file", "bep.jsonl"),
                        ("execution_log_json_file", "execution.json"), ("profile", "profile.json.gz")):
        exact_option(argv, flag, root / child)
    for flag, value in (("jobs", "4"), ("worker_max_instances", "1"),
                        ("@rules_foreign_cc//foreign_cc/settings:size_enormous_cpu", "1"),
                        ("action_env", "GOMAXPROCS=1"), ("remote_download_outputs", "minimal"),
                        ("lockfile_mode", "off"), ("experimental_convenience_symlinks", "ignore"),
                        ("remote_cache", ""), ("remote_executor", ""), ("bes_backend", ""),
                        ("bes_results_url", ""), ("downloader_config", "")):
        exact_option(argv, flag, value)
    require([arg for arg in argv if arg.startswith("--execution_log_sort")
             or arg.startswith("--noexecution_log_sort")] == ["--noexecution_log_sort"]
            and argv[argv.index("--noexecution_log_sort") + 1] == "--",
            "execution log sorting flag must be the single bare negative flag before targets")
    require(not any(arg.startswith("--noexperimental_skywalker") for arg in argv),
            "negative SkyWalker treatment flags are not registered")
    sort_offset = argv.index("--noexecution_log_sort")
    require(argv[sort_offset - 4:sort_offset] == ['--experimental_skywalker_page_runfiles_values', '--experimental_skywalker_runfiles_profile=wide-census-v1', '--experimental_skywalker_paging_budget_bytes=1073741824', '--experimental_skywalker_configured_target_census'],
            "paging flags must immediately precede the final execution-sort flag")
    exact_option(argv, "host_linkopt", "-lstdc++")
    require([arg for arg in argv if arg.startswith("--local_resources=")] == [
        "--local_resources=cpu=4", "--local_resources=memory=4096"], "scheduler resources differ")
    require(argv.count("--experimental_merged_skyframe_analysis_execution") == 1
            and argv.count("--noenforce_project_configs") == 1, "base behavior flags differ")
    require([arg for arg in argv if arg.startswith("--experimental_skywalker")] == extra_flags(arm),
            "SkyWalker treatment differs")
    require(command["environment"] == {"DD_BAZEL_REMOTE_CACHE": "off", "GOMAXPROCS": "1",
            "TMP": str(root / "tmp"), "TMPDIR": str(root / "tmp")}, "registered environment differs")
    require(manifest["build_timeout_seconds"] == 3600
            and manifest["capability_protocol"]["resource_envelope"]["build_timeout_seconds"] == 3600,
            "timeout differs from protocol")
    return command, root


def verify_bundle(bundle_root, expected_sha):
    require(bundle_root.resolve() == bundle_root, "bundle path must be canonical")
    index = bundle_root / "bundle-sha256.json"
    require(sha(index) == expected_sha, "frozen bundle index changed")
    bundle = json.loads(index.read_text(encoding="utf-8"))
    for name, digest in bundle["files"].items():
        relative = Path(name)
        require(not relative.is_absolute() and ".." not in relative.parts, "unsafe bundle path")
        path = bundle_root / relative
        require(path.resolve().is_relative_to(bundle_root), "bundle member escapes bundle")
        require(sha(path) == digest, "frozen bundle member changed: " + name)
    actual = {path.relative_to(bundle_root).as_posix() for path in bundle_root.rglob("*")
              if path.is_file() and path.name != "bundle-sha256.json"}
    require(actual == set(bundle["files"]), "unregistered bundle files or missing members")
    require(sha(__file__) == bundle["files"]["run_verified_wide_configured_target_census_v1.py"],
            "executing admission runner differs from frozen copy")
    return bundle


def activation_evidence(root, arm):
    text = (root / "console.log").read_text(encoding="utf-8", errors="replace")
    events = []
    for line in text.splitlines():
        if "SKYWALKER {" in line:
            events.append(json.loads(line.split("SKYWALKER ", 1)[1]))
    action_marker = "SkyWalker cumulative async action-payload snapshot (publication may be pending): "
    snapshots = [line for line in text.splitlines() if action_marker in line]
    parsed_snapshot = None
    unsupported = [line for line in text.splitlines()
                   if "SkyWalker cumulative unsupported registration attempts: " in line]
    if arm == "upstream":
        require(not events and not snapshots and not unsupported, "unexpected candidate telemetry in control")
    else:
        starts = [event for event in events if event["event"] == "request_started"]
        ends = [event for event in events if event["event"] == "request_completed"]
        require(len(starts) == len(ends) == 1 and starts[0]["subject"] == "target_window=1"
                and ends[0]["subject"] == "targets=4", "missing complete traced window-one request")
        require(events[0] == starts[0] and events[-1] == ends[0], "request trace endpoints differ")
        require(all(type(event["sequence"]) is int for event in events)
                and [event["sequence"] for event in events] == list(range(1, len(events) + 1)),
                "request trace sequence is incomplete, duplicated, or reordered")
        require(len({event["invocation"] for event in events}) == 1, "multiple traced invocations")
        require(Counter(event["subject"] for event in events if event["event"] == "target_admitted")
                == Counter(TARGETS), "traced target admissions differ")
        require(Counter(event["subject"] for event in events if event["event"] == "target_completed")
                == Counter(TARGETS), "traced target completions differ")
        active = set()
        for event in events:
            if event["event"] == "target_admitted":
                require(not active, "window-one trace admits another target while one is active")
                active.add(event["subject"])
            elif event["event"] == "target_completed":
                require(event["subject"] in active, "target completed without an active admission")
                active.remove(event["subject"])
        require(not active, "request ended with active targets")
        if arm == "candidate_action_paging_zero":
            require(len(snapshots) == 1, "forced paging must emit exactly one runtime snapshot")
            payload = snapshots[0].split(action_marker, 1)[1]
            match = re.fullmatch(r"Snapshot\[(.*)\]", payload)
            require(match is not None, "malformed action-payload snapshot")
            fields = match.group(1).split(", ")
            require(all(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*=[0-9]+", field) for field in fields),
                    "malformed action-payload counter")
            parsed_snapshot = {field.split("=", 1)[0]: int(field.split("=", 1)[1]) for field in fields}
            require(len(parsed_snapshot) == len(fields), "duplicate action-payload counter")
            require(parsed_snapshot.get("deserializations", 0) > 0
                    and parsed_snapshot.get("evictions", 0) > 0,
                    "forced paging lacks positive hydration and eviction evidence")
            require(parsed_snapshot.get("encodedResidentTargetBytes") == 0,
                    "action-payload target was not zero at runtime")
            require(parsed_snapshot.get("failures") == 0 and all(value == 0
                    for key, value in parsed_snapshot.items() if key.lower().endswith("failures")),
                    "action-payload runtime reports failures")
        else:
            require(not snapshots and not unsupported, "ordinary candidate unexpectedly paged actions")
    return {"status": "PASS", "trace_events": events, "action_payload_snapshots": snapshots,
            "parsed_action_payload_snapshot": parsed_snapshot,
            "unsupported_registration_attempts": unsupported,
            "scope": "Activation and request completion only; no semantic coverage or residency guarantee"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("arm", choices=ARMS)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--bundle-sha256", required=True)
    args = parser.parse_args()
    require(sys.platform == "linux", "capability admission requires Linux")
    sys.dont_write_bytecode = True
    frozen = args.bundle.absolute()
    verify_bundle(frozen, args.bundle_sha256)
    manifest_path = frozen / (args.arm + "-prepared.json")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    command, root = validate_manifest(manifest, args.arm)
    require(sha(manifest["binary"]) == manifest["binary_sha256"], "binary bytes changed")
    sys.path.insert(0, str(frozen / "skywalker/scripts/skywalker"))
    import workload_commands
    workload_commands.verify_snapshot({"snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    for name, row in manifest["behavior_source_justification"].items():
        require(sha(Path(command["cwd"]) / name) == row["sha256"], "behavior source changed: " + name)
    ancestor = root.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    disk = shutil.disk_usage(ancestor)
    require(disk.free >= 40 * 1024**3, "less than 40 GiB free on the actual output filesystem")
    memory = dict(line.split(":", 1) for line in Path("/proc/meminfo").read_text().splitlines())
    available = int(memory["MemAvailable"].split()[0]) * 1024
    require(available >= 6 * 1024**3, "less than 6 GiB available memory")
    active = []
    for process in Path("/proc").iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / "cmdline").read_bytes().split(b"\0")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if any(arg in (b"build", b"test") for arg in argv) and any(
                arg.startswith(b"--output_base=") for arg in argv):
            active.append(process.name)
    require(not active, "overlapping native build/test clients: " + str(active))
    canonical_unused_root(root, args.arm)
    admission = {"arm": args.arm, "utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "bundle_sha256": args.bundle_sha256, "manifest_sha256": sha(manifest_path),
        "output_filesystem_observation_path": str(ancestor), "free_disk_bytes": disk.free,
        "filesystem_total_bytes": disk.total, "memory_available_bytes": available,
        "concurrent_native_build_clients_observed": active, "performance_claim": False,
        "qualification": "M3_HOLD", "resource_scope": "Scheduling/JVM flags; no hard cgroup ceilings",
        "cache_state": "fresh isolated repository/application/action namespaces; OS cache uncontrolled"}
    dump(frozen.parent / (args.arm + "-resource-admission.json"), admission)
    print(json.dumps(admission), flush=True)
    result = {"status": "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE", "arm": args.arm,
              "qualification": "M3_HOLD", "performance_claim": False}
    try:
        ran = subprocess.run([sys.executable, "-B", str(frozen / "skywalker/scripts/skywalker/workload_smoke.py"),
                              str(manifest_path), "datadog_wide_three"], check=False)
        result["runner_returncode"] = ran.returncode
        underlying = json.loads((root / "result.json").read_text(encoding="utf-8"))
        result["workload_result_sha256"] = sha(root / "result.json")
        result["workload_status"] = underlying["status"]
        result["activation"] = activation_evidence(root, args.arm)
        verify_bundle(frozen, args.bundle_sha256)
        result["frozen_bundle_unchanged"] = True
        if ran.returncode == 0 and underlying["status"] == "CAPABILITY_PROBE_PASS":
            result["status"] = "REGISTERED_CAPABILITY_PASS"
    except Exception as error:
        result["error"] = type(error).__name__ + ": " + str(error)
    dump(frozen.parent / (args.arm + "-registered-result.json"), result)
    print(json.dumps(result), flush=True)
    return 0 if result["status"] == "REGISTERED_CAPABILITY_PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
