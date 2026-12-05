"""Preserve an upstream heap failure after action execution; never accept a console success line."""
import hashlib
import json
from pathlib import Path
import shutil

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
registered = WORK / 'results/skywalker-m3-wide-three/f862b1ba-v4'
namespace = Path('/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v4')
root = namespace / 'upstream'
destination = registered / 'failure-capture'
assert not destination.exists()

def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def dump(path, value):
    with Path(path).open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')

index = registered / 'frozen/bundle-sha256.json'
assert sha(index) == '6f935de1f9bd42d22417bc3f153b37106a5d642082cc5b291c345bc234daa8b0'
bundle = json.loads(index.read_text())
assert all(sha(registered / 'frozen' / name) == digest for name, digest in bundle['files'].items())
result = json.loads((root / 'result.json').read_text())
assert result['status'] == 'CAPABILITY_PROBE_FAILED_OR_INCOMPLETE' and result['returncode'] == 33
assert result['inputs_unchanged'] and result['binary_unchanged'] and result['shutdown_returncode'] == 0
assert not result['timed_out'] and result['output_oracle']['status'] == 'NOT_RUN'
console = (root / 'console.log').read_text()
jvm_path = root / 'base/server/jvm.out'
jvm = jvm_path.read_text()
assert 'Build completed successfully, 15604 total actions' in console
assert 'Server terminated abruptly' in console and 'OutOfMemoryError' in jvm
assert 'Java heap space' in jvm and 'bep-local-writer' in jvm
assert (root / 'execution.json').stat().st_size == 0
assert all(not (namespace / arm).exists() for arm in ('candidate', 'candidate_action_paging_zero'))
files = [(path, Path('upstream') / path.name) for path in sorted(root.iterdir()) if path.is_file()]
files += [(path, Path('upstream/shutdown') / path.name)
          for path in sorted((root / 'shutdown').iterdir()) if path.is_file()]
files.append((jvm_path, Path('upstream/server-jvm.out')))
for suffix in ('resource-admission.json', 'registered-result.json'):
    path = registered / ('upstream-' + suffix)
    files.append((path, Path(path.name)))
destination.mkdir()
captured = {}
for path, relative in files:
    target = destination / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    digest = sha(path)
    shutil.copyfile(path, target)
    assert sha(target) == digest
    captured[str(relative)] = {'source': str(path), 'sha256': digest, 'bytes': target.stat().st_size}
shutil.copyfile(__file__, destination / 'capture_wide_f862_v4_failure.py')
dump(destination / 'assessment.json', {
    'status': 'UPSTREAM_POST_ACTION_HEAP_FAILURE_PRESERVED', 'returncode': 33,
    'observed': ['Console reports 15604 actions completed successfully',
        'Server exits abruptly before successful CLI completion',
        'jvm.out reports Java heap space and an uncaught OutOfMemoryError in bep-local-writer',
        'Execution log is empty; registered executable oracle was not run',
        'Source/binary bytes unchanged and owned shutdown returns zero'],
    'diagnosis_limit': 'The log identifies a failed allocation/thread, not the retaining owner or sole root cause of heap exhaustion.',
    'other_arms': 'NOT_RUN: no valid upstream comparison at this validation heap setting',
    'next_configuration': 'Separate matched 4096 MiB JVM-heap registration; remaining build/resource flags unchanged',
    'bundle_sha256': sha(index), 'qualification': 'M3_HOLD', 'performance_claim': False})
dump(destination / 'capture.json', {'files': captured,
    'assessment_sha256': sha(destination / 'assessment.json'), 'script_sha256': sha(__file__)})
print(json.dumps({'status': 'UPSTREAM_POST_ACTION_HEAP_FAILURE_PRESERVED', 'files': len(files),
                  'bytes': sum(row['bytes'] for row in captured.values())}))
