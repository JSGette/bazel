"""Verify the three captured cold normalizer outputs without advancing source or milestone claims."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import capture_normalizer_f862_v3 as capture
import update_invocation_status as proof

base = proof.WORK / 'results/skywalker-m3-normalizer/f862b1ba-v3'
output = base / 'three-arm-output-equality.json'
assert not output.exists()
rows = []
for arm in capture.ARMS:
    directory = base / (arm + '-capture')
    index = json.loads((directory / 'capture.json').read_text())
    assert proof.digest(directory / 'assessment.json') == index['assessment_sha256']
    expected = set(index['files']) | {'assessment.json', 'capture.json'}
    assert {p.relative_to(directory).as_posix() for p in directory.rglob('*') if p.is_file()} == expected
    for relative, details in index['files'].items():
        path = proof.child(directory, relative)
        assert proof.digest(path) == details['sha256'] and path.stat().st_size == details['bytes']
    result = json.loads((directory / 'assessment.json').read_text())
    oracle = result['output_oracle']
    assert result['arm'] == arm and result['status'] == 'REGISTERED_CAPABILITY_PASS'
    assert result['returncode'] == result['shutdown_returncode'] == 0
    assert result['inputs_unchanged'] and result['binary_unchanged']
    assert result['frozen_bundle_sha256'] == capture.BUNDLE_SHA
    assert result['activation']['status'] == oracle['status'] == 'PASS'
    assert result['artifact']['file'] == 'executables/normalize_cmd'
    assert result['artifact']['sha256'] == oracle['binary_sha256'] == 'a4e26fb81ac494ebb4a407809b8450510d4379613d19e9ad92485a4bbd963fd0'
    assert result['artifact']['bytes'] == 3428536
    assert oracle['output_sha256'] == '00b6ab1a94bac803f0fb632e3b1d5cdf6ffc613985b32886b558db55eedd056f'
    assert oracle['input_sha256'] == '881d1e091ee7f133e516c0a55a6427218fc3c583b69f805bf03c3d498fa95309'
    assert oracle['producer']['uncached_link_producers'] == 1
    assert oracle['producer']['uncached_compile_spawns'] > 0
    assert index['files']['executables/normalize_cmd']['sha256'] == result['artifact']['sha256']
    assert index['files']['executables/normalize_cmd']['bytes'] == result['artifact']['bytes']
    rows.append({'arm': arm, 'capture': proof.link(directory / 'capture.json'),
        'capture_sha256': proof.digest(directory / 'capture.json'),
        'assessment_sha256': index['assessment_sha256'], 'artifact': result['artifact'],
        'output_sha256': oracle['output_sha256'], 'producer': oracle['producer'],
        'activation': result['activation']})
record = {
    'status': 'THREE_REGISTERED_COLD_ARMS_PASS_WITH_EXACT_OUTPUTS', 'arms': rows,
    'validation_revision': 'f862b1ba782f48a734f89d849104ee4006335ae5',
    'frozen_bundle_sha256': capture.BUNDLE_SHA, 'recorder_sha256': proof.digest(Path(__file__)),
    'scope': 'One pinned application-cold normalizer workload: executable and full behavior JSON are byte-identical across upstream, SkyWalker, and zero-resident action paging.',
    'performance_claim': False, 'qualification': 'M3_HOLD',
    'not_proven': ['Full semantic identity and observation coverage', 'Native graph restart or newcomer reuse',
        'Zero unnecessary materialization over the full output closure', 'Storage/CPU/memory economics',
        'Current source validation', 'Packaged binary advancement', 'Any M0-M3 completion'],
}
with output.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['post_checkpoint_prototypes']['cold_normalizer_f862_v3'] = {
    'status': record['status'], 'record': proof.link(output), 'record_sha256': proof.digest(output),
    'validation_revision': record['validation_revision'], 'scope': record['scope'],
    'qualification': 'M3_HOLD', 'performance_claim': False, 'not_proven': record['not_proven'],
}
for name, value in protected.items():
    if name != 'post_checkpoint_prototypes':
        assert status[name] == value
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'record': str(output), 'status': record['status'], 'milestones_complete': False}))
