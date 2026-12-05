import hashlib
import json
from pathlib import Path
import subprocess
import time

root = Path(__file__).resolve().parent
output = root / "results" / "skywalker-cgroup"
output.mkdir(parents=True, exist_ok=True)
source = root / "skywalker" / "scripts" / "skywalker"
paths = [source / name for name in ("cgroup_accounting.py", "cgroup_launch.c", "test_cgroup_accounting.py")]
hashes = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths}
results = []
for label, username in (("unprivileged-recheck", "jgett"), ("privileged-owned-only", "root")):
    argv = ["wsl.exe", "-d", "Ubuntu", "-u", username, "--", "env",
            "SKYWALKER_TEST_CGROUP_PARENT=/sys/fs/cgroup/skywalker-20261114",
            "python3", "-B", "-m", "unittest", "discover", "-s",
            "/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker/scripts/skywalker",
            "-p", "test_cgroup_accounting.py", "-v"]
    begin = time.time_ns()
    run = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=60)
    log = output / (label + ".log")
    with log.open("x", encoding="utf-8") as stream:
        stream.write(run.stdout)
    results.append({"label": label, "argv": argv, "returncode": run.returncode,
                    "start_unix_ns": begin, "end_unix_ns": time.time_ns(), "log": str(log),
                    "log_sha256": hashlib.sha256(log.read_bytes()).hexdigest()})
    print(label, run.returncode, run.stdout)
with (output / "component-tests.json").open("x", encoding="utf-8") as stream:
    json.dump({"source_sha256": hashes, "runs": results,
               "privileged_orchestration": "root used only for at-birth placement into unique descendants of the task-owned delegated parent",
               "claims": "component correctness only; actual Bazel partition, overhead, remote CPU and performance remain HOLD"}, stream, indent=2)
    stream.write("\n")
