"""Prepare exact M3 build argv against read-only pinned snapshots; executes no builds."""
import argparse
import json
from pathlib import Path
import benchmark

GO_FLAGS = ["--incompatible_strict_action_env", "--cxxopt=-std=c++17",
            "--host_cxxopt=-std=c++17", "--incompatible_enable_proto_toolchain_resolution",
            "--@com_google_protobuf//bazel/toolchains:prefer_prebuilt_protoc=true"]
SPECS = {
    "rules_go_pure": ("rules-go-0.65.0", "rules_go", ["//tests/core/go_binary:hello"], GO_FLAGS),
    "rules_go_cgo": ("rules-go-0.65.0", "rules_go", ["//tests/core/cgo:opts_test"], GO_FLAGS),
    "datadog_normalizer": ("datadog-normalizer", "datadog_normalizer",
        ["//pkg/networkdevice/profile/profiledefinition/normalize_cmd:normalize_cmd"],
        ["--incompatible_autoload_externally=", "--@rules_go//go/config:pure=true"]),
    "datadog_wide_three": ("datadog-wide-three", "datadog_wide_three",
        ["//cmd/cluster-agent:cluster-agent", "//cmd/process-agent:process-agent",
         "//cmd/trace-agent:trace-agent"],
        ["--@rules_foreign_cc//foreign_cc/settings:size_enormous_cpu=1"]),
}


def verify_snapshot(recorded):
    """Compare full content/membership with the archived read-only capture."""
    workspace = Path(recorded["snapshot"])
    if not workspace.is_dir() or not recorded.get("readonly"):
        raise ValueError("read-only snapshot unavailable")
    if workspace.stat().st_mode & 0o222:
        raise ValueError("snapshot root has writable mode")
    if benchmark.sha(recorded["inventory"]) != recorded["inventory_sha256"]:
        raise ValueError("source inventory digest changed")
    inventory = json.loads(Path(recorded["inventory"]).read_text(encoding="utf-8"))
    expected = {}
    for name, row in inventory.items():
        value = {"kind": row["kind"], "mode": row["mode_before_readonly"]}
        if row["kind"] == "symlink":
            value["target"] = row["target"]
        else:
            value["mode"] &= ~0o222
            if row["kind"] == "file":
                value.update(size=row["bytes"], sha256=row["sha256"])
        expected[name] = value
    if benchmark.snapshot(workspace) != expected:
        raise ValueError("snapshot contents, modes or membership differ from capture")


def prepare(binary, arm, workloads_root, run_root, skywalker=False, jobs=2, heap_mb=512,
            build_flags=()):
    binary = Path(binary).resolve()
    if not binary.is_file():
        raise ValueError("binary must exist; cannot prepare assumed candidate provenance")
    if not arm.replace("_", "").replace("-", "").isalnum():
        raise ValueError("unsafe arm name")
    if jobs < 1 or heap_mb < 128:
        raise ValueError("invalid resource envelope")
    workloads_root, run_root = Path(workloads_root).resolve(), Path(run_root).absolute()
    if run_root.exists():
        raise ValueError("run root must be unused; this generator does not overwrite experiments")
    contract = json.loads((Path(__file__).resolve().parents[2] /
                           "docs/skywalker/benchmark-contract.json").read_text(encoding="utf-8"))
    capture = json.loads((workloads_root / "manifest.json").read_text(encoding="utf-8"))
    captures = {row["name"]: row for row in capture["workloads"]}
    commands = []
    verified = set()
    for name, (snapshot_name, pin_name, targets, extra) in SPECS.items():
        pin, recorded = contract["workloads"][pin_name], captures[snapshot_name]
        if recorded["revision"] != pin["revision"] or recorded["git_tree"] != pin["git_tree"]:
            raise ValueError("workload capture revision differs from frozen contract")
        workspace = Path(recorded["snapshot"])
        if snapshot_name not in verified:
            verify_snapshot(recorded)
            verified.add(snapshot_name)
        root = run_root / name
        startup = [str(binary), "--ignore_all_rc_files",
                   "--output_user_root=" + str(root / "user"),
                   "--output_base=" + str(root / "base"),
                   "--host_jvm_args=-Xmx%dm" % heap_mb,
                   "--host_jvm_args=-XX:ActiveProcessorCount=%d" % jobs,
                   "--host_jvm_args=-Djava.io.tmpdir=" + str(root / "tmp")]
        options = ["--jobs=%d" % jobs, "--local_resources=cpu=%d" % jobs,
                   "--local_resources=memory=1024", "--worker_max_instances=1",
                   "--repository_cache=" + str(root / "repo-cache"),
                   "--repo_contents_cache=" + str(root / "repo-contents"),
                   "--disk_cache=" + str(root / "disk-cache"),
                   "--remote_cache=", "--remote_executor=", "--bes_backend=",
                   "--bes_results_url=", "--downloader_config=",
                   "--lockfile_mode=off", "--remote_download_outputs=minimal",
                   "--experimental_convenience_symlinks=ignore",
                   "--noenforce_project_configs",
                   "--build_event_json_file=" + str(root / "bep.jsonl"),
                   "--execution_log_json_file=" + str(root / "execution.json"),
                   "--profile=" + str(root / "profile.json.gz"),
                   *extra, *build_flags]
        if skywalker:
            options += ["--experimental_skywalker", "--experimental_skywalker_target_window=8",
                        "--experimental_skywalker_trace"]
        commands.append({
            "name": name, "cwd": str(workspace), "source_revision": pin["revision"],
            "git_tree": pin["git_tree"], "archive_sha256": recorded["archive_sha256"],
            "inventory": recorded["inventory"], "inventory_sha256": recorded["inventory_sha256"],
            "argv": startup + ["build", *options, "--", *targets],
            "shutdown_argv": startup + ["shutdown"],
            "create_new_directories": [str(root / child) for child in
                ("tmp", "repo-cache", "repo-contents", "disk-cache")],
            "environment": {"TMPDIR": str(root / "tmp"), "TMP": str(root / "tmp"),
                            "GOMAXPROCS": str(jobs), "DD_BAZEL_REMOTE_CACHE": "off"},
            "workspace_rc": "all rc disabled; required flags explicitly registered in argv",
            "configuration_scope": "explicit minimal configuration; historical wide-workload rc is not reproduced",
            "executed": False,
            "semantic_gap": ("Builds test executable only. Actual bazel test execution/semantics are"
                             " not supported by the current experimental entry point."
                             if name == "rules_go_cgo" else None),
        })
    return {"schema_version": 1, "arm": arm, "binary": str(binary),
            "binary_sha256": benchmark.sha(binary), "experimental_skywalker": skywalker,
            "source_base": benchmark.BASE_COMMIT, "run_root": str(run_root), "commands": commands,
            "status": "PREPARED_NOT_EXECUTED",
            "required_before_run": ["resource admission", "empty owned output/cache roots",
                "record effective inherited environment", "verify source inventories",
                "build output/behavior oracle", "candidate binary provenance if applicable"],
            "performance_claim": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", required=True, type=Path)
    parser.add_argument("--arm", required=True)
    parser.add_argument("--workloads-root", required=True, type=Path)
    parser.add_argument("--run-root", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--skywalker", action="store_true")
    parser.add_argument("--jobs", type=int, default=2)
    parser.add_argument("--heap-mb", type=int, default=512)
    parser.add_argument("--build-flag", action="append", default=[],
                        help="additional explicit common build flag; use --build-flag=--flag")
    args = parser.parse_args()
    result = prepare(args.binary, args.arm, args.workloads_root, args.run_root,
                     args.skywalker, args.jobs, args.heap_mb, args.build_flag)
    benchmark.dump(args.output, result)
    print(json.dumps({"status": result["status"], "commands": len(result["commands"]),
                      "output": str(args.output)}))


if __name__ == "__main__":
    main()
