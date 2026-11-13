"""SkyWalker M0 runner. No shell execution, global cleanup, cache flush or daemon killing."""
import argparse
import hashlib
import json
import math
import os
import platform
import random
import shutil
import signal
import statistics
import subprocess
import sys
import time
from pathlib import Path

BASE_COMMIT = "86c127470f4b0ab25a066788d8436e5cde1e9a0d"
CACHE_STATES = ("cold_application", "warm_resident", "restart_preserved_disk")
SAFE_ENV = ("PATH", "HOME", "USER", "LANG", "LC_ALL", "SYSTEMROOT", "WINDIR")


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


_HARNESS_SOURCE = Path(__file__).read_bytes()
_HARNESS_SOURCE_SHA256 = hashlib.sha256(_HARNESS_SOURCE).hexdigest()


def dump(path, value):
    # Artifacts are written once; never overwrite another experiment.
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def snapshot(root):
    """Records file contents, modes, empty directories and symlinks without following them."""
    root = Path(root)
    rows = {}
    for directory, dirs, files in os.walk(root, followlinks=False):
        dirs.sort()
        files.sort()
        for name in dirs + files:
            path = Path(directory) / name
            rel = path.relative_to(root).as_posix()
            st = path.lstat()
            row = {"mode": st.st_mode & 0o777}
            if path.is_symlink():
                row.update(kind="symlink", target=os.readlink(path))
            elif path.is_dir():
                row.update(kind="directory")
            else:
                row.update(kind="file", size=st.st_size, sha256=sha(path))
            rows[rel] = row
    return rows


def check_inputs(root, fixture):
    errors = []
    for name, expected in fixture["sources"].items():
        path = Path(root) / name
        if not path.is_file() or path.is_symlink() or sha(path) != expected:
            errors.append("fixture input differs: " + name)
    return errors


def check_outputs(artifact_root, oracle, forbidden=()):
    errors = []
    root = Path(artifact_root)
    for name, expected in oracle.items():
        relative = Path(name)
        if relative.is_absolute() or ".." in relative.parts:
            raise ValueError("unsafe oracle output path: " + name)
        path = root / relative
        if not path.is_file():
            errors.append("missing output: " + name)
        elif sha(path) != expected:
            errors.append("wrong output: " + name)
    for name in forbidden:
        if Path(name).is_absolute() or ".." in Path(name).parts:
            raise ValueError("unsafe forbidden output path")
        if (root / name).exists():
            errors.append("undemanded output exists: " + name)
    return errors


def fixture_labels(fixture, case_name):
    case = fixture["cases"][case_name]
    if "expected_labels" in case:
        return case["expected_labels"]
    # Read older immutable fixtures without mutating their captured manifests.
    if case_name == "explicit":
        return case["targets"]
    if case_name != "recursive_exclusion":
        raise ValueError("fixture case needs explicit expected expansion labels")
    labels = ["//chain:n%d" % i for i in range(fixture["size"])]
    labels += ["//diamond:" + name for name in ("left", "right", "shared", "top")]
    labels += ["//tree/p%04d:node" % i for i in range(fixture["size"])]
    labels.append("//unused:requested")
    if fixture.get("added_package"):
        labels.append("//tree/added:node")
    if not fixture.get("no_root_build"):
        labels.append("//:empty")
    return sorted(labels)


def pattern_errors(events, expected_patterns, expected_labels):
    """Require the native fixture's actual successful BEP expansion and target closure."""
    errors = []
    matches = [event for event in events
               if event.get("id", {}).get("pattern", {}).get("pattern") == expected_patterns]
    if len(matches) != 1:
        return ["expected exactly one target-pattern expansion event"]
    expansion = matches[0]
    if "aborted" in expansion or not isinstance(expansion.get("expanded"), dict):
        return ["required target-pattern expansion is missing or aborted"]
    children = [child for child in expansion.get("children", []) if "targetConfigured" in child]
    labels = [child["targetConfigured"].get("label") for child in children]
    if len(labels) != len(set(labels)) or set(labels) != set(expected_labels):
        errors.append("target-pattern expansion labels differ from fixture oracle")
    by_id = {}
    for event in events:
        key = json.dumps(event.get("id", {}), sort_keys=True)
        by_id.setdefault(key, []).append(event)
    for child in children:
        configured = by_id.get(json.dumps(child, sort_keys=True), [])
        if len(configured) != 1 or "aborted" in configured[0] or "configured" not in configured[0]:
            errors.append("missing or aborted configured target: " + str(child["targetConfigured"]))
            continue
        completions = [item for item in configured[0].get("children", []) if "targetCompleted" in item]
        if not completions:
            errors.append("configured target has no completion child: " + str(child["targetConfigured"]))
        for completion in completions:
            completed = by_id.get(json.dumps(completion, sort_keys=True), [])
            if (len(completed) != 1 or "aborted" in completed[0]
                    or completed[0].get("completed", {}).get("success") is not True):
                errors.append("missing or unsuccessful target completion: " + str(completion["targetCompleted"]))
    return errors


def bep_result(path, expected_patterns=None, expected_labels=None):
    if not Path(path).is_file():
        return {"complete": False, "success": False, "error": "missing BEP"}
    finished = []
    actions = 0
    last_message = False
    last_message_count = 0
    events = []
    try:
        with Path(path).open(encoding="utf-8") as stream:
            for line in stream:
                event = json.loads(line)
                if not isinstance(event, dict):
                    raise ValueError("BEP event must be an object")
                events.append(event)
                if last_message:
                    return {"complete": False, "success": False, "error": "event after lastMessage"}
                last_message = event.get("lastMessage") is True
                last_message_count += int(last_message)
                if "buildFinished" in event.get("id", {}) and "finished" in event:
                    finished.append(event["finished"])
                if "action" in event:
                    actions += 1
    except (ValueError, OSError) as exc:
        return {"complete": False, "success": False, "error": str(exc)}
    errors = (pattern_errors(events, expected_patterns, expected_labels)
              if expected_patterns is not None else [])
    return {"complete": len(finished) == 1 and last_message_count == 1 and not errors,
            "success": len(finished) == 1 and finished[0].get("overallSuccess") is True,
            "pattern_checked": expected_patterns is not None, "errors": errors,
            "action_events": actions,
            "note": "BEP action events are not actual producer counts or first-execution proof"}


def foreign_builds():
    """Conservative warning: idle foreign Bazel servers also disqualify precise economics."""
    rows = []
    proc = Path("/proc")
    if not proc.exists():
        return None
    for path in proc.iterdir():
        if not path.name.isdigit() or int(path.name) == os.getpid():
            continue
        try:
            command = (path / "cmdline").read_bytes().replace(b"\0", b" ").decode(errors="replace")
            if "bazel(" in command or "A-server.jar" in command:
                rows.append({"pid": int(path.name), "kind": "foreign_bazel_server"})
        except OSError:
            pass
    return rows


def producer_oracle(path, outputs, require_all):
    """Counts uncached logged spawns for controlled local fixtures, not remote retry attempts."""
    counts = {name: 0 for name in outputs}
    errors = []
    if not Path(path).is_file():
        return {"counts": counts, "errors": ["missing execution log"]}
    try:
        text = Path(path).read_text(encoding="utf-8")
        decoder, position = json.JSONDecoder(), 0
        while position < len(text):
            if text[position].isspace():
                position += 1
                continue
            event, position = decoder.raw_decode(text, position)
            if not isinstance(event, dict):
                raise ValueError("execution event must be an object")
            cached = event.get("cacheHit", event.get("cache_hit", False))
            runner = event.get("runner", "")
            if cached or "cache hit" in runner:
                continue
            for logged in event.get("listedOutputs", event.get("listed_outputs", [])):
                for name in counts:
                    if logged == name or logged.endswith("/bin/" + name):
                        if not runner:
                            errors.append("producer runner missing: " + name)
                        counts[name] += 1
    except (ValueError, OSError, TypeError) as exc:
        errors.append("invalid execution log: " + str(exc))
    for name, count in counts.items():
        if count > 1:
            errors.append("duplicate actual producer: " + name)
        elif require_all and count != 1:
            errors.append("missing actual producer evidence: " + name)
    return {"counts": counts, "errors": errors,
            "scope": "uncached completed local spawns for fixture output identities; not hedged remote attempts"}


def census_errors(sample):
    observed = {tuple(row) for row in sample["observed_identities"]}
    accounted = {(row["pid"], row["start_ticks"]) for row in sample["processes"]}
    return ["omitted live process accounting: %d/%d" % identity
            for identity in sorted(observed - accounted)]


def cgroup_snapshot():
    if platform.system() != "Linux":
        return None
    try:
        group = Path("/proc/self/cgroup").read_text().strip()
        if not group.startswith("0::"):
            return None
        relative = group[3:].lstrip("/")
        root = Path("/sys/fs/cgroup") / relative
        result = {"path": str(root)}
        for name in ("memory.current", "memory.peak", "memory.max", "memory.swap.current",
                     "cpu.max", "cpu.stat", "memory.stat", "io.stat", "cgroup.procs"):
            path = root / name
            if path.is_file():
                result[name] = path.read_text().strip()
        return result
    except OSError:
        return None


def host_state(output_root):
    memory = {}
    if Path("/proc/meminfo").is_file():
        for line in Path("/proc/meminfo").read_text().splitlines():
            key, value = line.split(":", 1)
            if key in ("MemTotal", "MemAvailable", "SwapTotal", "SwapFree", "Shmem"):
                memory[key] = int(value.split()[0]) * 1024
    return {"platform": platform.platform(), "cpu_count": os.cpu_count(),
            "memory_bytes": memory, "disk_free_bytes": shutil.disk_usage(output_root).free,
            "load_average": list(os.getloadavg()) if hasattr(os, "getloadavg") else None,
            "foreign_builds": foreign_builds(), "cgroup": cgroup_snapshot()}


def performance_holds(state, manifest, blocks):
    reasons = []
    if state["foreign_builds"] is None:
        reasons.append("foreign process inventory unavailable")
    elif state["foreign_builds"]:
        reasons.append("foreign Bazel servers/builds present")
    available = state["memory_bytes"].get("MemAvailable")
    if available is None or available < manifest.get("minimum_available_memory_bytes", 2 * 1024**3):
        reasons.append("available host memory below guard or unmeasured")
    if state["disk_free_bytes"] < manifest.get("minimum_free_disk_bytes", 2 * 1024**3):
        reasons.append("free disk below guard")
    cgroup = state["cgroup"]
    expected = manifest.get("dedicated_cgroup")
    if not expected or not cgroup or cgroup["path"] != expected:
        reasons.append("verified dedicated cgroup not configured/current")
    elif set(cgroup.get("cgroup.procs", "").split()) != {str(os.getpid())}:
        reasons.append("dedicated cgroup already contains other processes")
    if blocks < 12:
        reasons.append("fewer than 12 independent confirmation blocks")
    if any(not arm.get("sha256") for arm in manifest["arms"]):
        reasons.append("binary digests not preregistered")
    if manifest.get("os_cache") not in ("warm", "uncontrolled", "controlled_cold"):
        reasons.append("OS cache state missing")
    if manifest.get("os_cache") == "controlled_cold" and not manifest.get("os_cache_evidence"):
        reasons.append("controlled cold OS cache lacks evidence")
    if not manifest.get("confirmation_registered"):
        reasons.append("confirmation sample/primary endpoints not registered")
    return reasons


def schedule(names, blocks, seed):
    rng = random.Random(seed)
    order = list(names)
    rng.shuffle(order)
    result = []
    for block in range(blocks):
        if block and block % len(order) == 0:
            rng.shuffle(order)
        offset = block % len(order)
        result.append(order[offset:] + order[:offset])
    return result


def ratio_interval(pairs, seed=0, resamples=10000, alpha=0.05):
    """Resample paired blocks, never individual actions within a build."""
    if len(pairs) < 2 or any(a <= 0 or b <= 0 for a, b in pairs):
        raise ValueError("need at least two positive paired observations")
    logs = [math.log(candidate / reference) for reference, candidate in pairs]
    rng = random.Random(seed)
    samples = sorted(math.exp(statistics.mean(rng.choices(logs, k=len(logs))))
                     for _ in range(resamples))
    lo = samples[max(0, int(resamples * alpha / 2))]
    hi = samples[min(resamples - 1, math.ceil(resamples * (1 - alpha / 2)) - 1)]
    return {"ratio": math.exp(statistics.mean(logs)), "low": lo, "high": hi,
            "blocks": len(pairs), "method": "paired-block percentile bootstrap",
            "alpha": alpha}


def ceiling_gate(interval, ceiling):
    if interval["high"] <= ceiling:
        return "PASS"
    if interval["low"] > ceiling:
        return "FAIL"
    return "INCONCLUSIVE"


def process_namespace(pid):
    try:
        namespace = os.readlink("/proc/%d/ns/pid" % pid)
        status = Path("/proc", str(pid), "status").read_text()
        nspid = next((line.split()[1:] for line in status.splitlines()
                      if line.startswith("NSpid:")), [])
        return {"pid_namespace": namespace, "namespace_pids": [int(v) for v in nspid]}
    except (OSError, ValueError):
        return {"pid_namespace": None, "namespace_pids": []}


def validated_server(marker, table):
    """An output-base PID file alone is not authority: validate live argv and start identity."""
    metadata = Path(marker) / "server" / "server.pid.txt"
    if not metadata.is_file():
        return None
    try:
        pid = int(metadata.read_text().strip())
        if pid not in table:
            return {"status": "stale", "pid": pid, "metadata": str(metadata)}
        argv = Path("/proc", str(pid), "cmdline").read_bytes().split(b"\0")
        current = Path("/proc", str(pid), "stat").read_text()
        current_start = int(current[current.rfind(")") + 2:].split()[19])
        if current_start != table[pid][1]:
            return {"status": "reused_pid", "pid": pid, "metadata": str(metadata)}
        expected = ("--output_base=" + marker).encode()
        if expected not in argv:
            return {"status": "mismatched_live_pid", "pid": pid, "metadata": str(metadata)}
        return {"status": "validated", "pid": pid, "start_ticks": table[pid][1],
                "parent_pid": table[pid][0], "metadata": str(metadata),
                "output_base": marker, **process_namespace(pid)}
    except (OSError, ValueError):
        return {"status": "unavailable", "metadata": str(metadata)}


def process_sample(root_pid, owned, marker):
    """Sample tree PSS and CPU. Not a substitute for complete cgroup CPU accounting."""
    table = {}
    for path in Path("/proc").iterdir():
        if not path.name.isdigit():
            continue
        try:
            stat = (path / "stat").read_text()
            fields = stat[stat.rfind(")") + 2:].split()
            pid = int(path.name)
            table[pid] = (int(fields[1]), int(fields[19]),
                          (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK"))
            if pid == root_pid:
                owned.add((pid, table[pid][1]))
        except (OSError, ValueError, IndexError):
            pass
    server = validated_server(marker, table)
    if server and server["status"] == "validated":
        owned.add((server["pid"], server["start_ticks"]))
    # Retain identities after daemon reparenting, plus discover output-base owners.
    changed = True
    while changed:
        changed = False
        parents = {pid for pid, start in owned if pid in table and table[pid][1] == start}
        for pid, (ppid, start, _) in table.items():
            if (pid, start) not in owned and ppid in parents:
                owned.add((pid, start))
                changed = True
    for pid, (_, start, _) in table.items():
        if (pid, start) in owned:
            continue
        try:
            argv = Path("/proc", str(pid), "cmdline").read_bytes().split(b"\0")
            if ("--output_base=" + marker).encode() in argv:
                owned.add((pid, start))
        except OSError:
            pass
    rows = []
    for pid, start in sorted(owned):
        if pid not in table or table[pid][1] != start:
            continue
        pss = None
        try:
            for line in Path("/proc", str(pid), "smaps_rollup").read_text().splitlines():
                if line.startswith("Pss:"):
                    pss = int(line.split()[1]) * 1024
        except OSError:
            pass
        rows.append({"pid": pid, "parent_pid": table[pid][0], "start_ticks": start,
                     "cpu_seconds": table[pid][2], "pss_bytes": pss,
                     **process_namespace(pid)})
    observed = [[pid, start] for pid, start in sorted(owned)
                if pid in table and table[pid][1] == start]
    return {"processes": rows, "observed_identities": observed, "server": server}


def execute(argv, cwd, env, directory, timeout, marker, interval=0.1):
    start = time.monotonic_ns()
    before = cgroup_snapshot()
    owned, samples = set(), []
    accounting_errors = set()
    timed_out = False
    if platform.system() == "Linux":
        before_processes = process_sample(None, owned, marker)
        accounting_errors.update(census_errors(before_processes))
        samples.append({"elapsed_ns": time.monotonic_ns() - start,
                        "phase": "before_client", **before_processes})
    with (directory / "console.log").open("xb") as log:
        process = subprocess.Popen(argv, cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT,
                                   start_new_session=(os.name != "nt"))
        while process.poll() is None:
            if platform.system() == "Linux":
                sample = process_sample(process.pid, owned, marker)
                accounting_errors.update(census_errors(sample))
                samples.append({"elapsed_ns": time.monotonic_ns() - start,
                                "phase": "client_active", **sample})
            if (time.monotonic_ns() - start) / 1e9 > timeout:
                timed_out = True
                if os.name != "nt":
                    os.killpg(process.pid, signal.SIGTERM)
                else:
                    process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    if os.name != "nt":
                        os.killpg(process.pid, signal.SIGKILL)
                    else:
                        process.kill()
                break
            time.sleep(interval)
        returncode = process.wait()
    if platform.system() == "Linux":
        after_processes = process_sample(None, owned, marker)
        accounting_errors.update(census_errors(after_processes))
        samples.append({"elapsed_ns": time.monotonic_ns() - start,
                        "phase": "after_client", **after_processes})
    end = time.monotonic_ns()
    dump(directory / "process-samples.json", samples)
    peaks = [sum(p["pss_bytes"] or 0 for p in s["processes"]) for s in samples]
    return {"argv": argv, "returncode": returncode, "timed_out": timed_out,
            "wall_seconds": (end - start) / 1e9, "sample_interval_seconds": interval,
            "sampled_tree_pss_peak_bytes": max(peaks, default=None),
            "sampled_pss_complete": bool(samples) and all(
                p["pss_bytes"] is not None for s in samples for p in s["processes"]),
            "accounting_errors": sorted(accounting_errors),
            "instance": {"output_base": marker, "binary_sha256": sha(argv[0]),
                         "runner_namespace": process_namespace(os.getpid()),
                         "servers": [s["server"] for s in samples if s.get("server")]},
            "cgroup_before": before, "cgroup_after": cgroup_snapshot(),
            "metric_limits": ["tree PSS includes control and actions",
                              "short-lived processes may fall between samples",
                              "control/action CPU not yet separately attributed",
                              "remote CPU and first-demand/action clocks unmeasured"]}


def validate(manifest):
    if manifest.get("schema_version") != 1:
        raise ValueError("unsupported manifest schema")
    if manifest.get("cache_state") not in CACHE_STATES:
        raise ValueError("unknown cache state")
    arms = manifest.get("arms", [])
    if not arms or len({a["name"] for a in arms}) != len(arms):
        raise ValueError("arms must be nonempty and uniquely named")
    for arm in arms:
        if not arm["name"].replace("_", "").replace("-", "").isalnum():
            raise ValueError("unsafe arm name")
        if not Path(arm["binary"]).is_file():
            raise ValueError("missing binary: " + arm["binary"])
        if arm.get("sha256") and sha(arm["binary"]) != arm["sha256"]:
            raise ValueError("binary digest mismatch: " + arm["name"])
        source_manifest = arm.get("source_manifest")
        if source_manifest and sha(source_manifest["path"]) != source_manifest["sha256"]:
            raise ValueError("candidate source manifest digest mismatch: " + arm["name"])
        for key in ("startup_flags", "build_flags"):
            if not isinstance(arm.get(key, []), list):
                raise ValueError(key + " must be an argv list")
        if manifest["cache_state"] == "warm_resident" and "--batch" in arm.get("startup_flags", []):
            raise ValueError("warm_resident cannot use --batch")
    if manifest.get("blocks", 1) < 1:
        raise ValueError("blocks must be positive")


def run(manifest, output, mode):
    lifecycle_start = time.monotonic_ns()
    validate(manifest)
    output = Path(output).absolute()
    workspace = Path(manifest["workspace"]).absolute()
    if output == workspace or output.is_relative_to(workspace):
        raise ValueError("run artifacts must be outside the input workspace")
    fixture = json.loads((workspace / "fixture.json").read_text(encoding="utf-8"))
    case = fixture["cases"][manifest.get("case", "explicit")]
    if "expected_labels" not in case:
        raise ValueError("regenerate fixture with explicit expected expansion labels before a new run")
    input_errors = check_inputs(workspace, fixture)
    if input_errors:
        raise ValueError("; ".join(input_errors))
    source_before = snapshot(workspace)
    output.mkdir(parents=True, exist_ok=False)
    with (output / "harness-benchmark.py").open("xb") as stream:
        stream.write(_HARNESS_SOURCE)
    dump(output / "ownership.json", {"purpose": "skywalker-benchmark", "created_by_pid": os.getpid()})
    state = host_state(output)
    holds = performance_holds(state, manifest, manifest.get("blocks", 1))
    resolved = dict(manifest, resolved_binaries={a["name"]: sha(a["binary"]) for a in manifest["arms"]})
    resolved["harness"] = {"module_path": str(Path(__file__).resolve()),
                           "sha256_at_import": _HARNESS_SOURCE_SHA256,
                           "preserved_source": str(output / "harness-benchmark.py")}
    dump(output / "manifest.json", resolved)
    dump(output / "host-before.json", state)
    dump(output / "source-before.json", source_before)
    if mode == "performance" and holds:
        report = {"status": "HOLD", "reasons": holds, "runs": [], "measurements_passed": False}
        dump(output / "results.json", report)
        return report
    arms = {a["name"]: a for a in manifest["arms"]}
    ordering = schedule(list(arms), manifest.get("blocks", 1), manifest.get("seed", 0))
    dump(output / "schedule.json", ordering)
    rows = []
    for block, names in enumerate(ordering):
        for name in names:
            arm = arms[name]
            root = output / ("b%03d-%s" % (block, name))
            for child in ("tmp", "links", "repo-cache", "repo-contents", "disk-cache"):
                (root / child).mkdir(parents=True, exist_ok=False)
            startup = [arm["binary"], "--ignore_all_rc_files",
                       "--output_user_root=" + str(root / "user"),
                       "--output_base=" + str(root / "base"),
                       "--host_jvm_args=-Xmx%dm" % manifest.get("heap_mb", 512),
                       "--host_jvm_args=-XX:ActiveProcessorCount=%d" % manifest.get("jobs", 1),
                       "--host_jvm_args=-Djava.io.tmpdir=" + str(root / "tmp"),
                       *arm.get("startup_flags", [])]
            env = {key: os.environ[key] for key in SAFE_ENV if key in os.environ}
            env.update(TMPDIR=str(root / "tmp"), TMP=str(root / "tmp"), TEMP=str(root / "tmp"))
            env.update(manifest.get("environment", {}))
            stages = ["measured"] if manifest["cache_state"] == "cold_application" else ["preparation", "measured"]
            for stage in stages:
                directory = root / stage
                directory.mkdir()
                argv = startup + ["build",
                    "--jobs=%d" % manifest.get("jobs", 1),
                    "--local_resources=cpu=%d" % manifest.get("jobs", 1),
                    "--local_resources=memory=%d" % manifest.get("local_memory_mb", 1024),
                    "--repository_cache=" + str(root / "repo-cache"),
                    "--repo_contents_cache=" + str(root / "repo-contents"),
                    "--disk_cache=" + str(root / "disk-cache"),
                    "--remote_cache=", "--remote_executor=", "--bes_backend=",
                    "--lockfile_mode=off", "--incompatible_autoload_externally=",
                    "--noenforce_project_configs",
                    "--remote_download_outputs=" + manifest.get("output_policy", "minimal"),
                    "--symlink_prefix=" + str(root / "links" / "bazel-"),
                    "--build_event_json_file=" + str(directory / "bep.jsonl"),
                    "--profile=" + str(directory / "profile.json.gz"),
                    "--execution_log_json_file=" + str(directory / "execution.json"),
                    "--noshow_progress", "--color=no", "--curses=no",
                    *arm.get("build_flags", []), "--", *case["targets"]]
                result = execute(argv, workspace, env, directory, manifest.get("timeout_seconds", 300),
                                 str(root / "base"), manifest.get("sample_interval_seconds", 0.1))
                result.update(block=block, arm=name, stage=stage)
                result["bep"] = bep_result(directory / "bep.jsonl", case["targets"],
                    fixture_labels(fixture, manifest.get("case", "explicit")))
                result["oracle_errors"] = check_outputs(
                    root / "links" / "bazel-bin", case["outputs"], fixture["forbidden_outputs"])
                result["producer_oracle"] = producer_oracle(
                    directory / "execution.json", case.get("producer_outputs", []),
                    require_all=(stage == "preparation" or manifest["cache_state"] == "cold_application"))
                result["oracle_errors"].extend(result["producer_oracle"]["errors"])
                result["oracle_errors"].extend(result["bep"].get("errors", []))
                result["oracle_errors"].extend(result["accounting_errors"])
                if snapshot(workspace) != source_before:
                    result["oracle_errors"].append("input workspace changed during run")
                if sha(arm["binary"]) != resolved["resolved_binaries"][name]:
                    result["oracle_errors"].append("binary changed during run")
                source_manifest = arm.get("source_manifest")
                if source_manifest and sha(source_manifest["path"]) != source_manifest["sha256"]:
                    result["oracle_errors"].append("candidate source manifest changed during run")
                result["correct"] = (result["returncode"] == 0 and not result["timed_out"]
                    and result["bep"]["complete"] and result["bep"]["success"]
                    and not result["oracle_errors"])
                rows.append(result)
                if stage == "preparation" and manifest["cache_state"] == "restart_preserved_disk":
                    shutdown = root / "preparation-shutdown"
                    shutdown.mkdir()
                    stopped = execute(startup + ["shutdown"], workspace, env, shutdown, 30,
                                      str(root / "base"))
                    dump(shutdown / "result.json", stopped)
                    if stopped["returncode"]:
                        result["correct"] = False
                        result["oracle_errors"].append("preparation shutdown failed")
                dump(directory / "result.json", result)
                if not result["correct"]:
                    break
            if "--batch" not in arm.get("startup_flags", []):
                shutdown = root / "final-shutdown"
                shutdown.mkdir()
                stopped = execute(startup + ["shutdown"], workspace, env, shutdown, 30,
                                  str(root / "base"))
                dump(shutdown / "result.json", stopped)
                if stopped["returncode"]:
                    rows.append({"block": block, "arm": name, "stage": "shutdown",
                                 "correct": False, "oracle_errors": ["owned daemon shutdown failed"]})
            if not rows[-1]["correct"]:
                break
        if rows and not rows[-1]["correct"]:
            break
    source_after = snapshot(workspace)
    dump(output / "source-after.json", source_after)
    dump(output / "host-after.json", host_state(output))
    correct = bool(rows) and all(row["correct"] for row in rows) and source_before == source_after
    report = {
        "status": "FUNCTIONAL_PASS" if correct else "FAIL",
        "measurements_passed": False,
        "performance_holds": holds + ["control/action attribution and first-demand clocks not yet integrated"],
        "runs": rows,
        "scope": "M0 harness/output oracle only; does not certify M1 byte bounds or no-phase latch",
        "harness_lifecycle_wall_seconds": (time.monotonic_ns() - lifecycle_start) / 1e9,
        "cache_state_detail": {
            "declared": manifest["cache_state"], "os": manifest.get("os_cache", "uncontrolled"),
            "materialized_outputs_after_preparation": manifest["cache_state"] != "cold_application",
            "disk_action_cache": "empty at each arm/block start, retained within that pair",
            "remote_output_policy_proved": False,
        },
    }
    dump(output / "results.json", report)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--output-root", type=Path, required=True)
    parser.add_argument("--mode", choices=("functional", "performance"), default="functional")
    parser.add_argument("--wsl", metavar="DISTRIBUTION")
    args = parser.parse_args()
    if args.wsl:
        if os.name != "nt":
            parser.error("--wsl is a Windows orchestrator option")
        def linux_path(path):
            return subprocess.check_output(
                ["wsl.exe", "-d", args.wsl, "--", "wslpath", "-a", "-u", str(path.absolute())],
                text=True).strip()
        command = ["wsl.exe", "-d", args.wsl, "--", "python3", linux_path(Path(__file__)),
                   "--manifest", linux_path(args.manifest), "--output-root", linux_path(args.output_root),
                   "--mode", args.mode]
        return subprocess.call(command)
    if platform.system() != "Linux":
        parser.error("run on Linux or use --wsl; fixture generation and unit tests are portable")
    result = run(json.loads(args.manifest.read_text(encoding="utf-8")), args.output_root, args.mode)
    print(json.dumps({"status": result["status"], "results": str(args.output_root / "results.json")}))
    return 0 if result["status"] == "FUNCTIONAL_PASS" else 2 if result["status"] == "HOLD" else 1


if __name__ == "__main__":
    raise SystemExit(main())
