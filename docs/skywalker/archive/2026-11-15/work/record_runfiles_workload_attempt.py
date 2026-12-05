"""Append a captured cgo runfiles attempt, including failures, without changing qualification."""
from copy import deepcopy
import json
import os
from pathlib import Path
import sys
import tempfile
import update_invocation_status as proof

name, note = sys.argv[1:]
assert '/' not in name and '\\' not in name and '..' not in name
folder = proof.WORK / 'results/skywalker-m3-tests' / name / 'capture'
index = proof.read_json(folder / 'capture.json')
assert proof.digest(folder / 'assessment.json') == index['assessment_sha256']
for relative, pin in index['files'].items():
    path = proof.child(folder, relative)
    assert path.stat().st_size == pin['bytes'] and proof.digest(path) == pin['sha256']
assessment = proof.read_json(folder / 'assessment.json')
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
entry = status['post_checkpoint_prototypes'].setdefault('finite_runfiles_cgo_attempts', {
    'attempts': [], 'qualification': 'M3_HOLD', 'performance_claim': False})
assert not any(row['name'] == name for row in entry['attempts'])
entry['attempts'].append({'name': name, 'status': assessment['status'],
    'source_revision': assessment['binary_revision'], 'binary_sha256': assessment['binary_sha256'],
    'assessment': proof.link(folder / 'assessment.json'),
    'assessment_sha256': proof.digest(folder / 'assessment.json'),
    'capture': proof.link(folder / 'capture.json'), 'capture_sha256': proof.digest(folder / 'capture.json'),
    'errors': assessment['errors'], 'note': note})
entry['latest_attempt'] = name
assert all(value == status[key] for key, value in protected.items() if key != 'post_checkpoint_prototypes')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'attempt': name, 'status': assessment['status'], 'qualification': 'M3_HOLD'}))
