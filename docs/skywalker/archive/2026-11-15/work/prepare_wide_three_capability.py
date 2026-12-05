"""Prepare matched wide-three version capability arms; never execute Bazel or binaries."""
import copy
import hashlib
import json
from pathlib import Path
import re
import shutil
import sys

work = Path(__file__).resolve().parent
sys.path.insert(0, str(work / "skywalker/scripts/skywalker"))
import benchmark
import m3_wide_three as wide
import workload_commands

JUSTIFICATIONS = {
    "cmd/cluster-agent/main.go": "Selects ClusterAgent flavor and executes Cobra command.",
    "cmd/cluster-agent/command/command.go": "Persistent pre-run only handles color; start is separate.",
    "cmd/cluster-agent/subcommands/subcommands.go": "Registers explicit version subcommand.",
    "cmd/cluster-agent/subcommands/version/command.go": "Display name is Cluster Agent.",
    "cmd/process-agent/main.go": "Selects ProcessAgent flavor; routes through Cobra/runcmd.",
    "cmd/process-agent/command/command.go": "Bare root would start agent; explicit version avoids root Run.",
    "cmd/process-agent/subcommands/subcommands.go": "Registers explicit version subcommand.",
    "cmd/process-agent/subcommands/version/version.go": "Display name is Agent.",
    "cmd/trace-agent/main.go": "Selects TraceAgent flavor; routes through Cobra/runcmd.",
    "cmd/trace-agent/command/command.go": "Registers explicit version with display name trace-agent.",
    "cmd/trace-agent/subcommands/run/command.go": "Service/config/network setup is inside run path, not version.",
    "cmd/internal/runcmd/runcmd.go": "Cobra error propagation and process exit status.",
    "pkg/cli/subcommands/version/command.go": "Shared version printer; supplies only params to Fx OneShot.",
    "pkg/util/fxutil/oneshot.go": "Starts params-only Fx app, prints once, then stops it.",
    "pkg/util/fxutil/provide_comp.go": "FxAgentBase supplies adapters and logger, not daemon components.",
    "pkg/util/fxutil/logging/logging.go": "Console FX tracing controlled by TRACE_FX; disabled in probe.",
    "pkg/util/fxutil/logging/tracer.go": "Network FX tracer opt-in DD_FX_TRACING_ENABLED; disabled.",
    "pkg/version/BUILD.bazel": "Default Commit=dev; binary wrapper overrides version/payload.",
    "pkg/version/version.go": "Version parsing and number/pre-release display.",
    "bazel/rules/go/go_binary.bzl": "All three targets inject common version/payload x_defs.",
    "bazel/rules/variables/variables.bzl": "No PACKAGE_VERSION: current_milestone-localbuild; no commit override.",
    "bazel/repo/env_vars.bzl": "Only explicitly listed sanitized build environment variables are imported.",
    "release.json": "Pinned current_milestone=7.86.0.",
    "tasks/agent_payload_version.bzl": "Pinned serialization version v5.0.215.",
    "go.work": "Pinned default Go SDK language/toolchain version 1.26.10.",
    "deps/go.MODULE.bazel": "Default go_work_sdk is obtained from the pinned go.work.",
    "MODULE.bazel": "Includes pinned Go module/toolchain registration.",
    "cmd/cluster-agent/BUILD.bazel": "Requested binary uses common dd_agent_go_binary wrapper.",
    "cmd/process-agent/BUILD.bazel": "Requested binary uses common dd_agent_go_binary wrapper.",
    "cmd/trace-agent/BUILD.bazel": "Requested binary uses common dd_agent_go_binary wrapper.",
}


def main():
    base_path = work / "results/skywalker-go/registrations/replay-upstream_skymeld-v2.json"
    candidate_path = work / "results/skywalker-paging/paging28-binary.json"
    contract_path = work / "skywalker/docs/skywalker/benchmark-contract.json"
    output = work / "results/skywalker-m3-wide-three"
    protocol_path = output / "protocol-registration-v1.json"
    protocol = json.loads(protocol_path.read_text())
    base, candidate = json.loads(base_path.read_text()), json.loads(candidate_path.read_text())
    source_command = next(row for row in base["commands"] if row["name"] == "datadog_wide_three")
    contract = json.loads(contract_path.read_text())
    pin = contract["workloads"]["datadog_wide_three"]
    if (source_command["source_revision"] != pin["revision"]
            or source_command["git_tree"] != pin["git_tree"]
            or protocol["expected_fields"] != wide.EXPECTED):
        raise ValueError("source or version oracle differs from registration")
    source = Path(source_command["cwd"])
    workload_commands.verify_snapshot({"snapshot": str(source), "readonly": True,
        "inventory": source_command["inventory"], "inventory_sha256": source_command["inventory_sha256"]})
    milestone = json.loads((source / "release.json").read_text())["current_milestone"]
    sdk = re.search(r"^go (\S+)$", (source / "go.work").read_text(), re.MULTILINE).group(1)
    payload = re.search(r'AGENT_PAYLOAD_VERSION = "([^"]+)"',
                        (source / "tasks/agent_payload_version.bzl").read_text()).group(1)
    if wide.EXPECTED != {"version": milestone + "-localbuild", "commit": "dev",
                         "serialization": payload, "go": "go" + sdk}:
        raise ValueError("pinned source-derived version fields differ")
    justifications = {}
    for name, reason in JUSTIFICATIONS.items():
        data = (source / name).read_bytes()
        justifications[name] = {"sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data),
                               "git_blob": hashlib.sha1(b"blob " + str(len(data)).encode()
                                                        + b"\0" + data).hexdigest(),
                               "reason": reason}
    paths = []
    for arm, binary, digest, revision, extra in (
        ("upstream", base["binary"], base["binary_sha256"], None, []),
        ("candidate-68209348", candidate["binary"], candidate["binary_sha256"],
         candidate["revision"], ["--experimental_skywalker"])):
        if benchmark.sha(binary) != digest:
            raise ValueError("registered binary bytes changed")
        old_root = str(Path(source_command["create_new_directories"][0]).parent)
        run_root = Path("/mnt/skywalker-20261113/evidence/m3-wide-three-" + arm + "-v1-20261114")
        if run_root.exists():
            raise ValueError("run root must be unused")
        def relocate(value):
            if isinstance(value, str):
                return value.replace(old_root, str(run_root))
            if isinstance(value, list):
                return [relocate(item) for item in value]
            if isinstance(value, dict):
                return {key: relocate(item) for key, item in value.items()}
            return value
        run = relocate(copy.deepcopy(source_command))
        run["argv"][0] = binary
        run["shutdown_argv"][0] = binary
        position = run["argv"].index("--")
        run["argv"][position:position] = extra
        if run["argv"][run["argv"].index("--") + 1:] != list(wide.TARGETS):
            raise ValueError("target selection differs")
        for flag in ("--jobs=1", "--local_resources=cpu=1", "--local_resources=memory=1024",
                     "--host_jvm_args=-Xmx512m", "--worker_max_instances=1", "--ignore_all_rc_files",
                     "--@rules_foreign_cc//foreign_cc/settings:size_enormous_cpu=1",
                     "--experimental_merged_skyframe_analysis_execution"):
            if run["argv"].count(flag) != 1:
                raise ValueError("resource/configuration flag differs: " + flag)
        manifest = {"schema_version": 1, "status": "PREPARED_NOT_EXECUTED", "arm": arm,
                    "binary": binary, "binary_sha256": digest, "candidate_commit": revision,
                    "source_base": base["source_base"], "source_pin": pin, "commands": [run],
                    "run_root": str(run_root), "capability_protocol": protocol,
                    "protocol_sha256": benchmark.sha(protocol_path),
                    "base_registration_sha256": benchmark.sha(base_path),
                    "candidate_provenance_sha256": benchmark.sha(candidate_path) if revision else None,
                    "contract_sha256": benchmark.sha(contract_path),
                    "behavior_source_justification": justifications,
                    "differences_from_upstream_control": extra,
                    "toolchain_scope": "Expected Go runtime pinned before execution; actual SDK/toolchain closure attestation pending",
                    "build_environment_scope": "benchmark SAFE_ENV plus registered TMP/GOMAXPROCS/cache env; PACKAGE_VERSION/CI_COMMIT_SHA not inherited",
                    "behavior_environment_scope": "Fixed minimal env; owned HOME/TMP/CWD file snapshots; no global confinement claim",
                    "required_before_run": ["resource admission", "empty owned roots", "frozen harness hash verification"],
                    "qualification": "M3_HOLD", "performance_claim": False}
        path = output / (arm + "-wide-three-prepared-v1.json")
        benchmark.dump(path, manifest)
        paths.append(path)
    frozen = output / "frozen-harness-68209348-v1"
    frozen.mkdir(exist_ok=False)
    files = ["skywalker/scripts/skywalker/" + name for name in
             ("benchmark.py", "workload_commands.py", "workload_smoke.py", "m3_normalizer.py", "m3_wide_three.py")]
    files += ["skywalker/docs/skywalker/benchmark-contract.json", "prepare_wide_three_capability.py"]
    hashes = {}
    for name in files:
        destination = frozen / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(work / name, destination)
        hashes[name] = benchmark.sha(destination)
    for path in paths + [protocol_path]:
        shutil.copyfile(path, frozen / path.name)
        hashes[path.name] = benchmark.sha(path)
    benchmark.dump(frozen / "bundle-sha256.json", {"files": hashes, "qualification": "M3_HOLD",
                   "scope": "Preparation only; no workload or produced binary executed",
                   "command": "python3 skywalker/scripts/skywalker/workload_smoke.py <manifest> datadog_wide_three"})
    print(json.dumps({"prepared": [str(path) for path in paths], "frozen": str(frozen)}))


if __name__ == "__main__":
    main()
