"""Pinned Datadog three-binary build/version capability oracle; never daemon coverage."""
import json
from pathlib import Path
import re
import subprocess
from urllib.parse import urlparse
from urllib.request import url2pathname

import benchmark

TARGETS = {
    "//cmd/cluster-agent:cluster-agent": "Cluster Agent",
    "//cmd/process-agent:process-agent": "Agent",
    "//cmd/trace-agent:trace-agent": "trace-agent",
}
EXPECTED = {"version": "7.86.0-localbuild", "commit": "dev",
            "serialization": "v5.0.215", "go": "go1.26.10"}
BUILD_TIMEOUT_SECONDS = 900
BEHAVIOR_TIMEOUT_SECONDS = 30
SHUTDOWN_TIMEOUT_SECONDS = 60


def select_outputs(root):
    """Resolve each exact requested target's reachable default-file-set closure."""
    root = Path(root)
    labels = list(TARGETS) + ["//skywalker_late_tools:verify"]
    bep = benchmark.bep_result(root / "bep.jsonl", labels, labels)
    if not bep["complete"] or not bep["success"]:
        raise ValueError("three targets require complete successful reachable BEP")
    events = [json.loads(line) for line in (root / "bep.jsonl").read_text().splitlines()]
    by_id = {}
    for event in events:
        identity = json.dumps(event.get("id", {}), sort_keys=True)
        if identity in by_id:
            raise ValueError("duplicate BEP event identity")
        by_id[identity] = event
    expansion = next(event for event in events
                     if event.get("id", {}).get("pattern", {}).get("pattern") == labels)
    named = {event["id"]["namedSet"]["id"]: event["namedSetOfFiles"]
             for event in events if "namedSetOfFiles" in event}
    result = {}
    for configured_id in expansion.get("children", []):
        if "targetConfigured" not in configured_id:
            continue
        label = configured_id["targetConfigured"]["label"]
        configured = by_id[json.dumps(configured_id, sort_keys=True)]
        completions = [child for child in configured.get("children", [])
                       if "targetCompleted" in child]
        if len(completions) != 1 or completions[0]["targetCompleted"].get("label") != label:
            raise ValueError("configured target completion belongs to another target")
        completed = by_id[json.dumps(completions[0], sort_keys=True)]["completed"]
        groups = [group for group in completed.get("outputGroup", [])
                  if group.get("name") == "default"]
        if len(groups) != 1 or groups[0].get("incomplete"):
            raise ValueError("default output group missing or incomplete: " + label)
        pending = [(item["id"], False) for item in groups[0].get("fileSets", [])]
        active, visited, outputs = set(), set(), set()
        while pending:
            identity, leaving = pending.pop()
            if leaving:
                active.remove(identity)
                visited.add(identity)
                continue
            if identity in active:
                raise ValueError("cyclic named output set")
            if identity in visited:
                continue
            if identity not in named:
                raise ValueError("missing named output set")
            active.add(identity)
            pending.append((identity, True))
            node = named[identity]
            pending.extend((item["id"], False) for item in node.get("fileSets", []))
            for item in node.get("files", []):
                uri = urlparse(item.get("uri", ""))
                if uri.scheme != "file" or uri.netloc or uri.query or uri.fragment:
                    raise ValueError("target output is not a local file")
                path = Path(url2pathname(uri.path)).resolve(strict=True)
                if not path.is_relative_to((root / "base").resolve()) or not path.is_file():
                    raise ValueError("target output escapes owned output base")
                if path.name == ("verified.txt" if label == "//skywalker_late_tools:verify" else label.rsplit(":", 1)[1]):
                    outputs.add(path)
        if len(outputs) != 1:
            raise ValueError("expected exactly one reachable executable: " + label)
        result[label] = outputs.pop()
    if set(result) != set(TARGETS) | {"//skywalker_late_tools:verify"} or len(set(result.values())) != len(TARGETS) + 1:
        raise ValueError("missing or aliased three-target executable outputs")
    return result


def select_executables(root):
    return {k: v for k, v in select_outputs(root).items() if k in TARGETS}


def producer_evidence(root, binaries):
    """Require one uncached, successful, exact-owner GoLink per selected executable."""
    root = Path(root)
    raw = (root / "execution.json").read_text()
    decoder, position, rows = json.JSONDecoder(), 0, []
    while position < len(raw):
        if raw[position].isspace():
            position += 1
            continue
        row, position = decoder.raw_decode(raw, position)
        if (not isinstance(row, dict) or row.get("exitCode", 0) != 0
                or row.get("status", "") or not isinstance(row.get("runner", ""), str)):
            raise ValueError("failed or malformed logged spawn")
        rows.append(row)
    compiles = sum(row.get("mnemonic") == "GoCompilePkg" and bool(row.get("runner"))
                   and "cache hit" not in row["runner"]
                   and row.get("cacheHit", False) is False for row in rows)
    if not compiles:
        raise ValueError("missing uncached GoCompilePkg action evidence")
    evidence = {}
    for label, binary in binaries.items():
        relative = binary.resolve().relative_to((root / "base/execroot").resolve())
        if len(relative.parts) < 2:
            raise ValueError("executable is outside owned workspace execroot")
        output = Path(*relative.parts[1:]).as_posix()
        producers = [row for row in rows if output in row.get("listedOutputs", [])]
        if (len(producers) != 1 or producers[0].get("mnemonic") != "GoLink"
                or producers[0].get("targetLabel") != label or not producers[0].get("runner")
                or "cache hit" in producers[0]["runner"]
                or producers[0].get("cacheHit", False) is not False):
            raise ValueError("expected one uncached target-owned GoLink: " + label)
        actual = [item for item in producers[0].get("actualOutputs", [])
                  if item.get("path") == output]
        if len(actual) != 1:
            raise ValueError("producer lacks exactly one output digest: " + label)
        digest = actual[0].get("digest", {})
        if (digest.get("hashFunctionName") not in ("SHA-256", "SHA256")
                or digest.get("hash") != benchmark.sha(binary)
                or int(digest.get("sizeBytes", -1)) != binary.stat().st_size):
            raise ValueError("executable differs from recorded GoLink output: " + label)
        evidence[label] = {"output": output, "uncached_link_producers": 1,
                           "output_digest": digest}
    late = [row for row in rows if row.get("mnemonic") == "SkyWalkerLateRunfiles"]
    if (len(late) != 1 or late[0].get("targetLabel") != "//skywalker_late_tools:verify"
            or not late[0].get("runner") or "cache hit" in late[0]["runner"]
            or late[0].get("cacheHit", False)):
        raise ValueError("Missing exactly one uncached native late-consumer action")
    marker = select_outputs(root)["//skywalker_late_tools:verify"]
    if marker.read_bytes() != b"skywalker-late-tools-v1:23\n":
        raise ValueError("Late consumer marker differs")
    output = Path(*marker.relative_to((root / "base/execroot").resolve()).parts[1:]).as_posix()
    actual = [item for item in late[0].get("actualOutputs", []) if item.get("path") == output]
    if (len(actual) != 1 or late[0].get("listedOutputs") != [output]
            or actual[0].get("digest", {}).get("hash") != benchmark.sha(marker)
            or int(actual[0]["digest"].get("sizeBytes", -1)) != marker.stat().st_size):
        raise ValueError("Native late-consumer output digest differs")
    return {"late_consumer": late[0], "targets": evidence, "uncached_compile_spawns": compiles,
            "logged_spawns": len(rows)}


def validate_version(label, returncode, stdout, stderr):
    if returncode != 0 or stderr:
        raise ValueError("version command failed or wrote unexpected stderr: " + label)
    match = re.fullmatch(re.escape(TARGETS[label]) + r" (?P<version>\S+) - Commit: "
                         r"(?P<commit>\S+) - Serialization version: (?P<serialization>\S+)"
                         r" - Go version: (?P<go>\S+)\n", stdout.decode("utf-8"))
    if match is None or match.groupdict() != EXPECTED:
        raise ValueError("version fields differ from pinned source/toolchain oracle: " + label)
    return match.groupdict()


def behavior_environment(sandbox):
    # No inherited DD_*, PACKAGE_VERSION, credentials, telemetry or configuration environment.
    sandbox = Path(sandbox)
    return {"PATH": "/usr/bin:/bin", "HOME": str(sandbox / "home"),
            "TMPDIR": str(sandbox / "tmp"), "TMP": str(sandbox / "tmp"),
            "TEMP": str(sandbox / "tmp"), "LANG": "C", "LC_ALL": "C",
            "TERM": "dumb", "NO_COLOR": "1", "GOMAXPROCS": "1", "TRACE_FX": "0",
            "DD_FX_TRACING_ENABLED": "false"}


def inspect(root, _build_environment):
    root = Path(root)
    probe = root / "wide-three-behavior"
    probe.mkdir(exist_ok=False)
    record = {"status": "FAIL", "expected_fields": EXPECTED, "targets": {},
              "performance_claim": False, "scope": "explicit version commands only",
              "not_proven": ["daemon functionality", "network functionality",
                             "global syscall or filesystem confinement"]}
    try:
        binaries = select_executables(root)
        record["producer"] = producer_evidence(root, binaries)
        digests = {label: benchmark.sha(path) for label, path in binaries.items()}
        for label, binary in binaries.items():
            owned = probe / binary.name
            sandbox = owned / "sandbox"
            for child in ("home", "tmp", "cwd"):
                (sandbox / child).mkdir(parents=True)
            before = benchmark.snapshot(sandbox)
            env = behavior_environment(sandbox)
            row = {"argv": [str(binary), "version"], "environment": env,
                   "cwd": str(sandbox / "cwd"), "binary_sha256": digests[label],
                   "returncode": None, "status": "FAIL"}
            record["targets"][label] = row
            try:
                ran = subprocess.run(row["argv"], cwd=row["cwd"], env=env,
                                     capture_output=True, timeout=BEHAVIOR_TIMEOUT_SECONDS)
                (owned / "stdout").write_bytes(ran.stdout)
                (owned / "stderr").write_bytes(ran.stderr)
                row["returncode"] = ran.returncode
                row["parsed_version"] = validate_version(label, ran.returncode, ran.stdout, ran.stderr)
                row["status"] = "PASS"
            except (OSError, ValueError, subprocess.TimeoutExpired) as error:
                row["error"] = str(error)
                if isinstance(error, subprocess.TimeoutExpired):
                    (owned / "stdout").write_bytes(error.stdout or b"")
                    (owned / "stderr").write_bytes(error.stderr or b"")
            finally:
                after = benchmark.snapshot(sandbox)
                benchmark.dump(owned / "sandbox-before.json", before)
                benchmark.dump(owned / "sandbox-after.json", after)
                row["owned_home_tmp_cwd_unchanged"] = before == after
                row["binary_unchanged"] = benchmark.sha(binary) == digests[label]
                if not row["owned_home_tmp_cwd_unchanged"] or not row["binary_unchanged"]:
                    row["status"] = "FAIL"
        record["all_executables_unchanged"] = all(
            benchmark.sha(path) == digests[label] for label, path in binaries.items())
        if (set(record["targets"]) == set(TARGETS) and record["all_executables_unchanged"]
                and all(row["status"] == "PASS" for row in record["targets"].values())):
            record["status"] = "PASS"
    except (OSError, ValueError, KeyError, TypeError) as error:
        record["error"] = str(error)
    benchmark.dump(probe / "result.json", record)
    return record
