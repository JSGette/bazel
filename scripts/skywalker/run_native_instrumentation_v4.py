"""V4 native lifecycle + ungated local-sandbox M0 observer runner; no automatic benchmark execution.

Prepare pins/schedules (read-only inputs; creates only a new registration):
  python3 -B run_native_instrumentation_v4.py prepare --binary BAZEL --launcher CGROUP_LAUNCH \
    --python /usr/bin/python3.12 --repository-seed SMALL_FROZEN_REPO_CACHE \
    --delegated-parent /sys/fs/cgroup/skywalker-m0 --run-root /home/jgett/skywalker-m0-v4 \
    --output m0-v4-registration.json
Run only in a quiet, root-approved window with cpu/memory delegation:
  sudo python3 -B run_native_instrumentation_v4.py run --registration m0-v4-registration.json

Before the study, use a SEPARATE registration/run root for one diagnostic observed invocation:
  sudo python3 -B run_native_instrumentation_v4.py preflight --registration m0-v4-preflight.json
Its row is marked preflight_only and can never enter the pilot/confirmation comparison.

The coordinator places only itself into its fresh launcher cgroup during each
registered interval. Child placement uses the existing clone3 launcher. There is
no per-action gate. The observed arm retains Bazel's action-parent counters with
an empty keeper; the baseline uses ordinary cleanup. Whole ancestor counters
survive both paths. Baseline action CPU is explicitly not independently available.
The comparison includes the registered native recorder/oracle, observer, keeper and logging costs. It does not
qualify every M0 lifecycle endpoint, shared-page attribution or M3 performance.
"""

import argparse
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import platform
import re
import select
import shlex
import shutil
import subprocess
import sys
import time
from types import SimpleNamespace

import benchmark
import cgroup_accounting as cg
import qualify_bazel_cgroups as native
import qualify_native_instrumentation_v4 as protocol
import native_timing_v4 as timing


OBSERVER_MODES = ("cgroup-placement", "process-pss")


ACTION = r'''import json, os, sys, time
from pathlib import Path
identity, output, attempts = sys.argv[1:]
record = {'identity': identity, 'placement': Path('/proc/self/cgroup').read_text(),
          'started_monotonic_ns': time.monotonic_ns(), 'children': []}
with (Path(attempts) / (identity + '.attempt')).open('x') as stream:
    stream.write(identity)
for index in range(3):
    read_fd, write_fd = os.pipe()
    pid = os.fork()
    if pid == 0:
        os.close(read_fd)
        start = time.process_time_ns()
        allocation = bytearray(256 * 1024)
        while time.process_time_ns() - start < 100_000_000:
            allocation[0] = (allocation[0] + 1) % 256
        child = {'placement': Path('/proc/self/cgroup').read_text(),
                 'cpu_ns': time.process_time_ns() - start}
        os.write(write_fd, json.dumps(child).encode())
        os.close(write_fd)
        os._exit(0)
    os.close(write_fd)
    with os.fdopen(read_fd) as stream:
        record['children'].append(json.load(stream))
    if os.waitpid(pid, 0)[1] != 0:
        raise RuntimeError('short-lived helper failed')
record['final_placement'] = Path('/proc/self/cgroup').read_text()
record['finished_monotonic_ns'] = time.monotonic_ns()
Path(output).write_text(json.dumps(record, sort_keys=True) + '\n')
'''


CONTROL = r'''import json, subprocess, sys, time
from pathlib import Path
root = Path(sys.argv[1]); manifest = json.loads((root / 'run.json').read_text())
record = {'placement': Path('/proc/self/cgroup').read_text(), 'commands': []}
if record['placement'].strip() != manifest['control_placement']:
    raise RuntimeError('control was not placed before exec')
try:
    with (root / 'build.stdout').open('wb') as out, (root / 'build.stderr').open('wb') as err:
        result = subprocess.run(manifest['build'], cwd=root / 'workspace', stdout=out, stderr=err,
                                timeout=manifest['timeout_seconds'], check=False)
    record['client_return_monotonic_ns'] = time.monotonic_ns()
    record['server_pid'] = int((root / 'base/server/server.pid.txt').read_text())
    record['commands'].append({'kind': 'build', 'returncode': result.returncode})
finally:
    with (root / 'shutdown.stdout').open('wb') as out, (root / 'shutdown.stderr').open('wb') as err:
        result = subprocess.run(manifest['shutdown'], cwd=root / 'workspace', stdout=out, stderr=err,
                                timeout=30, check=False)
    record['commands'].append({'kind': 'shutdown', 'returncode': result.returncode})
    (root / 'control-result.json').write_text(json.dumps(record))
sys.exit(0 if len(record['commands']) == 2 and all(c['returncode'] == 0 for c in record['commands']) else 1)
'''


def file_pin(path):
    path = Path(path).resolve(strict=True)
    protocol.require(path.is_file(), "Pin is not a regular file")
    return {"path": str(path), "sha256": native.digest(path)}


def source_pins():
    return {name: file_pin(Path(__file__).with_name(name)) for name in
            ("run_native_instrumentation_v4.py", "qualify_native_instrumentation_v4.py",
             "native_timing_v4.py", "qualify_instrumentation.py", "benchmark.py",
             "cgroup_accounting.py", "qualify_bazel_cgroups.py")}


def seed_manifest(path):
    """Only the explicitly selected small fixture seed, never a broad shared cache."""
    root = Path(path).resolve(strict=True)
    files = {}
    total = 0
    for item in sorted(root.rglob("*")):
        protocol.require(not item.is_symlink(), "Repository seed cannot contain symlinks")
        if item.is_file():
            total += item.stat().st_size
            protocol.require(total <= 100 * 1024**2, "Use a fixture-only repository seed <=100 MiB")
            files[item.relative_to(root).as_posix()] = native.digest(item)
    protocol.require(bool(files), "Repository seed is empty")
    return {"path": str(root), "files": files, "bytes": total, "sha256": protocol.json_digest(files)}


def prepare(args):
    root = Path(args.run_root)
    protocol.require(root.is_absolute() and not root.exists() and root.parent.resolve() == root.parent,
                     "Run root must be new, absolute and have an existing canonical parent")
    protocol.require(str(root).startswith("/home/jgett/skywalker-m0-"),
                     "Use isolated Linux-root storage /home/jgett/skywalker-m0-*; not the compact image")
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
                         "JVM-local demand/cache/dispatch/helper deltas only; native-to-payload clock alignment unqualified",
                         "no total control-memory claim: kernel first-charge attribution remains unqualified",
                         "measurement provisioning and final report encoding are outside the invocation cut and separately timed"],
    }
    protocol.write_new(args.output, protocol.registration(config, args.confirmation_blocks))


class InstrumentationCohort(cg.OwnedCohort):
    def __init__(self, parent, resources):
        super().__init__(parent)
        self.keeper = None
        self.keeper_inode = None
        self.startup_identity = None
        self.validated_server = None
        self.startup_observations = []
        self.startup_observation_count = 0
        try:
            self.groups["actions"][0].rmdir()
            del self.groups["actions"]
            for role in ("observer", "launcher"):
                path = self.path / role
                path.mkdir()
                self.groups[role] = (path, path.stat().st_ino)
            (self.path / "cpu.max").write_text("%d %d" % (resources["cpu_quota_us"], resources["cpu_period_us"]))
            (self.path / "memory.max").write_text(str(resources["memory_max_bytes"]))
            (self.path / "memory.swap.max").write_text("0")
        except BaseException as error:
            try:
                self.close()
            except (OSError, RuntimeError, ValueError) as cleanup:
                error.add_note("Conservative cgroup constructor cleanup: " + str(cleanup))
            raise

    def startup_observation(self, reason, server=None):
        self.startup_observation_count += 1
        record = {"reason": reason, "monotonic_ns": time.monotonic_ns()}
        if server is not None:
            argv = server.get("argv", [])
            record.update(pid=server.get("pid"), start_ticks=server.get("start_ticks"),
                          placement=server.get("placement", "")[:2048], argv_length=len(argv),
                          argv_prefix=[arg[:512] for arg in argv[:8]],
                          output_base_arguments=[arg[:2048] for arg in argv
                                                 if arg.startswith("--output_base")][:8])
        # Keep the first eight and latest eight observations, never a startup-sized log.
        if len(self.startup_observations) == 16:
            del self.startup_observations[8]
        self.startup_observations.append(record)

    def discover_actions(self, root):
        if "actions" in self.groups:
            return
        pid_file = root / "base/server/server.pid.txt"
        if not pid_file.exists():
            return
        try:
            pid = int(pid_file.read_text().strip())
            server = native.process_record(pid, "control_server")
        except (FileNotFoundError, ProcessLookupError, ValueError) as error:
            self.startup_observation("PID file/process not ready: " + type(error).__name__)
            return
        owned = "0::" + native.relative_cgroup(self.groups["control"][0])
        if server["placement"].strip() != owned:
            self.startup_observation("server outside owned control cgroup", server)
            raise ValueError("Server escaped control")
        identity = (pid, server["start_ticks"])
        if self.startup_identity is None:
            self.startup_identity = identity
        elif self.startup_identity != identity:
            self.startup_observation("server PID/start-time identity changed", server)
            raise ValueError("Owned startup server identity changed")
        if "--output_base=" + str(root / "base") not in server["argv"]:
            # daemonize creates the PID file before execing the JVM. Ownership alone does not
            # authorize adoption: wait within the outer invocation deadline for final argv.
            self.startup_observation("owned startup argv not ready", server)
            return
        self.validated_server = server
        parent = self.path / ("blaze_%d_spawns.slice" % pid)
        if not parent.exists():
            return
        self._verify()
        protocol.require(not parent.is_symlink(), "Action-parent symlink")
        self.groups["actions"] = (parent, parent.stat().st_ino)
        self.keeper = parent / "skywalker_m0_counter_retention"
        self.keeper.mkdir()
        self.keeper_inode = self.keeper.stat().st_ino

    def final(self, require_actions):
        self._verify()
        expected_roles = set(protocol.ROLES) if require_actions else set(protocol.ROLES) - {"actions"}
        protocol.require(set(self.groups) == expected_roles, "Independent role counters unavailable")
        protocol.require(not self.populated(), "Final counters precede quiescence")
        expected = {path.name for path, _ in self.groups.values()}
        protocol.require({p.name for p in self.path.iterdir() if p.is_dir()} == expected,
                         "Unclassified cgroup descendant")
        raw = {"whole": cg.snapshot(self.path),
               **{role: cg.snapshot(path) for role, (path, _) in self.groups.items()}}
        result = {}
        for role, record in raw.items():
            files = record["files"]
            result[role] = {
                "fresh": True, "quiescent": files["cgroup.events"]["populated"] == 0,
                "inode": Path(record["path"]).stat().st_ino,
                "cpu_usage_usec": files["cpu.stat"]["usage_usec"],
                "memory_peak_bytes": files["memory.peak"],
                "oom": files["memory.events"]["oom"], "oom_kill": files["memory.events"]["oom_kill"],
            }
        return raw, result

    def close(self):
        self._verify()
        protocol.require(not self.populated(), "Cannot clean populated cohort")
        if self.keeper is not None:
            native.verified_directory(self.keeper, self.keeper_inode)
            self.keeper.rmdir()
        for path, _ in reversed(list(self.groups.values())):
            protocol.require(not any(p.is_dir() for p in path.iterdir()), "Unexpected remaining cgroup child")
            path.rmdir()
        self.path.rmdir()


def observed_logs(mode):
    protocol.require(mode in OBSERVER_MODES, "Unknown observer mode")
    return ["execution.json"] + (["bep.jsonl"] if mode == "process-pss" else [])


def instrumentation_argv(build, arm, mode):
    """Keep native execution evidence; BEP is only part of the diagnostic path."""
    excluded = (("--execution_log_json_file=", "--build_event_json_file=")
                if arm == "boundary_only" else
                (("--build_event_json_file=",) if mode == "cgroup-placement" else ()))
    return [argument for argument in build if not argument.startswith(excluded)]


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
    return timing.attach_payloads(timing.validate_published(
        root, invocation, identities, builds[0]["returncode"]), outputs)


def scope_role(parts):
    if not parts:
        return "whole"
    if len(parts) == 1 and parts[0] in ("control", "observer", "launcher"):
        return parts[0]
    if re.fullmatch(r"blaze_[0-9]+_spawns\.slice", parts[0]):
        if len(parts) == 1 or (len(parts) == 2 and
                              (parts[1] == "skywalker_m0_counter_retention"
                               or native.ACTION_SCOPE.fullmatch(parts[1]))):
            return "actions"
    raise ValueError("Unexpected cgroup in measurement cohort: " + "/".join(parts))


def placement_record(pid, proc_root=Path("/proc")):
    """Read only a listed process identity/placement, never global /proc or PSS."""
    process = proc_root / str(pid)
    before = (process / "stat").read_text()
    fields = before[before.rfind(")") + 2:].split()
    placement = (process / "cgroup").read_text()
    after = (process / "stat").read_text()
    protocol.require(after[after.rfind(")") + 2:].split()[19] == fields[19],
                     "PID identity changed while sampling placement")
    return {"pid": pid, "parent_pid": int(fields[1]), "start_ticks": int(fields[19]),
            "placement": placement}


def cgroup_sample(cohort, inode):
    """Placement diagnostics only; final lifetime counters remain the CPU authority.

    Every extant process listed in the owned subtree is checked. A process may exit
    between listing and reading; short-lived fixture helpers independently report
    membership and CPU. No sampled PID sum is used as complete CPU accounting.
    """
    native.verified_directory(cohort, inode)
    root_placement = PurePosixPath(native.relative_cgroup(cohort))
    sample = {"at_monotonic_ns": time.monotonic_ns(), "cgroups": [], "processes": [],
              "exited_before_read": 0, "pss_collected": False}
    pending = [cohort]
    while pending:
        path = pending.pop()
        protocol.require(not path.is_symlink(), "Measurement cgroup became a symlink")
        role = scope_role(path.relative_to(cohort).parts)
        try:
            counters = {"path": str(path), "role": role,
                        "cpu": cg.flat_counters((path / "cpu.stat").read_text()),
                        "memory_current_bytes": int((path / "memory.current").read_text()),
                        "memory_peak_bytes": int((path / "memory.peak").read_text()),
                        "events": cg.flat_counters((path / "cgroup.events").read_text())}
            pids = (path / "cgroup.procs").read_text().split()
            children = [child for child in path.iterdir() if child.is_dir() or child.is_symlink()]
        except FileNotFoundError:
            if path == cohort:
                raise
            continue  # A native sandbox scope can disappear after its task exits.
        sample["cgroups"].append(counters)
        pending.extend(children)
        for pid in pids:
            try:
                record = placement_record(int(pid))
            except (FileNotFoundError, ProcessLookupError):
                sample["exited_before_read"] += 1
                continue
            placements = [line.removeprefix("0::") for line in record["placement"].splitlines()
                          if line.startswith("0::")]
            protocol.require(len(placements) == 1, "Ambiguous sampled process placement")
            actual = PurePosixPath(placements[0])
            protocol.require(actual.is_relative_to(root_placement), "Sampled process escaped cohort")
            record["role"] = scope_role(actual.relative_to(root_placement).parts)
            protocol.require(record["role"] != "whole", "Process in undelegated cohort root")
            record["listed_cgroup"] = str(path)
            record["straddled_placement_change"] = actual != root_placement.joinpath(
                *path.relative_to(cohort).parts)
            sample["processes"].append(record)
    sample["finished_monotonic_ns"] = time.monotonic_ns()
    return sample


def wait_for_observer_stop(stop_fd, interval):
    """Wake immediately on coordinator completion; do not add a sampling-period tail."""
    ready, _, _ = select.select([stop_fd], [], [], interval)
    if ready:
        os.read(stop_fd, 1)  # Data or EOF both terminate this invocation's observer.
        return True
    return False


def observer(root, cohort, interval, mode, stop_fd):
    """The selected observer runs entirely inside its separately charged cgroup."""
    protocol.require(mode in OBSERVER_MODES, "Unknown observer mode")
    inode = cohort.stat().st_ino
    with (root / "observer-samples.jsonl").open("x") as output:
        while True:
            sample = cgroup_sample(cohort, inode)
            if mode == "process-pss":
                sample["diagnostic_pss"] = benchmark.process_sample(None, set(), str(root / "base"))
                sample["pss_collected"] = True
            output.write(json.dumps(sample) + "\n")
            output.flush()
            if wait_for_observer_stop(stop_fd, interval):
                break
        output.flush()
        os.fsync(output.fileno())


def verify_outputs(root, cohort, identities, observed=True):
    records = []
    control = json.loads((root / "control-result.json").read_text())
    parent = cohort.path / ("blaze_%d_spawns.slice" % control["server_pid"])
    if observed:
        protocol.require(parent == cohort.groups["actions"][0], "Wrong retained action parent")
    for identity in identities:
        value = json.loads((root / "links/bazel-bin" / ("record_" + identity + ".json")).read_text())
        protocol.require(value["identity"] == identity, "Wrong action output")
        placements = [line.removeprefix("0::") for line in value["placement"].splitlines()
                      if line.startswith("0::")]
        protocol.require(len(placements) == 1, "Ambiguous unified action placement")
        action = PurePosixPath("/sys/fs/cgroup") / placements[0].lstrip("/")
        protocol.require(action.parent == PurePosixPath(parent.as_posix())
                         and native.ACTION_SCOPE.fullmatch(action.name), "Action escaped native parent")
        protocol.require(value["final_placement"] == value["placement"], "Action moved cgroup")
        protocol.require(len(value["children"]) == 3, "Missing short-lived helper")
        protocol.require(all(c["placement"] == value["placement"] and c["cpu_ns"] >= 100000000
                             for c in value["children"]), "Helper escaped or did not execute")
        records.append(value)
    protocol.require({p.name for p in (root / "gates").iterdir()} ==
                     {identity + ".attempt" for identity in identities}, "Missing or extra producer attempt")
    if observed:
        native.execution_oracle(native.read_json_stream(root / "execution.json"), identities)
    protocol.require([r["kind"] for r in control["commands"]] == ["build", "shutdown"]
                     and all(r["returncode"] == 0 for r in control["commands"]), "Lifecycle failed")
    return records, control


def enter(path):
    (path / "cgroup.procs").write_text(str(os.getpid()))
    protocol.require(native.cgroup_path(Path("/proc/self/cgroup").read_text()) ==
                     Path(native.relative_cgroup(path)), "Coordinator placement failed")


def finish_accounting(cohort, root, arm, config, row):
    """Preserve workload evidence and attempt cleanup even if final accounting fails."""
    try:
        raw, row["final_counters"] = cohort.final(require_actions=arm == "observed")
        actual_quota, actual_period = raw["whole"]["files"]["cpu.max"].split()
        row["effective_resources"] = {
            "cpu_quota_us": int(actual_quota), "cpu_period_us": int(actual_period),
            "memory_max_bytes": raw["whole"]["files"]["memory.max"],
            "timeout_seconds": config["resources"]["timeout_seconds"],
        }
        row["action_partition"] = ("independent-retained-action-parent" if arm == "observed"
                                   else "unavailable-after-ordinary-cleanup")
        helper_scope = "actions" if arm == "observed" else "whole"
        protocol.require(row["final_counters"][helper_scope]["cpu_usage_usec"] + 2000 >=
                         row.get("short_lived_helper_cpu_usec", 0),
                         "Cgroup action CPU omitted short-lived helper cost")
        if root.exists():
            protocol.write_new(root / "raw-final-counters.json", raw)
    except Exception as error:
        # A programming error is also evidence of a failed arm. Do not replace the workload's
        # original oracle errors or skip owned cleanup when reporting it.
        row["oracle_errors"].append("final accounting: " + type(error).__name__ + ": " + str(error))
    finally:
        try:
            cohort.close()
        except Exception as error:
            row["oracle_errors"].append("owned cleanup: " + type(error).__name__ + ": " + str(error))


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
        root.mkdir()
        for name in ("home", "tmp", "links", "gates", "repo-contents"):
            (root / name).mkdir()
        shutil.copytree(config["repository_seed"]["path"], root / "repo-cache")
        copied_seed = seed_manifest(root / "repo-cache")
        protocol.require(copied_seed["files"] == config["repository_seed"]["files"]
                         and copied_seed["bytes"] == config["repository_seed"]["bytes"],
                         "Copied repository population differs from the frozen starting state")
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
        protocol.write_new(root / "run.json", {"build": build, "shutdown": shutdown,
            "timeout_seconds": config["resources"]["timeout_seconds"],
            "native_invocation_id": invocation, "native_trace_enabled": arm == "observed",
            "control_placement": "0::" + native.relative_cgroup(cohort.groups["control"][0])})
        (root / "control.py").write_text(CONTROL)
        launcher = config["pins"]["launcher"]["path"]
        env = {"PATH": "/usr/bin:/bin", "HOME": str(root / "home"), "LANG": "C.UTF-8",
               "TMPDIR": str(root / "tmp"), "XDG_CACHE_HOME": str(root / "home/cache")}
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
    config = registered["config"]
    for pin in list(config["pins"].values()) + list(config["source_pins"].values()):
        if "path" in pin:
            protocol.require(native.digest(pin["path"]) == pin["sha256"], "Pinned input changed")
    protocol.require(seed_manifest(config["repository_seed"]["path"]) == config["repository_seed"],
                     "Frozen small repository seed changed")
    root = Path(config["run_root"])
    protocol.require(not root.exists(), "Never resume or overwrite an old measurement root")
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
    freeze.add_argument("--confirmation-blocks", type=int, default=20)
    freeze.add_argument("--observer-interval-seconds", type=float, default=0.25)
    freeze.add_argument("--observer-mode", choices=OBSERVER_MODES, default="cgroup-placement")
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
