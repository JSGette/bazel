"""V5 native completion timing and observer overhead registration; never auto-run.

The four-action payload, cgroup ownership and coarse statistics remain the frozen
v4 design. This version independently requires wire format 2 result-accepted and
graph-committed endpoints. No v4 result qualifies v5. Preparation creates only a
new registration; preflight and the fixed 52-run study require explicit commands.
"""

import argparse
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import platform
import shlex
import shutil
import subprocess
import sys
import time
from types import SimpleNamespace

import benchmark
import cgroup_accounting as cg
import qualify_bazel_cgroups as native
import native_timing_v5 as timing
import qualify_native_instrumentation_v5 as protocol
import run_native_instrumentation_v4 as base

# Pure fixture/argv/ownership helpers retain their original implementation. Their
# complete transitive source closure is pinned; no module globals are replaced.
ACTION, CONTROL = base.ACTION, base.CONTROL
OBSERVER_MODES = base.OBSERVER_MODES
InstrumentationCohort = base.InstrumentationCohort
file_pin, seed_manifest = base.file_pin, base.seed_manifest
observed_logs, instrumentation_argv = base.observed_logs, base.instrumentation_argv
verify_outputs, enter = base.verify_outputs, base.enter
finish_accounting, observer = base.finish_accounting, base.observer


def source_pins():
    return {name: file_pin(Path(__file__).with_name(name)) for name in protocol.SOURCE_FILES}


def prepare(args):
    root = Path(args.run_root)
    protocol.require(root.is_absolute() and not root.exists() and root.parent.resolve() == root.parent,
                     "Run root must be new, absolute and have an existing canonical parent")
    protocol.require(str(root).startswith("/home/jgett/skywalker-m0-v5-"),
                     "Use a fresh isolated /home/jgett/skywalker-m0-v5-* namespace")
    protocol.require(len(str(root)) < 256, "Bounded fixture path prevents native command-script fallback")
    protocol.require(0.05 <= args.observer_interval_seconds <= 1.0,
                     "Observer interval must be preregistered between 50 ms and 1 second")
    protocol.require(args.observer_mode in OBSERVER_MODES, "Unknown observer mode")
    pins = {"binary": file_pin(args.binary), "launcher": file_pin(args.launcher),
            "python": file_pin(args.python), "harness": file_pin(__file__),
            "fixture": {"sha256": hashlib.sha256(ACTION.encode()).hexdigest()}}
    config = {
        "pins": pins, "source_pins": source_pins(), "repository_seed": seed_manifest(args.repository_seed),
        "run_root": str(root), "delegated_parent": args.delegated_parent,
        "execution_scope": "local-linux-sandbox", "os_cache": "uncontrolled",
        "resources": {"cpu_quota_us": 200000, "cpu_period_us": 100000,
                      "memory_max_bytes": 2 * 1024**3, "timeout_seconds": 120},
        "jobs": 2, "heap_mb": 512, "local_memory_mb": 1024, "action_memory_mb": 256,
        "actions": 4, "helper_cpu_ns": 100000000,
        "native_timing": protocol.native_contract(),
        "reset_contract": protocol.reset_contract(),
        "observer_interval_seconds": args.observer_interval_seconds,
        "observer_mode": args.observer_mode,
        "observer_stop": "inherited-pipe",
        "observed_logs": observed_logs(args.observer_mode),
        "minimum_available_memory_bytes": 2 * 1024**3, "minimum_free_disk_bytes": 32 * 1024**3,
        "accounting_boundary": "fresh-cgroup-lifetime-and-independent-monotonic-clock",
        "observer_scope": "inside-charged-cohort", "launcher_scope": "inside-charged-cohort",
        "lifecycle_costs": ["capture", "attachment", "validation", "publication", "shutdown"],
        "cache_state_id": "fresh-application-identical-small-repository-seed-v1",
        "common_path_overhead_qualified": False,
        "comparison": "ordinary-cleanup-vs-observed-retention",
        "common_path": ["independent coordinator", "clone3 child placement",
                        "identical action self-report/exclusive producer/short-lived helper oracle"],
        "observed_only": ["empty action-parent keeper", args.observer_mode + " observer",
                          *observed_logs(args.observer_mode), timing.FINAL_NAME,
                          "bounded native recorder and exact offline lifecycle/payload oracle"],
        "scope_limits": ["registered observer/retention/logging overhead only; M0 remains incomplete",
                         "JVM-local demand/cache/dispatch/helper/accepted/committed deltas only; native-to-payload clock alignment unqualified",
                         "no total control-memory claim: kernel first-charge attribution remains unqualified",
                         "measurement provisioning and final report encoding are outside the invocation cut and separately timed"],
    }
    protocol.write_new(args.output, protocol.registration(config, args.confirmation_blocks))


def native_argv(build, root, arm, invocation):
    protocol.require(arm in protocol.ARMS, "Unknown native observer arm")
    forbidden = ("--experimental_skywalker_native_trace=", "--invocation_id=",
                 "--experimental_remote_analysis_cache_mode=")
    protocol.require(not any(arg.startswith(forbidden) for arg in build),
                     "Native observer flags already supplied")
    result = list(build)
    at = result.index("--")
    result[at:at] = ["--invocation_id=" + invocation,
                    "--experimental_remote_analysis_cache_mode=off",
                    "--experimental_skywalker_native_trace=" +
                    (str(root / timing.FINAL_NAME) if arm == "observed" else "")]
    return result


def native_evidence(root, arm, invocation, identities, outputs, control_record):
    builds = [row for row in control_record["commands"] if row["kind"] == "build"]
    protocol.require(len(builds) == 1 and builds[0]["returncode"] == 0,
                     "Native timing build command failed")
    if arm == "boundary_only":
        protocol.require(not (root / timing.FINAL_NAME).exists()
                         and not (root / timing.FINAL_NAME).is_symlink()
                         and not any(root.glob(timing.FINAL_NAME + ".partial.*")),
                         "Control arm unexpectedly produced native timing evidence")
        return {"status": "DISABLED", "final_and_partial_absent": True}
    return protocol.published_evidence(root, invocation, identities, builds[0]["returncode"], outputs)


def arm_run(registered, stage, block, arm, root):
    config = registered["config"]
    observer_mode = config.get("observer_mode", "process-pss")
    original = cg.CGROUP_MOUNT / str(native.cgroup_path(Path("/proc/self/cgroup").read_text())).lstrip("/")
    original_inode = original.stat().st_ino
    provisioning_start = time.process_time_ns()
    cohort = InstrumentationCohort(config["delegated_parent"], config["resources"])
    processes = []
    observer_stop_write = None
    entered = False
    row = {"registration_sha256": protocol.json_digest(registered), "stage": stage, "block": block,
           "arm": arm, "started_unix_ns": time.time_ns(), "returncode": None, "timed_out": False,
           "oracle_errors": [], "excluded_processes": [], "unmeasured_costs": [],
           "cache_state_id": config["cache_state_id"], "observed_runners": ["linux-sandbox"],
           "source_unchanged": False, "pins_unchanged": False, "host_contention": False,
           "effective_resources": deepcopy(config["resources"]),
            "endpoints_monotonic_ns": {}, "observer_mode": observer_mode}
    row["provisioning_cpu_ns"] = time.process_time_ns() - provisioning_start
    try:
        enter(cohort.groups["launcher"][0]); entered = True
        endpoints = row["endpoints_monotonic_ns"]
        endpoints["invocation_start"] = time.monotonic_ns()
        protocol.require(not root.exists() and not root.is_symlink()
                         and root.parent.resolve() == root.parent, "Per-arm root is not fresh/canonical")
        root.mkdir()
        for name in ("home", "tmp", "links", "gates", "repo-contents"):
            (root / name).mkdir()
        shutil.copytree(config["repository_seed"]["path"], root / "repo-cache")
        copied_seed = seed_manifest(root / "repo-cache")
        protocol.require(copied_seed["files"] == config["repository_seed"]["files"]
                         and copied_seed["bytes"] == config["repository_seed"]["bytes"],
                         "Copied repository population differs from the frozen starting state")
        row["reset_evidence"] = protocol.reset_evidence(registered, root)
        args = SimpleNamespace(binary=Path(config["pins"]["binary"]["path"]), jobs=config["jobs"],
                               heap_mb=config["heap_mb"], local_memory_mb=config["local_memory_mb"],
                               action_memory_mb=config["action_memory_mb"], skywalker=False)
        identities = ["%03d" % index for index in range(config["actions"])]
        python = config["pins"]["python"]["path"]
        native.generate_fixture(root, identities, Path(python), config["resources"]["timeout_seconds"])
        (root / "workspace/action.py").write_text(ACTION)
        build_file = root / "workspace/BUILD.bazel"
        build_file.write_text("\n".join(
            'genrule(name="action_%s", srcs=["action.py"], outs=["record_%s.json"], cmd=%s)' %
            (identity, identity, json.dumps(shlex.quote(python) + ' -I -S $(location action.py) ' +
                                          identity + ' "$@" ' + shlex.quote(str(root / "gates"))))
            for identity in identities))
        protocol.require(len(build_file.read_bytes()) < 4 * 1024,
                         "Fixture command bound exceeded; generated-script actions are unregistered")
        source_hashes = {p.name: native.digest(p) for p in (root / "workspace").iterdir()}
        endpoints["source_ready"] = time.monotonic_ns()
        build, shutdown = native.argv_for(root, args, identities)
        build = instrumentation_argv(build, arm, observer_mode)
        invocation = protocol.invocation_id(registered, stage, block, arm)
        row["native_invocation_id"] = invocation
        build = native_argv(build, root, arm, invocation)
        build.insert(build.index("--"), "--repository_disable_download")
        protocol.require((build, shutdown) == protocol.expected_commands(config, root, arm, invocation),
                         "Generated commands differ from registered per-arm contract")
        env = protocol.controlled_environment(root)
        protocol.write_new(root / "run.json", {"build": build, "shutdown": shutdown,
            "timeout_seconds": config["resources"]["timeout_seconds"],
            "environment": env, "registration_sha256": protocol.json_digest(registered),
            "reset_evidence": row["reset_evidence"],
            "native_invocation_id": invocation, "native_trace_enabled": arm == "observed",
            "control_placement": "0::" + native.relative_cgroup(cohort.groups["control"][0])})
        (root / "control.py").write_text(CONTROL)
        launcher = config["pins"]["launcher"]["path"]
        def launch(role, command, inherited_fds=()):
            fd = cohort.directory_fd(role)
            try:
                out = (root / (role + ".stdout")).open("wb")
                err = (root / (role + ".stderr")).open("wb")
                try:
                    process = subprocess.Popen([launcher, str(fd), "--", *command],
                                               pass_fds=(fd, *inherited_fds),
                                               env=env, cwd=root, stdout=out, stderr=err)
                finally:
                    out.close(); err.close()
                processes.append(process)
                return process
            finally:
                os.close(fd)
        monitor = None
        if arm == "observed":
            observer_stop_read, observer_stop_write = os.pipe()
            try:
                monitor = launch("observer", [python, "-B", __file__, "_observe", str(root),
                    str(cohort.path), str(config["observer_interval_seconds"]), observer_mode,
                    str(observer_stop_read)], inherited_fds=(observer_stop_read,))
            finally:
                os.close(observer_stop_read)
        endpoints["demand_established"] = time.monotonic_ns()
        row["demand_endpoint_scope"] = "Declared fixture roots at invocation; not native action-demand latency"
        control = launch("control", [python, "-I", "-S", str(root / "control.py"), str(root)])
        deadline = time.monotonic() + config["resources"]["timeout_seconds"] + 40
        while control.poll() is None:
            if arm == "observed":
                cohort.discover_actions(root)
            if time.monotonic() >= deadline:
                row["timed_out"] = True
                raise TimeoutError("Registered build/shutdown deadline")
            time.sleep(0.005)
        protocol.require(control.returncode == 0, "Control lifecycle failed")
        if arm == "observed":
            cohort.discover_actions(root)
        if monitor is not None:
            try:
                os.write(observer_stop_write, b"1")
            finally:
                os.close(observer_stop_write)
                observer_stop_write = None
            protocol.require(monitor.wait(timeout=10) == 0, "Observer failed")
        outputs, control_record = verify_outputs(root, cohort, identities, arm == "observed")
        row["native_timing"] = native_evidence(root, arm, invocation, identities, outputs, control_record)
        protocol.write_new(root / "native-timing-oracle.json", row["native_timing"])
        row["short_lived_helper_cpu_usec"] = sum(
            child["cpu_ns"] for output in outputs for child in output["children"]) // 1000
        endpoints["first_action_start"] = min(r["started_monotonic_ns"] for r in outputs)
        endpoints["last_action_finish"] = max(r["finished_monotonic_ns"] for r in outputs)
        endpoints["client_return"] = control_record["client_return_monotonic_ns"]
        row["source_unchanged"] = source_hashes == {p.name: native.digest(p) for p in (root / "workspace").iterdir()}
        row["pins_unchanged"] = all(native.digest(pin["path"]) == pin["sha256"] for pin in
                                    list(config["pins"].values()) + list(config["source_pins"].values())
                                    if "path" in pin)
        reports = [root / "control-result.json", root / "native-timing-oracle.json"]
        if arm == "observed":
            reports += [root / name for name in observed_logs(observer_mode)]
            reports.append(root / timing.FINAL_NAME)
        for item in reports:
            with item.open("rb") as stream:
                os.fsync(stream.fileno())
        for identity in identities:
            with (root / "links/bazel-bin" / ("record_" + identity + ".json")).open("rb") as stream:
                os.fsync(stream.fileno())
        endpoints["durable_completion"] = time.monotonic_ns()
        endpoints["maintenance_quiescence"] = time.monotonic_ns()
        row["returncode"] = 0
    except BaseException as error:
        row["oracle_errors"].append(type(error).__name__ + ": " + str(error))
    finally:
        if observer_stop_write is not None:
            os.close(observer_stop_write)
        if entered:
            native.verified_directory(original, original_inode)
            enter(original)
        if any(p.poll() is None for p in processes) or cohort.populated():
            cohort.terminate_owned()
            for process in processes:
                process.wait(timeout=10)
        row["server_startup_observation_count"] = cohort.startup_observation_count
        row["server_startup_observations"] = cohort.startup_observations
        finish_accounting(cohort, root, arm, config, row)
    row["comparison_scope"] = "ordinary-cleanup-vs-observed-retention"
    row["cut_scope"] = "Source/repository capture through workload validation, fsync and owned child shutdown; cgroup provisioning and final report encoding measured separately, not a full M0 lifecycle-cost claim"
    return row


def run(args):
    protocol.require(platform.system() == "Linux", "Linux cgroup v2 is required")
    registered = json.loads(Path(args.registration).read_text())
    protocol.validate_registration(registered)
    protocol.verify_source_pins(registered)
    config = registered["config"]
    protocol.require(native.digest(sys.executable) == config["pins"]["python"]["sha256"],
                     "Coordinator interpreter differs from registered Python")
    for pin in list(config["pins"].values()) + list(config["source_pins"].values()):
        if "path" in pin:
            protocol.require(native.digest(pin["path"]) == pin["sha256"], "Pinned input changed")
    protocol.require(seed_manifest(config["repository_seed"]["path"]) == config["repository_seed"],
                     "Frozen small repository seed changed")
    root = Path(config["run_root"])
    protocol.require(not root.exists() and not root.is_symlink()
                     and root.parent.resolve() == root.parent,
                     "Never resume, overwrite or redirect a measurement root")
    state = benchmark.host_state(root.parent)
    protocol.require(state["foreign_builds"] == [], "Wait for a quiet native-build window")
    protocol.require(state["memory_bytes"].get("MemAvailable", 0) >= config["minimum_available_memory_bytes"],
                     "Available memory below admission")
    protocol.require(state["disk_free_bytes"] >= config["minimum_free_disk_bytes"], "Disk below admission")
    root.mkdir()
    protocol.write_new(root / "registration.json", registered)
    protocol.write_new(root / "host-before.json", state)
    preflight = getattr(args, "preflight", False)
    protocol.write_new(root / "execution-mode.json", {
        "mode": "PREFLIGHT_ONLY" if preflight else "FIXED_REGISTERED_STUDY",
        "performance_data_pooling_allowed": not preflight})
    rows = []
    for stage in (("pilot",) if preflight else ("pilot", "confirmation")):
        schedule = [["observed"]] if preflight else registered["schedule"][stage]
        for block, arms in enumerate(schedule):
            for arm in arms:
                current_host = benchmark.host_state(root)
                protocol.require(current_host["foreign_builds"] == [], "New foreign build prevents next arm")
                protocol.require(current_host["memory_bytes"].get("MemAvailable", 0) >=
                                 config["minimum_available_memory_bytes"], "Memory admission changed")
                protocol.require(current_host["disk_free_bytes"] >= 2 * 1024**3, "Disk admission exhausted")
                directory = root / ("%s-%03d-%s" % (stage, block, arm))
                try:
                    row = arm_run(registered, stage, block, arm, directory)
                except BaseException as error:
                    row = {"stage": stage, "block": block, "arm": arm,
                           "registration_sha256": protocol.json_digest(registered),
                           "returncode": None, "oracle_errors": [
                               "Arm setup/cleanup failed: " + type(error).__name__ + ": " + str(error)]}
                after_host = benchmark.host_state(root)
                row["host_before"] = current_host
                row["host_after"] = after_host
                row["host_contention"] = after_host["foreign_builds"] != []
                row["host_inventory_scope"] = "Pre/post foreign Bazel process census plus preregistered resource window; not proof of absent unrelated host activity"
                row["preflight_only"] = preflight
                rows.append(row)
                protocol.write_new(root / (directory.name + "-result.json"), row)
                if row["oracle_errors"] or row["returncode"] != 0:
                    protocol.write_new(root / "runs.json", rows)
                    protocol.write_new(root / "assessment.json", protocol.assess(registered, rows))
                    raise RuntimeError("Failed invocation preserved; registration cannot be resumed")
    protocol.write_new(root / "runs.json", rows)
    protocol.write_new(root / "assessment.json", protocol.assess(registered, rows))


def main():
    if len(sys.argv) > 1 and sys.argv[1] == "_observe":
        observer(Path(sys.argv[2]), Path(sys.argv[3]), float(sys.argv[4]), sys.argv[5], int(sys.argv[6]))
        return
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    freeze = commands.add_parser("prepare")
    for name in ("binary", "launcher", "python", "repository-seed", "delegated-parent", "run-root", "output"):
        freeze.add_argument("--" + name, required=True)
    freeze.add_argument("--confirmation-blocks", type=int, choices=(20,), default=20)
    freeze.add_argument("--observer-interval-seconds", type=float, choices=(0.25,), default=0.25)
    freeze.add_argument("--observer-mode", choices=("cgroup-placement",), default="cgroup-placement")
    execute = commands.add_parser("run")
    execute.add_argument("--registration", required=True)
    execute.set_defaults(preflight=False)
    preflight = commands.add_parser("preflight")
    preflight.add_argument("--registration", required=True)
    preflight.set_defaults(preflight=True)
    args = parser.parse_args()
    prepare(args) if args.command == "prepare" else run(args)


if __name__ == "__main__":
    main()
