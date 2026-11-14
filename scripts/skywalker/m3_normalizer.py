"""Behavior and producer oracle for the pinned Datadog normalizer capability slice."""
import json
from pathlib import Path
import subprocess
from urllib.parse import urlparse
from urllib.request import url2pathname

import benchmark

LABEL = "//pkg/networkdevice/profile/profiledefinition/normalize_cmd:normalize_cmd"
INPUT = b'name: test-switch\ndescription: Switch profile\nsysobjectid: 1.3.6.1.4.1.9\n'
EXPECTED = {"name": "test-switch", "description": "Switch profile",
            "sysobjectid": ["1.3.6.1.4.1.9"]}


def select_executable(root, label=LABEL, basename="normalize_cmd"):
    """Resolve only the requested target's default output closure, never a global basename scan."""
    root = Path(root)
    bep = benchmark.bep_result(root / "bep.jsonl", [label], [label])
    if not bep["complete"] or not bep["success"]:
        raise ValueError("requested target lacks a complete successful reachable BEP")
    events = [json.loads(line) for line in (root / "bep.jsonl").read_text().splitlines()]
    completed = [event["completed"] for event in events
                 if event.get("id", {}).get("targetCompleted", {}).get("label") == label
                 and "completed" in event]
    if len(completed) != 1 or completed[0].get("success") is not True:
        raise ValueError("expected exactly one successful normalizer target completion")
    groups = [group for group in completed[0].get("outputGroup", []) if group.get("name") == "default"]
    if len(groups) != 1 or groups[0].get("incomplete"):
        raise ValueError("normalizer default output group missing or incomplete")
    named = {}
    for event in events:
        if "namedSetOfFiles" not in event:
            continue
        identity = event["id"]["namedSet"]["id"]
        if identity in named:
            raise ValueError("duplicate named output set")
        named[identity] = event["namedSetOfFiles"]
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
                raise ValueError("normalizer output is not a local file")
            path = Path(url2pathname(uri.path)).resolve(strict=True)
            if not path.is_relative_to((root / "base").resolve()) or not path.is_file():
                raise ValueError("normalizer output escapes owned output base")
            if path.name == basename:
                outputs.add(path)
    if len(outputs) != 1:
        raise ValueError("expected exactly one reachable normalizer executable")
    return outputs.pop()


def producer_evidence(root, binary, label=LABEL):
    root = Path(root)
    raw = (root / "execution.json").read_text()
    decoder, position, rows = json.JSONDecoder(), 0, []
    while position < len(raw):
        if raw[position].isspace():
            position += 1
            continue
        row, position = decoder.raw_decode(raw, position)
        if not isinstance(row, dict) or row.get("exitCode", 0) != 0 or row.get("status", ""):
            raise ValueError("failed or malformed logged spawn")
        rows.append(row)
    # The repository's workspace name is not necessarily _main. Resolve its owned execroot.
    relative = binary.resolve().relative_to((root / "base/execroot").resolve())
    if len(relative.parts) < 2:
        raise ValueError("normalizer is not inside an owned workspace execroot")
    output = Path(*relative.parts[1:]).as_posix()
    producers = [row for row in rows if output in row.get("listedOutputs", [])
                 and row.get("cacheHit", False) is False
                 and "cache hit" not in row.get("runner", "")]
    if (len(producers) != 1 or producers[0].get("mnemonic") != "GoLink"
            or producers[0].get("targetLabel") != label or not producers[0].get("runner")):
        raise ValueError("normalizer must have exactly one successful uncached GoLink producer")
    actual = [item for item in producers[0].get("actualOutputs", []) if item.get("path") == output]
    if len(actual) != 1:
        raise ValueError("normalizer producer lacks exactly one output digest")
    digest = actual[0].get("digest", {})
    if (digest.get("hashFunctionName") not in ("SHA-256", "SHA256")
            or digest.get("hash") != benchmark.sha(binary)
            or int(digest.get("sizeBytes", -1)) != binary.stat().st_size):
        raise ValueError("normalizer bytes differ from recorded producer output")
    compiles = sum(row.get("mnemonic") == "GoCompilePkg" and bool(row.get("runner"))
                   and "cache hit" not in row.get("runner", "")
                   and not row.get("cacheHit", False) for row in rows)
    if not compiles:
        raise ValueError("missing native GoCompilePkg action evidence")
    return {"output": output, "uncached_link_producers": len(producers),
            "output_digest": digest, "uncached_compile_spawns": compiles,
            "logged_spawns": len(rows)}


def validate_output(outdir, returncode):
    outdir = Path(outdir)
    if returncode != 0 or sorted(path.name for path in outdir.iterdir()) != ["switch.json"]:
        raise ValueError("normalizer failed or did not produce exactly switch.json")
    output = outdir / "switch.json"
    if output.is_symlink() or not output.is_file():
        raise ValueError("normalizer output must be a regular file")
    def unique_fields(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError("duplicate normalized profile field: " + key)
            result[key] = value
        return result
    actual = json.loads(output.read_text(), object_pairs_hook=unique_fields)
    if not isinstance(actual, dict) or any(actual.get(key) != value for key, value in EXPECTED.items()):
        raise ValueError("normalized profile fields differ from the registered oracle")
    return actual


def inspect(root, env):
    root = Path(root)
    binary = select_executable(root)
    producer = producer_evidence(root, binary)
    digest = benchmark.sha(binary)
    probe = root / "normalizer-behavior"
    probe.mkdir(exist_ok=False)
    source, outdir = probe / "switch.yaml", probe / "output"
    source.write_bytes(INPUT)
    outdir.mkdir()
    argv = [str(binary), "--json", "--outdir", str(outdir), str(source)]
    record = {"argv": argv, "returncode": None, "binary_sha256": digest,
              "input_sha256": benchmark.sha(source), "expected_fields": EXPECTED,
              "producer": producer, "status": "FAIL", "performance_claim": False}
    try:
        ran = subprocess.run(argv, cwd=probe, env=env, capture_output=True, timeout=30)
        (probe / "stdout").write_bytes(ran.stdout)
        (probe / "stderr").write_bytes(ran.stderr)
        record["returncode"] = ran.returncode
        record["output"] = validate_output(outdir, ran.returncode)
        if source.read_bytes() != INPUT or benchmark.sha(binary) != digest:
            raise ValueError("behavior probe mutated its input or executable")
        record["output_sha256"] = benchmark.sha(outdir / "switch.json")
        record["status"] = "PASS"
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        record["error"] = str(error)
        if isinstance(error, subprocess.TimeoutExpired):
            (probe / "stdout").write_bytes(error.stdout or b"")
            (probe / "stderr").write_bytes(error.stderr or b"")
    benchmark.dump(probe / "result.json", record)
    return record
