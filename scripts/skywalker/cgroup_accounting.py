"""Task-owned Linux cgroup v2 accounting for explicit launch boundaries.

This is a component qualification runner, not a qualified Bazel benchmark. The
observer and outer launcher run outside the cohort and are explicitly excluded.
Actual Bazel control/action separation is HOLD until every executor launch is
connected to the sibling action boundary, including persistent/remote workers.

Kernel interface: https://docs.kernel.org/admin-guide/cgroup-v2.html
At-birth placement: https://man7.org/linux/man-pages/man2/clone.2.html
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import time
import uuid


CGROUP_MOUNT = Path("/sys/fs/cgroup")
COUNTER_FILES = ("cpu.stat", "memory.stat", "memory.events", "memory.events.local",
                 "cgroup.events", "pids.events")
SCALAR_FILES = ("memory.current", "memory.peak", "memory.swap.current",
                "memory.swap.peak", "memory.max", "memory.high", "memory.swap.max",
                "pids.current", "pids.peak", "pids.max")
RAW_FILES = ("cpu.max", "cpu.weight", "io.stat", "cgroup.type", "cgroup.procs",
             "cgroup.controllers", "cgroup.subtree_control")


def flat_counters(text):
    result = {}
    for line in text.splitlines():
        key, value = line.split()
        if key in result:
            raise ValueError("duplicate counter: " + key)
        result[key] = int(value)
    return result


def pressure(text):
    result = {}
    for line in text.splitlines():
        kind, *fields = line.split()
        if kind in result:
            raise ValueError("duplicate pressure kind: " + kind)
        result[kind] = {}
        for field in fields:
            key, value = field.split("=", 1)
            result[kind][key] = int(value) if key == "total" else float(value)
    return result


def snapshot(path):
    """Raw kernel counters, not an atomic sample and not process RSS/PSS."""
    path = Path(path)
    result = {"path": str(path), "start_monotonic_ns": time.monotonic_ns(),
              "files": {}, "unavailable": {}}
    parsers = {name: flat_counters for name in COUNTER_FILES}
    parsers.update({name: lambda s: int(s) if s.strip() != "max" else "max"
                    for name in SCALAR_FILES})
    parsers.update({name: str.strip for name in RAW_FILES})
    parsers.update({kind + ".pressure": pressure for kind in ("cpu", "memory", "io")})
    for name, parser in parsers.items():
        try:
            result["files"][name] = parser((path / name).read_text())
        except FileNotFoundError:
            result["unavailable"][name] = "not exposed by this kernel/delegation"
        except PermissionError:
            result["unavailable"][name] = "permission denied"
    result["end_monotonic_ns"] = time.monotonic_ns()
    return result


def delta(before, after):
    """Only cumulative CPU/PSI counters are differenced; peaks/gauges never are."""
    result = {"cpu": {}, "pressure_total_usec": {}}
    for key, value in after["files"].get("cpu.stat", {}).items():
        old = before["files"].get("cpu.stat", {}).get(key)
        if old is not None:
            if value < old:
                raise ValueError("CPU counter regressed: " + key)
            result["cpu"][key] = value - old
    for kind in ("cpu", "memory", "io"):
        name = kind + ".pressure"
        for scope, values in after["files"].get(name, {}).items():
            old = before["files"].get(name, {}).get(scope, {}).get("total")
            if old is not None:
                value = values["total"] - old
                if value < 0:
                    raise ValueError("PSI counter regressed: " + name)
                result["pressure_total_usec"][kind + "." + scope] = value
    return result


class OwnedCohort:
    """Mutates only a uniquely created child of an explicitly delegated parent."""

    def __init__(self, parent):
        if platform.system() != "Linux":
            raise RuntimeError("cgroup accounting requires Linux")
        parent = Path(parent)
        if parent.is_symlink() or parent.resolve() != parent:
            raise ValueError("delegated parent must be a resolved nonsymlink absolute path")
        if parent == CGROUP_MOUNT or not parent.is_relative_to(CGROUP_MOUNT):
            raise ValueError("use an explicit delegated subtree, not the cgroup mount root")
        enabled = set((parent / "cgroup.subtree_control").read_text().split())
        if not {"cpu", "memory"} <= enabled:
            raise RuntimeError("parent must already delegate cpu and memory; no global changes")
        self.path = parent / ("skywalker-cg-" + uuid.uuid4().hex)
        self.path.mkdir(mode=0o700)
        self.identity = self.path.stat().st_ino
        self.groups = {}
        try:
            if (self.path / "cgroup.type").read_text().strip() != "domain":
                raise RuntimeError("a domain cgroup is required")
            available = set((self.path / "cgroup.controllers").read_text().split())
            controllers = sorted(available & {"cpu", "memory", "pids", "io"})
            (self.path / "cgroup.subtree_control").write_text(
                " ".join("+" + item for item in controllers))
            for name in ("control", "actions"):
                path = self.path / name
                path.mkdir(mode=0o700)
                self.groups[name] = (path, path.stat().st_ino)
        except BaseException:
            for path, _ in reversed(list(self.groups.values())):
                path.rmdir()
            self.path.rmdir()
            raise

    def _verify(self):
        if self.path.is_symlink() or self.path.stat().st_ino != self.identity:
            raise RuntimeError("owned cgroup identity changed")
        for path, inode in self.groups.values():
            if path.is_symlink() or path.parent != self.path or path.stat().st_ino != inode:
                raise RuntimeError("owned leaf identity changed")

    def directory_fd(self, role):
        self._verify()
        path, _ = self.groups[role]
        return os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)

    def snapshot(self):
        self._verify()
        return {"cohort": snapshot(self.path),
                **{name: snapshot(path) for name, (path, _) in self.groups.items()}}

    def populated(self):
        self._verify()
        return flat_counters((self.path / "cgroup.events").read_text())["populated"] != 0

    def terminate_owned(self):
        self._verify()
        # The inode-checked, newly created cohort is the sole kill scope. No PID enumeration.
        (self.path / "cgroup.kill").write_text("1")

    def close(self):
        self._verify()
        if self.populated():
            raise RuntimeError("owned cgroup still populated; refusing removal")
        children = {path.name for path in self.path.iterdir() if path.is_dir()}
        if children != set(self.groups):
            raise RuntimeError("unexpected descendants; refusing recursive removal")
        for path, _ in self.groups.values():
            path.rmdir()
        self.path.rmdir()

    def run(self, launcher, argv, *, role="control", cwd=None, timeout=10,
            pass_fds=()):
        """Runs a finite explicit workload and waits for all inherited descendants."""
        launcher = Path(launcher).resolve(strict=True)
        if not argv or any(not isinstance(arg, str) for arg in argv):
            raise ValueError("command must be a nonempty string argv array")
        before = self.snapshot()
        start = time.monotonic_ns()
        fd = self.directory_fd(role)
        process = None
        timed_out = False
        try:
            process = subprocess.Popen([str(launcher), str(fd), "--", *argv], cwd=cwd,
                                       pass_fds=(fd, *pass_fds), stdout=subprocess.PIPE,
                                       stderr=subprocess.PIPE, text=True)
            try:
                stdout, stderr = process.communicate(timeout=timeout)
            except subprocess.TimeoutExpired:
                timed_out = True
                self.terminate_owned()
                stdout, stderr = process.communicate(timeout=5)
            returned = time.monotonic_ns()
            while self.populated():
                if (time.monotonic_ns() - start) / 1e9 >= timeout:
                    timed_out = True
                    self.terminate_owned()
                    break
                time.sleep(0.005)
            deadline = time.monotonic() + 5
            while self.populated() and time.monotonic() < deadline:
                time.sleep(0.005)
            if self.populated():
                raise RuntimeError("owned descendants did not quiesce after timeout")
        except BaseException:
            if process is not None:
                self.terminate_owned()
                process.communicate(timeout=5)
            raise
        finally:
            os.close(fd)
        end = time.monotonic_ns()
        after = self.snapshot()
        return {"schema_version": 1, "status": "COMPONENT_EVIDENCE_ONLY",
                "argv": argv, "role": role, "returncode": process.returncode,
                "timed_out": timed_out, "stdout": stdout, "stderr": stderr,
                "start_monotonic_ns": start, "client_return_monotonic_ns": returned,
                "quiescence_monotonic_ns": end, "before": before, "after": after,
                "delta": {name: delta(before[name], after[name]) for name in before},
                "launcher_sha256": hashlib.sha256(launcher.read_bytes()).hexdigest(),
                "limits": ["outer observer/launcher CPU is excluded from cohort counters",
                           "explicit launch attribution only; actual Bazel partition is HOLD",
                           "kernel counters and PSI snapshots are not atomic across files/groups",
                           "memory.peak is aggregate lifetime charge, not sum of component peaks",
                           "shared file/page-cache charges follow kernel first-charge attribution",
                           "remote CPU, instrumentation overhead and economics are unqualified"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--delegated-parent", required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--role", choices=("control", "actions"), default="control")
    parser.add_argument("--timeout", type=float, default=10)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    # Reserve an evidence file before creating a cgroup; never overwrite another run.
    with Path(args.output).open("x", encoding="utf-8") as output:
        cohort = OwnedCohort(args.delegated_parent)
        try:
            result = cohort.run(args.launcher, command, role=args.role, timeout=args.timeout)
            json.dump(result, output, indent=2, sort_keys=True)
            output.write("\n")
        finally:
            cohort.close()


if __name__ == "__main__":
    main()
