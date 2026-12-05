"""Preserve both v3 failures and explicitly retire the unrun third registration."""
import hashlib
import json
from pathlib import Path
import shutil

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
source = Path('/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v3')
registered = WORK / 'results/skywalker-m3-wide-three/f862b1ba-v3'
destination = registered / 'failure-capture'
assert not destination.exists()

def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def dump(path, value):
    with Path(path).open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')

bundle_path = registered / 'frozen/bundle-sha256.json'
assert sha(bundle_path) == 'bf977941ce6e49766ff1ce9c66904a78ce08e9dd4b85b799e0666cdd83a267d7'
bundle = json.loads(bundle_path.read_text())
assert all(sha(registered / 'frozen' / name) == digest for name, digest in bundle['files'].items())
assert not (source / 'candidate_action_paging_zero').exists()
results = {}
files = []
for arm in ('candidate', 'upstream'):
    root = source / arm
    result = json.loads((root / 'result.json').read_text())
    assert result['status'] == 'CAPABILITY_PROBE_FAILED_OR_INCOMPLETE' and result['returncode'] == 1
    assert result['shutdown_returncode'] == 0 and result['inputs_unchanged'] and result['binary_unchanged']
    console = (root / 'console.log').read_text()
    if arm == 'candidate':
        assert 'undefined reference' in console and 'AC_C_INLINE:inline_resolver' in console
    else:
        assert 'TLS handshake timeout' in console and 'go.etcd.io/bbolt@v1.5.0' in console
    results[arm] = {'status': result['status'], 'returncode': result['returncode'],
                    'inputs_unchanged': True, 'binary_unchanged': True, 'shutdown_returncode': 0}
    for path in sorted(root.iterdir()):
        if path.is_file():
            files.append((path, Path(arm) / path.name))
    for path in sorted((root / 'shutdown').iterdir()):
        if path.is_file():
            files.append((path, Path(arm) / 'shutdown' / path.name))
    for suffix in ('resource-admission.json', 'registered-result.json'):
        path = registered / (arm + '-' + suffix)
        files.append((path, Path(arm) / path.name))
destination.mkdir()
captured = {}
for path, relative in files:
    output = destination / relative
    output.parent.mkdir(parents=True, exist_ok=True)
    digest = sha(path)
    shutil.copyfile(path, output)
    assert sha(output) == digest
    captured[str(relative)] = {'source': str(path), 'sha256': digest, 'bytes': output.stat().st_size}
shutil.copyfile(__file__, destination / 'capture_wide_f862_v3_failures.py')
dump(destination / 'assessment.json', {
    'status': 'FAILED_CAPABILITY_RUNS_PRESERVED', 'results': results,
    'candidate_failure': 'C++ runtime symbols missing while linking exec-config inline_resolver',
    'upstream_failure': 'TLS handshake timeout fetching go.etcd.io/bbolt@v1.5.0; linking not reached',
    'differential_diagnosis': 'INCONCLUSIVE: upstream did not reach the candidate failure',
    'configuration_evidence': 'Pinned Datadog .bazelrc line77 supplies --host_linkopt=-lstdc++, omitted by this rc-disabled registration',
    'candidate_action_paging_zero': 'NOT_RUN: retire this configuration after discovering its omitted platform flag',
    'next_configuration': 'Separate v4 registration with matched host_linkopt; no source/toolchain edits',
    'bundle_sha256': sha(bundle_path), 'performance_claim': False, 'qualification': 'M3_HOLD'})
dump(destination / 'capture.json', {'files': captured,
    'assessment_sha256': sha(destination / 'assessment.json'), 'script_sha256': sha(__file__)})
print(json.dumps({'status': 'FAILED_CAPABILITY_RUNS_PRESERVED', 'files': len(files),
                  'bytes': sum(row['bytes'] for row in captured.values())}))
