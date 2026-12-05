"""Execute the exact pre-registered command after the parent's explicit GO."""
import hashlib
import json
from pathlib import Path
import subprocess
import time

root = Path(__file__).resolve().parent
results = root / 'results/skywalker-cgroup'
registration_path = results / 'bazel-qualification-v1-registration.json'
registration = json.loads(registration_path.read_text())
preflight_argv = ['wsl.exe', '-d', 'Ubuntu', '-u', 'root', '--', '/usr/bin/python3.12', '-B',
                 '/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/verify_cgroup_qualification_v1.py']
preflight = subprocess.run(preflight_argv, capture_output=True, text=True, check=False)
record = {'registration_sha256': hashlib.sha256(registration_path.read_bytes()).hexdigest(),
          'authorization': 'parent explicit GO for exact registered functional qualification',
          'preflight_argv': preflight_argv, 'preflight_returncode': preflight.returncode,
          'preflight_stdout': preflight.stdout, 'preflight_stderr': preflight.stderr,
          'argv': registration['argv'], 'performance_claim': False,
          'start_unix_ns': time.time_ns()}
if preflight.returncode:
    record['workload_executed'] = False
    record['returncode'] = preflight.returncode
else:
    log = results / 'bazel-qualification-v1-client.log'
    with log.open('xb') as stream:
        completed = subprocess.run(registration['argv'], stdout=stream, stderr=subprocess.STDOUT,
                                   check=False)
    record.update(workload_executed=True, returncode=completed.returncode, log=str(log),
                  log_sha256=hashlib.sha256(log.read_bytes()).hexdigest())
record['end_unix_ns'] = time.time_ns()
with (results / 'bazel-qualification-v1-execution.json').open('x', encoding='utf-8') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
print(json.dumps(record, indent=2))
raise SystemExit(record['returncode'])
