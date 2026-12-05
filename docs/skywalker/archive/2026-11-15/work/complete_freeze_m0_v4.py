"""Add omitted test-only dependencies; retain the original failed bundle check."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
source = work / 'skywalker/scripts/skywalker'
runtime = Path('/home/jgett/skywalker-m0-tools-v4')
evidence = work / 'results/skywalker-m0/v4-harness'
template = json.loads((evidence / 'm0-native-v4-preregistration-template.json').read_text())
for path in evidence.iterdir():
    if path.name == 'unit-tests.log':
        continue
    if path.read_bytes() != (runtime / path.name).read_bytes():
        raise RuntimeError('Frozen source changed: ' + path.name)
for name in ('run_instrumentation.py', 'test_qualify_instrumentation.py'):
    data = (source / name).read_bytes()
    for directory in (runtime, evidence):
        with (directory / name).open('xb') as stream:
            stream.write(data)
result = subprocess.run(['/usr/bin/python3.12', '-B', '-m', 'unittest',
    'test_native_timing_v4', 'test_native_instrumentation_v4'],
    cwd=runtime, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
(evidence / 'unit-tests-complete-bundle.log').write_bytes(result.stdout)
print(result.stdout.decode())
if result.returncode:
    raise RuntimeError('V4 tests failed')
manifest = {path.name: {'sha256': hashlib.sha256(path.read_bytes()).hexdigest(),
                      'bytes': path.stat().st_size} for path in sorted(runtime.iterdir())}
with (evidence / 'manifest.json').open('x') as output:
    json.dump({'runtime': str(runtime), 'files': manifest, 'test_returncode': 0,
               'test_cases': 30, 'binary': template['expected_capture_pins'],
               'performance_run': False}, output, indent=2)
subprocess.run(template['prepare_preflight_argv'], check=True)
shutil.copyfile('/home/jgett/m0-v4-preflight-registration.json', evidence / 'preflight-registration.json')
