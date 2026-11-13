"""Run a registered real-workload capability probe, never an M3 qualification claim."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import time
from urllib.parse import unquote, urlparse

import benchmark
import workload_commands


def executable_oracle(name, root, env):
    if name != "rules_go_pure":
        return {"status": "NOT_IMPLEMENTED", "reason": "build success alone is insufficient"}
    outputs = set()
    for line in (root / "bep.jsonl").read_text().splitlines():
        for file in json.loads(line).get("namedSetOfFiles", {}).get("files", []):
            uri = file.get("uri", "")
            if uri.startswith("file://"):
                path = Path(unquote(urlparse(uri).path))
                if path.name == "hello" and path.is_file():
                    outputs.add(path)
    if len(outputs) != 1:
        return {"status": "FAIL", "reason": "expected exactly one Go hello executable"}
    binary = outputs.pop()
    ran = subprocess.run([str(binary)], env=env, capture_output=True, timeout=30)
    return {"path": str(binary), "sha256": benchmark.sha(binary),
            "returncode": ran.returncode, "stdout": ran.stdout.decode(), "stderr": ran.stderr.decode(),
            "status": "PASS" if ran.returncode == 0 and ran.stdout == b"Hello, world!\n" else "FAIL"}


def run(manifest, name):
    lifecycle_start = time.monotonic_ns()
    command = next(c for c in manifest["commands"] if c["name"] == name)
    if benchmark.sha(manifest["binary"]) != manifest["binary_sha256"]:
        raise ValueError("binary differs from registration")
    workload_commands.verify_snapshot({
        "snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    root = Path(command["create_new_directories"][0]).parent
    root.mkdir(parents=True, exist_ok=False)
    for directory in command["create_new_directories"]:
        Path(directory).mkdir()
    before = benchmark.snapshot(command["cwd"])
    env = {key: os.environ[key] for key in benchmark.SAFE_ENV if key in os.environ}
    env.update(command["environment"])
    benchmark.dump(root / "manifest.json", {
        "registered": command, "binary_sha256": manifest["binary_sha256"],
        "environment": env, "performance_claim": False,
        "not_proven": ["native graph eviction", "100% semantic persistence coverage", "M3 qualification"]})
    benchmark.dump(root / "sources-before.json", before)
    result = {"status": "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE", "returncode": None,
              "output_oracle": {"status": "NOT_RUN"}}
    try:
        result.update(benchmark.execute(command["argv"], command["cwd"], env, root, 900,
                                        str(root / "base"), 0.5))
        targets = command["argv"][command["argv"].index("--") + 1:]
        # These registered probes use explicit labels, which supply an independent label oracle.
        result["bep"] = benchmark.bep_result(root / "bep.jsonl", targets, targets)
        if result["returncode"] == 0:
            result["output_oracle"] = executable_oracle(name, root, env)
    except Exception as error:
        result["probe_error"] = str(error)
    finally:
        shutdown = root / "shutdown"
        shutdown.mkdir()
        stopped = benchmark.execute(command["shutdown_argv"], command["cwd"], env, shutdown, 60,
                                    str(root / "base"), 0.5)
        benchmark.dump(shutdown / "result.json", stopped)
        after = benchmark.snapshot(command["cwd"])
        benchmark.dump(root / "sources-after.json", after)
        result["inputs_unchanged"] = before == after
        result["binary_unchanged"] = benchmark.sha(manifest["binary"]) == manifest["binary_sha256"]
        if (result["returncode"] == 0 and result.get("bep", {}).get("complete")
                and result["bep"]["success"] and result["inputs_unchanged"]
                and result["binary_unchanged"] and result["output_oracle"]["status"] == "PASS"
                and stopped["returncode"] == 0):
            result["status"] = "CAPABILITY_PROBE_PASS"
        result["lifecycle_seconds"] = (time.monotonic_ns() - lifecycle_start) / 1e9
        result["performance_claim"] = False
        benchmark.dump(root / "result.json", result)
        print(json.dumps({"status": result["status"], "returncode": result["returncode"],
                          "evidence": str(root)}))
    return result["status"] == "CAPABILITY_PROBE_PASS"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("name", choices=workload_commands.SPECS)
    args = parser.parse_args()
    return 0 if run(json.loads(args.manifest.read_text()), args.name) else 1


if __name__ == "__main__":
    raise SystemExit(main())
