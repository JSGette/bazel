"""Narrow disk-cache restoration oracle; no full-closure or performance qualification."""
import itertools
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import time

import benchmark
import m3_normalizer as normalizer

ARMS = ("upstream", "candidate", "candidate_action_paging_zero")
MODES = ("minimal", "toplevel")
NAMESPACE = Path("/home/jgett/skywalker-m3-normalizer-warm-20261114/f862b1ba-v1")
CASES = tuple(arm + "-" + mode for arm in ARMS for mode in MODES)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def validate_seed(cold, expected_seed_root, cold_bundle_sha256):
    """All proof checks precede any creation of a warm namespace or baseline."""
    manifest = read(cold / "upstream-prepared.json")
    root = Path(manifest["run_root"])
    require(root == Path(expected_seed_root) and root.resolve() == root, "wrong seed namespace")
    wrapper = read(cold.parent / "upstream-registered-result.json")
    result = read(root / "result.json")
    require(wrapper["status"] == "REGISTERED_CAPABILITY_PASS" and wrapper["runner_returncode"] == 0
        and wrapper["frozen_bundle_unchanged"] is True and wrapper["activation"]["status"] == "PASS"
        and wrapper["workload_result_sha256"] == benchmark.sha(root / "result.json"), "seed registration did not pass unchanged")
    require(result["status"] == "CAPABILITY_PROBE_PASS" and result["returncode"] == 0
        and result["timed_out"] is False and result["inputs_unchanged"] is True and result["binary_unchanged"] is True
        and result["shutdown_returncode"] == 0 and result["output_oracle"]["status"] == "PASS", "seed capability did not pass")
    registered = read(root / "manifest.json")
    command = manifest["commands"][0]
    require(registered["prepared"] == manifest and registered["registered"] == command
        and result["argv"] == command["argv"], "seed command or manifest differs")
    for field, filename in (("benchmark_sha256", "benchmark.py"), ("normalizer_oracle_sha256", "m3_normalizer.py"),
                            ("runner_sha256", "workload_smoke.py"), ("snapshot_verifier_sha256", "workload_commands.py")):
        require(registered[field] == benchmark.sha(cold / "skywalker/scripts/skywalker" / filename), "seed helper provenance differs")
    shutdown = read(root / "shutdown/result.json")
    require(shutdown["returncode"] == 0 and shutdown["timed_out"] is False
        and shutdown["argv"] == command["shutdown_argv"], "seed owned shutdown missing")
    # Do not reuse a cache while an owner process can still modify it.
    active = []
    marker = str(root / "base").encode()
    for process in Path("/proc").iterdir():
        if not process.name.isdigit() or int(process.name) in (os.getpid(), os.getppid()):
            continue
        try:
            argv = (process / "cmdline").read_bytes().split(b"\0")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if any(a == b"--output_base=" + marker or (a == b"--output_base" and i + 1 < len(argv) and argv[i + 1] == marker)
               for i, a in enumerate(argv)):
            active.append(process.name)
    require(not active, "seed output-base owner is still alive")
    before, after = read(root / "sources-before.json"), read(root / "sources-after.json")
    require(before == after == benchmark.snapshot(command["cwd"]), "seed source evidence or current snapshot changed")
    import workload_commands
    workload_commands.verify_snapshot({"snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    require(benchmark.sha(manifest["binary"]) == manifest["binary_sha256"], "seed binary changed")
    binary = normalizer.select_executable(root)
    producer = normalizer.producer_evidence(root, binary)
    behavior = read(root / "normalizer-behavior/result.json")
    require(behavior == result["output_oracle"] and behavior["status"] == "PASS" and behavior["returncode"] == 0
        and behavior["producer"] == producer and behavior["binary_sha256"] == benchmark.sha(binary), "seed producer or behavior proof differs")
    probe = root / "normalizer-behavior"
    require((probe / "switch.yaml").read_bytes() == normalizer.INPUT
        and benchmark.sha(probe / "switch.yaml") == behavior["input_sha256"]
        and normalizer.validate_output(probe / "output", 0) == behavior["output"]
        and benchmark.sha(probe / "output/switch.json") == behavior["output_sha256"], "seed behavior files changed")
    relative = binary.relative_to(root / "base/execroot")
    artifact = {"workspace": relative.parts[0], "output": Path(*relative.parts[1:]).as_posix(),
        "sha256": benchmark.sha(binary), "logical_bytes": binary.stat().st_size}
    require(artifact_path(root, artifact) == binary and artifact["output"] == producer["output"], "seed artifact path differs")
    bep_artifact(root / "bep.jsonl", artifact)
    return {"root": str(root), "artifact": artifact, "cold_bundle_sha256": cold_bundle_sha256,
        "seed_result_sha256": benchmark.sha(root / "result.json"), "registered_result_sha256": benchmark.sha(cold.parent / "upstream-registered-result.json"),
        "seed_wall_seconds": result["wall_seconds"], "seed_lifecycle_seconds": result["lifecycle_seconds"],
        "seed_shutdown_seconds": shutdown["wall_seconds"], "status": "PROVEN_SEED_NOT_A_WARM_COHORT_RESULT",
        "qualification": "M3_HOLD", "performance_claim": False}


def records(path, chunk_size=1024 * 1024):
    """Retain at most an incomplete record plus a chunk, not the whole concatenated log."""
    require(chunk_size > 0, "invalid decoder chunk size")
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "duplicate execution JSON field: " + key)
            result[key] = value
        return result
    def nonfinite(value):
        raise ValueError("nonfinite execution JSON value: " + value)
    decoder, buffer, eof = json.JSONDecoder(object_pairs_hook=unique, parse_constant=nonfinite), "", False
    with Path(path).open(encoding="utf-8") as stream:
        while True:
            buffer = buffer.lstrip()
            if not buffer and eof:
                return
            try:
                row, end = decoder.raw_decode(buffer)
            except json.JSONDecodeError:
                if eof:
                    raise ValueError("malformed or truncated execution record")
                chunk = stream.read(chunk_size)
                eof = not chunk
                buffer += chunk
                continue
            yield row
            buffer = buffer[end:]


def safe_relative(value):
    require(isinstance(value, str) and value and "\\" not in value and ":" not in value, "invalid relative path")
    relative = PurePosixPath(value)
    require(not relative.is_absolute() and ".." not in relative.parts
            and str(relative) == value and value != ".", "unsafe or noncanonical relative path")
    return Path(*relative.parts)


def artifact_path(root, artifact):
    require(isinstance(artifact.get("sha256"), str) and re.fullmatch(r"[0-9a-f]{64}", artifact["sha256"])
            and type(artifact.get("logical_bytes")) is int and artifact["logical_bytes"] > 0,
            "invalid seed artifact digest or size")
    workspace = safe_relative(artifact["workspace"])
    require(len(workspace.parts) == 1, "workspace must be one directory name")
    relative = safe_relative(artifact["output"])
    require(relative.parts[0] == "bazel-out" and relative.name == "normalize_cmd", "unexpected normalizer output")
    base = (Path(root) / "base").resolve()
    path = Path(root) / "base/execroot" / workspace / relative
    require(path.resolve(strict=False).is_relative_to(base), "artifact path escapes the owned output base")
    return path


def observe_artifact(root, artifact):
    """Only stat/lstat: never opens the executable or invokes Bazel's virtual filesystem."""
    path = artifact_path(root, artifact)
    try:
        metadata = path.lstat()
    except FileNotFoundError:
        return {"path": str(path), "present": False, "kind": "absent", "logical_bytes": 0,
                "allocated_bytes": 0, "measurement": "OS lstat before any executable read"}
    kind = "regular" if stat.S_ISREG(metadata.st_mode) else "symlink" if stat.S_ISLNK(metadata.st_mode) else "other"
    return {"path": str(path), "present": True, "kind": kind, "logical_bytes": metadata.st_size,
            "allocated_bytes": getattr(metadata, "st_blocks", 0) * 512,
            "allocation_scope": "filesystem blocks, not resident memory or unique physical-device bytes",
            "measurement": "OS lstat before any executable read"}


def producer_evidence(path, artifact, require_link):
    """A fixed-size reduction over fully parsed records, independent of their order."""
    output = safe_relative(artifact["output"]).as_posix()
    count = hits = misses = link_count = 0
    producer = None
    for row in records(path):
        require(isinstance(row, dict) and type(row.get("exitCode", 0)) is int
                and row.get("exitCode", 0) == 0 and not row.get("status", "")
                and isinstance(row.get("runner", ""), str), "unsuccessful or malformed spawn")
        count += 1
        cached = row.get("cacheHit", False) is True
        hits += cached
        misses += not cached
        listed = row.get("listedOutputs", [])
        require(isinstance(listed, list), "malformed listed outputs")
        if output not in listed:
            continue
        link_count += 1
        require(link_count == 1, "duplicate normalizer output producer")
        require(row.get("mnemonic") == "GoLink" and row.get("targetLabel") == normalizer.LABEL
                and cached and row["runner"] == "disk cache hit", "normalizer producer is not the exact disk-cache hit")
        outputs = row.get("actualOutputs", [])
        require(isinstance(outputs, list) and all(isinstance(item, dict) for item in outputs), "malformed actual outputs")
        actual = [item for item in outputs if item.get("path") == output]
        require(len(actual) == 1, "missing or duplicate produced output digest")
        digest = actual[0].get("digest", {})
        require(isinstance(digest, dict) and digest.get("hashFunctionName") in ("SHA-256", "SHA256")
                and digest.get("hash") == artifact["sha256"]
                and str(digest.get("sizeBytes", "")) == str(artifact["logical_bytes"]), "cache output differs from proven seed")
        producer = {"target": normalizer.LABEL, "output": output, "runner": row["runner"], "digest": digest}
    require(link_count == 1 if require_link else link_count in (0, 1), "required cached normalizer link is missing")
    return {"logged_spawns": count, "cache_hits": hits, "other_spawns": misses,
            "normalizer_disk_cache_links": link_count, "producer": producer}


def inspect_phase(root, phase, artifact, mode, require_link=True):
    """Persist physical state before hashing, producer validation, or behavior execution."""
    root, phase = Path(root), Path(phase)
    observation = observe_artifact(root, artifact)
    benchmark.dump(phase / "physical-artifact-observation.json", observation)
    require(mode in MODES, "unregistered output mode")
    if mode == "minimal":
        require(not observation["present"], "minimal mode physically materialized the top-level executable")
    else:
        require(observation["present"] and observation["kind"] == "regular"
                and observation["logical_bytes"] == artifact["logical_bytes"], "toplevel executable missing or wrong file type/size")
    bep = benchmark.bep_result(phase / "bep.jsonl", [normalizer.LABEL], [normalizer.LABEL])
    require(bep["complete"] and bep["success"], "incomplete or failed normalizer BEP")
    closure = bep_artifact(phase / "bep.jsonl", artifact)
    producers = producer_evidence(phase / "execution.json", artifact, require_link)
    if mode == "toplevel":
        require(benchmark.sha(artifact_path(root, artifact)) == artifact["sha256"], "materialized bytes differ from seed")
    result = {"status": "TOPLEVEL_MATERIALIZATION_CAPABILITY_PASS", "mode": mode,
        "observation": observation, "bep": bep, "default_output": closure, "execution": producers, "qualification": "M3_HOLD",
        "performance_claim": False, "scope": "This executable only; transient writes and full-closure unnecessary bytes are unmeasured"}
    benchmark.dump(phase / "materialization-oracle.json", result)
    return result


def bep_artifact(path, artifact):
    """Validate default-output metadata without opening or resolving any output URI."""
    completed, named = [], {}
    for event in records(path):
        require(isinstance(event, dict), "malformed BEP record")
        if event.get("id", {}).get("targetCompleted", {}).get("label") == normalizer.LABEL and "completed" in event:
            completed.append(event["completed"])
        if "namedSetOfFiles" in event:
            identity = event["id"]["namedSet"]["id"]
            require(identity not in named, "duplicate named output set")
            node = event["namedSetOfFiles"]
            # Retain only edges and relevant output metadata, not the full events.
            named[identity] = (node.get("fileSets", []),
                [f for f in node.get("files", []) if PurePosixPath(f.get("name", "")).name == "normalize_cmd"])
    require(len(completed) == 1 and completed[0].get("success") is True, "normalizer completion differs")
    groups = [g for g in completed[0].get("outputGroup", []) if g.get("name") == "default"]
    require(len(groups) == 1 and not groups[0].get("incomplete"), "default output group differs")
    pending = [(item["id"], False) for item in groups[0].get("fileSets", [])]
    active, visited, output = set(), set(), None
    while pending:
        identity, leaving = pending.pop()
        if leaving:
            active.remove(identity)
            visited.add(identity)
            continue
        require(identity not in active, "cyclic named output set")
        if identity in visited:
            continue
        require(identity in named, "missing named output set")
        active.add(identity)
        pending.append((identity, True))
        edges, files = named[identity]
        pending.extend((item["id"], False) for item in edges)
        for item in files:
            require(output is None, "duplicate reachable normalizer executable")
            relative = "/".join(item.get("pathPrefix", []) + [item["name"]])
            require(relative == artifact["output"] and item.get("digest") == artifact["sha256"]
                    and str(item.get("length")) == str(artifact["logical_bytes"]), "default output metadata differs from seed")
            output = {"path": relative, "sha256": item["digest"], "logical_bytes": artifact["logical_bytes"]}
    require(output is not None, "missing reachable normalizer executable")
    return output


def run_behavior(root, artifact, environment):
    """Reuse the original input/field oracle after the physical observation has been sealed."""
    started = time.monotonic_ns()
    probe = Path(root) / "normalizer-behavior"
    probe.mkdir()
    source, outdir = probe / "switch.yaml", probe / "output"
    source.write_bytes(normalizer.INPUT)
    outdir.mkdir()
    binary = artifact_path(root, artifact)
    require(benchmark.sha(binary) == artifact["sha256"], "behavior executable differs from seed")
    argv = [str(binary), "--json", "--outdir", str(outdir), str(source)]
    try:
        ran = subprocess.run(argv, cwd=probe, env=environment, capture_output=True, timeout=30)
    except subprocess.TimeoutExpired as error:
        (probe / "stdout").write_bytes(error.stdout or b"")
        (probe / "stderr").write_bytes(error.stderr or b"")
        benchmark.dump(probe / "result.json", {"status": "FAIL", "error": "behavior timeout",
            "argv": argv, "elapsed_seconds": (time.monotonic_ns() - started) / 1e9})
        raise
    (probe / "stdout").write_bytes(ran.stdout)
    (probe / "stderr").write_bytes(ran.stderr)
    actual = normalizer.validate_output(outdir, ran.returncode)
    require(source.read_bytes() == normalizer.INPUT and benchmark.sha(binary) == artifact["sha256"],
            "behavior mutated its input or executable")
    result = {"status": "PASS", "argv": argv, "returncode": ran.returncode, "output": actual,
        "output_sha256": benchmark.sha(outdir / "switch.json"), "elapsed_seconds": (time.monotonic_ns() - started) / 1e9,
        "cost_scope": "Separate behavior execution after initial/late materialization observation", "performance_claim": False}
    benchmark.dump(probe / "result.json", result)
    return result


def cache_entries(root, readonly=False):
    root = Path(root)
    require(root.is_dir() and root.resolve() == root and not root.is_symlink(), "cache root must be canonical")
    for directory, dirs, files in os.walk(root, followlinks=False):
        dirs.sort()
        files.sort()
        if readonly:
            require(not Path(directory).stat().st_mode & 0o222, "baseline directory is writable")
        for name in dirs + files:
            path = Path(directory) / name
            before = path.lstat()
            relative = path.relative_to(root).as_posix()
            if stat.S_ISDIR(before.st_mode):
                yield {"path": relative, "kind": "directory"}
                continue
            require(stat.S_ISREG(before.st_mode), "cache contains symlink or special file: " + relative)
            if readonly:
                require(not before.st_mode & 0o222, "baseline file is writable")
            digest = benchmark.sha(path)
            after = path.stat()
            require((before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) ==
                    (after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns), "cache file changed while hashing")
            yield {"path": relative, "kind": "file", "sha256": digest, "logical_bytes": before.st_size}


def capture_cache(root, destination):
    files = logical = allocated = 0
    with Path(destination).open("x", encoding="utf-8") as stream:
        for row in cache_entries(root):
            stream.write(json.dumps(row, sort_keys=True) + "\n")
            if row["kind"] == "file":
                files += 1
                logical += row["logical_bytes"]
                allocated += (Path(root) / row["path"]).stat().st_blocks * 512
    return {"inventory_sha256": benchmark.sha(destination), "files": files, "logical_bytes": logical,
            "allocated_bytes": allocated, "allocation_scope": "st_blocks separately; not added to logical payload bytes"}


def verify_cache(root, inventory, digest, readonly=False):
    require(benchmark.sha(inventory) == digest, "cache inventory changed")
    with Path(inventory).open(encoding="utf-8") as stream:
        expected = (json.loads(line) for line in stream)
        for actual, row in itertools.zip_longest(cache_entries(root, readonly), expected):
            require(actual == row, "cache contents or membership differ from seed inventory")


def clone_cache(source, destination, inventory, digest, freeze=False):
    started = time.monotonic_ns()
    verify_cache(source, inventory, digest, readonly=not freeze)
    destination = Path(destination)
    require(destination.resolve() == destination and not destination.exists(), "cache clone destination must be canonical and unused")
    destination.mkdir(parents=True)
    logical = allocated = 0
    with Path(inventory).open(encoding="utf-8") as stream:
        for line in stream:
            row = json.loads(line)
            relative = safe_relative(row["path"])
            path = destination / relative
            require(path.parent.resolve().is_relative_to(destination), "cache clone path escapes destination")
            if row["kind"] == "directory":
                path.mkdir()
            else:
                with (Path(source) / relative).open("rb") as original, path.open("xb") as target:
                    shutil.copyfileobj(original, target, 1024 * 1024)
                path.chmod(0o444 if freeze else 0o644)
                logical += path.stat().st_size
                allocated += path.stat().st_blocks * 512
    if freeze:
        for directory, _, _ in os.walk(destination, topdown=False):
            Path(directory).chmod(0o555)
    verify_cache(destination, inventory, digest, readonly=freeze)
    return {"elapsed_seconds": (time.monotonic_ns() - started) / 1e9,
            "logical_bytes": logical, "allocated_bytes": allocated,
            "scope": "Copy and complete cache verification; charged separately from native command",
            "allocation_scope": "Destination st_blocks, not memory or unique device bytes; separate from logical bytes", "hardlinks_used": False}


def phase_command(cold_command, root, mode, phase):
    root = Path(root)
    old_root = str(Path(cold_command["create_new_directories"][0]).parent)
    def relocate(value):
        if isinstance(value, str):
            return value.replace(old_root, str(root))
        if isinstance(value, list):
            return [relocate(item) for item in value]
        if isinstance(value, dict):
            return {key: relocate(item) for key, item in value.items()}
        return value
    command = relocate(cold_command)
    for flag, value in (("remote_download_outputs", mode), ("build_event_json_file", root / phase / "bep.jsonl"),
                        ("execution_log_json_file", root / phase / "execution.json"), ("profile", root / phase / "profile.json.gz")):
        prefix = "--" + flag + "="
        require(sum(arg.startswith(prefix) for arg in command["argv"]) == 1, "cold registration flag differs: " + flag)
        command["argv"] = [prefix + str(value) if arg.startswith(prefix) else arg for arg in command["argv"]]
    return command


def validate_case(manifest, cold):
    arm, mode = manifest["arm"], manifest["mode"]
    require(arm in ARMS and mode in MODES, "unknown arm or mode")
    case = arm + "-" + mode
    root = NAMESPACE / case
    require(manifest["case"] == case and manifest["run_root"] == str(root)
            and root.resolve() == root and not root.exists() and not root.is_symlink(), "invalid or used case root")
    require(manifest["initial"] == phase_command(cold["commands"][0], root, mode, "initial"), "initial command drifted")
    late = phase_command(cold["commands"][0], root, "toplevel", "late-retrieval") if mode == "minimal" else None
    require(manifest["late_retrieval"] == late, "late retrieval command drifted")
    require(manifest["binary"] == cold["binary"] and manifest["binary_sha256"] == cold["binary_sha256"], "binary drifted")
    require(manifest["status"] == "PREPARED_NOT_EXECUTED" and manifest["qualification"] == "M3_HOLD"
            and manifest["performance_claim"] is False, "scope drifted")
    artifact_path(root, manifest["seed_artifact"])
    return root


def activation_evidence(root, arm):
    require(arm in ARMS, "unknown telemetry arm")
    events, snapshots, unsupported = [], [], []
    marker = "SkyWalker cumulative async action-payload snapshot (publication may be pending): "
    with (Path(root) / "console.log").open(errors="replace") as stream:
        for line in stream:
            if "SKYWALKER {" in line:
                events.append(json.loads(line.split("SKYWALKER ", 1)[1]))
            if marker in line:
                snapshots.append(line.split(marker, 1)[1].strip())
            if "SkyWalker cumulative unsupported registration attempts: " in line:
                unsupported.append(line.rstrip())
    counters = None
    if arm == "upstream":
        require(not events and not snapshots and not unsupported, "candidate telemetry appeared in control")
    else:
        require(events and events[0]["event"] == "request_started" and events[0]["subject"] == "target_window=1"
                and events[-1]["event"] == "request_completed" and events[-1]["subject"] == "targets=1",
                "missing traced window-one request endpoints")
        require(sum(e["event"] == "request_started" for e in events) == 1
                and sum(e["event"] == "request_completed" for e in events) == 1
                and len({e["invocation"] for e in events}) == 1
                and all(type(e["sequence"]) is int for e in events)
                and [e["sequence"] for e in events] == list(range(1, len(events) + 1)), "trace identity/sequence differs")
        for kind in ("target_admitted", "target_completed"):
            require([e["subject"] for e in events if e["event"] == kind] == [normalizer.LABEL], "target trace differs")
        require(next(i for i,e in enumerate(events) if e["event"] == "target_admitted")
                < next(i for i,e in enumerate(events) if e["event"] == "target_completed"), "completion precedes admission")
        if arm == "candidate_action_paging_zero":
            require(len(snapshots) == 1, "expected one payload snapshot")
            match = re.fullmatch(r"Snapshot\[(.*)\]", snapshots[0])
            require(match is not None, "malformed payload snapshot")
            fields = match.group(1).split(", ")
            require(all(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*=[0-9]+", f) for f in fields), "malformed payload counters")
            counters = {f.split("=")[0]: int(f.split("=")[1]) for f in fields}
            require(len(counters) == len(fields) and counters.get("encodedResidentTargetBytes") == 0
                    and counters.get("failures") == 0 and "deserializations" in counters and "evictions" in counters
                    and all(value == 0 for key,value in counters.items() if key.lower().endswith("failures")),
                    "payload target or failure counters differ")
        else:
            require(not snapshots and not unsupported, "ordinary candidate unexpectedly paged actions")
    return {"status": "PASS", "events": events, "action_payload_snapshot": counters,
        "unsupported_registration_attempts": unsupported,
        "scope": "Activation only; zero hydration/eviction permitted on cache hits, no paging-economics or coverage claim"}
