"""Run a registered real-workload capability probe, never an M3 qualification claim."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import time

import benchmark
import m3_normalizer
import m3_wide_three
import workload_commands
import workload_cache


def build_timeout(manifest):
    timeout = manifest.get("build_timeout_seconds", 900)
    if type(timeout) is not int or not 1 <= timeout <= 3600:
        raise ValueError("build timeout must be a registered integer between 1 and 3600 seconds")
    if "build_timeout_seconds" in manifest:
        protocol = manifest.get("capability_protocol", {}).get("resource_envelope", {})
        if protocol.get("build_timeout_seconds") != timeout:
            raise ValueError("build timeout differs from capability protocol")
    return timeout


def executable_oracle(name, root, env):
    if name == "datadog_normalizer":
        return m3_normalizer.inspect(root, env)
    if name == "datadog_wide_three":
        return m3_wide_three.inspect(root, env)
    if name != "rules_go_pure":
        return {"status": "NOT_IMPLEMENTED", "reason": "build success alone is insufficient"}
    label = "//tests/core/go_binary:hello"
    binary = m3_normalizer.select_executable(root, label, "hello")
    producer = m3_normalizer.producer_evidence(root, binary, label)
    digest = benchmark.sha(binary)
    ran = subprocess.run([str(binary)], env=env, capture_output=True, timeout=30)
    return {"path": str(binary), "sha256": digest, "producer": producer,
            "returncode": ran.returncode, "stdout": ran.stdout.decode(), "stderr": ran.stderr.decode(),
            "status": "PASS" if (ran.returncode == 0 and ran.stdout == b"Hello, world!\n"
                                 and benchmark.sha(binary) == digest) else "FAIL"}


def run(manifest, name):
    lifecycle_start = time.monotonic_ns()
    if manifest.get("status") != "PREPARED_NOT_EXECUTED":
        raise ValueError("capability run requires an unexecuted prepared registration")
    if name not in ("rules_go_pure", "datadog_normalizer", "datadog_wide_three"):
        raise ValueError("workload has no registered executable behavior oracle")
    commands = [c for c in manifest["commands"] if c["name"] == name]
    if len(commands) != 1:
        raise ValueError("expected exactly one registered workload command")
    command = commands[0]
    timeout = build_timeout(manifest)
    if command.get("executed") is not False:
        raise ValueError("workload command is not registered as unexecuted")
    contract = json.loads((Path(__file__).resolve().parents[2] /
                           "docs/skywalker/benchmark-contract.json").read_text())
    pin = contract["workloads"][workload_commands.SPECS[name][1]]
    if command["source_revision"] != pin["revision"] or command["git_tree"] != pin["git_tree"]:
        raise ValueError("source differs from frozen contract")
    targets = command["argv"][command["argv"].index("--") + 1:]
    if targets != workload_commands.SPECS[name][2]:
        raise ValueError("target list differs from registered workload oracle")
    if benchmark.sha(manifest["binary"]) != manifest["binary_sha256"]:
        raise ValueError("binary differs from registration")
    if command["argv"][0] != manifest["binary"] or command["shutdown_argv"][0] != manifest["binary"]:
        raise ValueError("registered command binary differs from manifest")
    workload_commands.verify_snapshot({
        "snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    root = Path(command["create_new_directories"][0]).resolve().parent
    if any(Path(path).resolve().parent != root for path in command["create_new_directories"]):
        raise ValueError("cache/temp directories escape owned run root")
    for key in ("argv", "shutdown_argv"):
        bases = [arg for arg in command[key] if arg.startswith("--output_base=")]
        if bases != ["--output_base=" + str(root / "base")]:
            raise ValueError("command output base differs from owned root")
    shared_cache_verification = workload_cache.validate_registration(manifest, command, root)
    root.mkdir(parents=True, exist_ok=False)
    for directory in command["create_new_directories"]:
        Path(directory).mkdir()
    before = benchmark.snapshot(command["cwd"])
    env = {key: os.environ[key] for key in benchmark.SAFE_ENV if key in os.environ}
    env.update(command["environment"])
    benchmark.dump(root / "manifest.json", {
        "prepared": manifest, "registered": command, "binary_sha256": manifest["binary_sha256"],
        "runner_sha256": benchmark.sha(__file__),
        "normalizer_oracle_sha256": benchmark.sha(m3_normalizer.__file__),
        "wide_three_oracle_sha256": benchmark.sha(m3_wide_three.__file__),
        "benchmark_sha256": benchmark.sha(benchmark.__file__),
        "snapshot_verifier_sha256": benchmark.sha(workload_commands.__file__),
        "cache_verifier_sha256": benchmark.sha(workload_cache.__file__),
        "shared_cache_verification": shared_cache_verification,
        "build_timeout_seconds": timeout,
        "environment": env, "performance_claim": False,
        "not_proven": ["native graph eviction", "100% semantic persistence coverage", "M3 qualification"]})
    benchmark.dump(root / "sources-before.json", before)
    result = {"status": "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE", "returncode": None,
              "output_oracle": {"status": "NOT_RUN"}}
    try:
        result.update(benchmark.execute(command["argv"], command["cwd"], env, root, timeout,
                                        str(root / "base"), 0.5))
        # These registered probes use explicit labels, which supply an independent label oracle.
        result["bep"] = benchmark.bep_result(root / "bep.jsonl", targets, targets)
        if (result["returncode"] == 0 and result["bep"]["complete"]
                and result["bep"]["success"]):
            result["output_oracle"] = executable_oracle(name, root, env)
    except Exception as error:
        result["probe_error"] = str(error)
    finally:
        shutdown = root / "shutdown"
        shutdown.mkdir()
        try:
            if benchmark.sha(manifest["binary"]) != manifest["binary_sha256"]:
                stopped = {"returncode": None, "error": "refused shutdown with changed Bazel executable"}
            else:
                stopped = benchmark.execute(command["shutdown_argv"], command["cwd"], env, shutdown, 60,
                                            str(root / "base"), 0.5)
        except Exception as error:
            stopped = {"returncode": None, "error": "shutdown failed: " + str(error)}
        benchmark.dump(shutdown / "result.json", stopped)
        try:
            after = benchmark.snapshot(command["cwd"])
            benchmark.dump(root / "sources-after.json", after)
            result["inputs_unchanged"] = before == after
        except Exception as error:
            result["inputs_unchanged"] = False
            result["source_snapshot_error"] = str(error)
        try:
            result["binary_unchanged"] = benchmark.sha(manifest["binary"]) == manifest["binary_sha256"]
        except OSError as error:
            result["binary_unchanged"] = False
            result["binary_verification_error"] = str(error)
        if manifest.get("shared_repository_caches"):
            try:
                result["shared_repository_caches_after"] = {
                    name: workload_cache.capture(record["identity"]["path"],
                                                  root / (name + "-after.jsonl"))
                    for name, record in manifest["shared_repository_caches"].items()}
                result["shared_repository_cache_capture_complete"] = True
            except Exception as error:
                result["shared_repository_cache_capture_complete"] = False
                result["shared_repository_cache_error"] = str(error)
        if (result["returncode"] == 0 and result.get("bep", {}).get("complete")
                and result["bep"]["success"] and result["inputs_unchanged"]
                and result["binary_unchanged"] and result["output_oracle"]["status"] == "PASS"
                and result.get("shared_repository_cache_capture_complete", True)
                and stopped["returncode"] == 0):
            result["status"] = "CAPABILITY_PROBE_PASS"
        result["lifecycle_seconds"] = (time.monotonic_ns() - lifecycle_start) / 1e9
        result["performance_claim"] = False
        result["qualification"] = "M3_HOLD"
        result["shutdown_returncode"] = stopped["returncode"]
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
