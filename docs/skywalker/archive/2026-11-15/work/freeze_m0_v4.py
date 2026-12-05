"""Freeze independently reviewed M0 v4 harness before its diagnostic run."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
source = work / 'skywalker/scripts/skywalker'
template = json.loads((source / 'm0-native-v4-preregistration-template.json').read_text())
runtime = Path('/home/jgett/skywalker-m0-tools-v4')
evidence = work / 'results/skywalker-m0/v4-harness'
runtime.mkdir(exist_ok=False)
evidence.mkdir(exist_ok=False)
names = template['required_runtime_sources'] + [
    'test_native_timing_v4.py', 'test_native_instrumentation_v4.py',
    'm0-native-v4-preregistration-template.json',
]
manifest = {}
for name in names:
    data = (source / name).read_bytes()
    (runtime / name).write_bytes(data)
    (evidence / name).write_bytes(data)
    manifest[name] = {'sha256': hashlib.sha256(data).hexdigest(), 'bytes': len(data)}
result = subprocess.run([
    '/usr/bin/python3.12', '-B', '-m', 'unittest',
    'test_native_timing_v4', 'test_native_instrumentation_v4',
], cwd=runtime, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
(evidence / 'unit-tests.log').write_bytes(result.stdout)
if result.returncode:
    raise RuntimeError(result.stdout.decode())
(evidence / 'manifest.json').write_text(json.dumps({
    'runtime': str(runtime), 'files': manifest, 'test_returncode': result.returncode,
    'binary': template['expected_capture_pins'], 'performance_run': False,
}, indent=2) + '\n')
print(result.stdout.decode())
subprocess.run(template['prepare_preflight_argv'], check=True)
shutil.copyfile('/home/jgett/m0-v4-preflight-registration.json',
                evidence / 'preflight-registration.json')
print(json.dumps({'runtime': str(runtime), 'files': len(manifest), 'registered_preflight': True}))
