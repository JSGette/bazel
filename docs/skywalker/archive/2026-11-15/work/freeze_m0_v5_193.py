"""Freeze wire2 measurement tools and register only a separate diagnostic preflight."""
from pathlib import Path
import argparse
import hashlib
import json
import shutil
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--generation', type=int, choices=(1, 2), default=1)
args = parser.parse_args()
generation = args.generation
snapshot_name = 'paging194' if generation == 1 else 'paging195'
tag = 'v5-193' if generation == 1 else 'v5-193b'
test_cases = 78 if generation == 1 else 80
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
source = Path('/mnt/skywalker-20261113/candidate-source/scripts/skywalker')
snapshot = work / 'build-snapshots' / snapshot_name / 'candidate-snapshot.json'
manifest = json.loads(snapshot.read_text())
template = json.loads((source / 'm0-native-v5-preregistration-template.json').read_text())
runtime = Path('/home/jgett/skywalker-m0-tools-' + tag)
evidence = work / 'results/skywalker-m0' / (tag + '-harness')
binary_record = work / 'results/skywalker-paging/paging193-binary.json'
binary = json.loads(binary_record.read_text())
registration = Path('/home/jgett/m0-' + tag + '-preflight-registration.json')
run_root = Path('/home/jgett/skywalker-m0-v5-193-preflight-' + str(generation))


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


assert binary['snapshot'] == 'paging193' and sha(binary['binary']) == binary['binary_sha256']
for name in ('build_log', 'commit_proof', 'source_verification'):
    assert sha(binary[name]) == binary[name + '_sha256']
names = list(dict.fromkeys(template['required_runtime_sources'] + [
    'test_native_timing_v4.py', 'test_native_timing_v5.py',
    'test_native_instrumentation_v4.py', 'test_native_instrumentation_v5.py',
    'run_instrumentation.py', 'test_qualify_instrumentation.py',
    'm0-native-v5-preregistration-template.json']))
for name in names:
    relative = 'scripts/skywalker/' + name
    assert sha(source / name) == manifest['files'][relative], relative
assert not registration.exists() and not run_root.exists()
runtime.mkdir(exist_ok=False)
evidence.mkdir(exist_ok=False)
files = {}
for name in names:
    data = (source / name).read_bytes()
    (runtime / name).write_bytes(data)
    (evidence / name).write_bytes(data)
    files[name] = {'sha256': hashlib.sha256(data).hexdigest(), 'bytes': len(data)}
result = subprocess.run(['/usr/bin/python3.12', '-B', '-m', 'unittest',
    'test_native_instrumentation_v5', 'test_native_instrumentation_v4',
    'test_native_timing_v5', 'test_qualify_instrumentation'], cwd=runtime,
    stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
(evidence / 'unit-tests.log').write_bytes(result.stdout)
assert result.returncode == 0, result.stdout.decode()
assert ('Ran %d tests' % test_cases).encode() in result.stdout
for name in names:
    assert sha(runtime / name) == files[name]['sha256']
    (runtime / name).chmod(0o444)
runtime.chmod(0o555)
shutil.copyfile(binary_record, evidence / 'native-binary.json')
argv = [value.replace('/home/jgett/skywalker-m0-tools-v5/', str(runtime) + '/')
        .replace('<IMMUTABLE_WIRE2_VALIDATION_BINARY>', binary['binary'])
        .replace('/home/jgett/m0-v5-preflight-registration.json', str(registration))
        .replace('/home/jgett/skywalker-m0-v5-preflight-1', str(run_root))
        for value in template['prepare_preflight_argv']]
prepared = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
(evidence / 'prepare.log').write_bytes(prepared.stdout)
assert prepared.returncode == 0, prepared.stdout.decode()
shutil.copyfile(registration, evidence / 'preflight-registration.json')
record = {
    'status': 'FROZEN_REGISTERED_NOT_EXECUTED', 'runtime': str(runtime), 'files': files,
    'harness_snapshot': snapshot_name, 'harness_manifest_sha256': sha(snapshot),
    'harness_source_committed': False, 'native_binary_snapshot': 'paging193',
    'native_binary_revision': binary['revision'], 'native_binary_sha256': binary['binary_sha256'],
    'binary_record_sha256': sha(binary_record), 'test_cases': test_cases,
    'unit_tests_sha256': sha(evidence / 'unit-tests.log'), 'prepare_argv': argv,
    'registration': str(registration), 'registration_sha256': sha(registration),
    'run_root': str(run_root), 'performance_run': False, 'qualification': 'M0_M3_HOLD',
}
with (evidence / 'manifest.json').open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
print(json.dumps({'status': record['status'], 'runtime': str(runtime),
                  'test_cases': test_cases, 'registration': str(registration)}))
