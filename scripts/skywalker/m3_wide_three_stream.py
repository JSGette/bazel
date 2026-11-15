"""Supplementary streaming equivalent of the frozen wide producer oracle.

This module does not modify or replace any registered run. Callers must preserve the
original evidence and report reassessment separately. Memory follows the largest
single spawn record plus a read chunk and one digest summary per selected binary.
"""
import json
from pathlib import Path

import benchmark


def records(path, chunk_size=1024 * 1024):
    if chunk_size <= 0:
        raise ValueError("invalid chunk size")
    # Keep the original JSONDecoder semantics, including duplicate-key handling.
    decoder, pending, eof = json.JSONDecoder(), "", False
    with Path(path).open(encoding="utf-8") as stream:
        while True:
            pending = pending.lstrip()
            if not pending and eof:
                return
            try:
                row, end = decoder.raw_decode(pending)
            except json.JSONDecodeError:
                if eof:
                    raise
                chunk = stream.read(chunk_size)
                eof = not chunk
                pending += chunk
                continue
            yield row
            pending = pending[end:]


def producer_evidence(root, binaries):
    root = Path(root)
    selected = {}
    for label, binary in binaries.items():
        relative = binary.resolve().relative_to((root / "base/execroot").resolve())
        if len(relative.parts) < 2:
            raise ValueError("executable is outside owned workspace execroot")
        selected[label] = {"output": Path(*relative.parts[1:]).as_posix(), "count": 0, "digest": None}
    count = compiles = 0
    for row in records(root / "execution.json"):
        if (not isinstance(row, dict) or row.get("exitCode", 0) != 0
                or row.get("status", "") or not isinstance(row.get("runner", ""), str)):
            raise ValueError("failed or malformed logged spawn")
        count += 1
        compiles += (row.get("mnemonic") == "GoCompilePkg" and bool(row.get("runner"))
            and "cache hit" not in row["runner"] and row.get("cacheHit", False) is False)
        for label, item in selected.items():
            if item["output"] not in row.get("listedOutputs", []):
                continue
            item["count"] += 1
            if (item["count"] != 1 or row.get("mnemonic") != "GoLink"
                    or row.get("targetLabel") != label or not row.get("runner")
                    or "cache hit" in row["runner"] or row.get("cacheHit", False) is not False):
                raise ValueError("expected one uncached target-owned GoLink: " + label)
            actual = [output for output in row.get("actualOutputs", []) if output.get("path") == item["output"]]
            if len(actual) != 1:
                raise ValueError("producer lacks exactly one output digest: " + label)
            item["digest"] = actual[0].get("digest", {})
    if not compiles:
        raise ValueError("missing uncached GoCompilePkg action evidence")
    evidence = {}
    for label, binary in binaries.items():
        item = selected[label]
        if item["count"] != 1:
            raise ValueError("expected one uncached target-owned GoLink: " + label)
        digest = item["digest"]
        if (digest.get("hashFunctionName") not in ("SHA-256", "SHA256")
                or digest.get("hash") != benchmark.sha(binary)
                or int(digest.get("sizeBytes", -1)) != binary.stat().st_size):
            raise ValueError("executable differs from recorded GoLink output: " + label)
        evidence[label] = {"output": item["output"], "uncached_link_producers": 1, "output_digest": digest}
    return {"targets": evidence, "uncached_compile_spawns": compiles, "logged_spawns": count}
