"""Freeze corrected v4 harness independently; never modify the failed diagnostic bundle."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
source = work / 'skywalker/scripts/skywalker'
template = json.loads((source / 'm0-native-v4-preregistration-template.json').read_text())
runtime = Path('/home/jgett/skywalker-m0-tools-v4b')
evidence = work / 'results/skywalker-m0/v4b-harness'
runtime.mkdir(exist_ok=False)
evidence.mkdir(exist_ok=False)
names = template['required_runtime_sources'] + [
    'test_native_timing_v4.py', 'test_native_instrumentation_v4.py',
    'run_instrumentation.py', 'test_qualify_instrumentation.py',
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
print(result.stdout.decode())
if result.returncode:
    raise RuntimeError('Frozen v4b tests failed')
(evidence / 'manifest.json').write_text(json.dumps({
    'runtime': str(runtime), 'files': manifest, 'test_returncode': result.returncode,
    'test_cases': 34, 'binary': template['expected_capture_pins'], 'performance_run': False,
}, indent=2) + '\n')
argv = [item.replace('/skywalker-m0-tools-v4/', '/skywalker-m0-tools-v4b/')
        .replace('skywalker-m0-v4-preflight-1', 'skywalker-m0-v4-preflight-2')
        .replace('m0-v4-preflight-registration.json', 'm0-v4-preflight2-registration.json')
        for item in template['prepare_preflight_argv']]
subprocess.run(argv, check=True)
shutil.copyfile('/home/jgett/m0-v4-preflight2-registration.json', evidence / 'preflight-registration.json')
print(json.dumps({'runtime': str(runtime), 'files': len(manifest), 'registered_preflight': True}))
