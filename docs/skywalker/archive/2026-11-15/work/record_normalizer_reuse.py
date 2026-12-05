"""Record completed immutable normalizer reuse cases without promoting M3 completion."""
from copy import deepcopy
import json
import os
from pathlib import Path
import sys
import tempfile
import update_invocation_status as proof

name, = sys.argv[1:]
assert '/' not in name and '\\' not in name and '..' not in name
evidence = proof.WORK / 'results/skywalker-m3-normalizer-reuse' / name
manifest = proof.read_json(evidence / 'frozen/registration.json')
bundle = proof.read_json(evidence / 'frozen/bundle-sha256.json')
for relative, digest in bundle['files'].items():
    assert proof.digest(proof.child(evidence / 'frozen', relative)) == digest
rows = []
for case in manifest['cases']:
    directory = evidence / (case + '-capture')
    if not directory.exists():
        continue
    index = proof.read_json(directory / 'capture.json')
    assert proof.digest(directory / 'assessment.json') == index['assessment_sha256']
    for relative, pin in index['files'].items():
        path = proof.child(directory, relative)
        assert path.stat().st_size == pin['bytes'] and proof.digest(path) == pin['sha256']
    result = proof.read_json(directory / 'assessment.json')
    assert result['case'] == case and not result['performance_claim']
    assert result['frozen_bundle_sha256'] == proof.digest(evidence / 'frozen/bundle-sha256.json')
    assert proof.read_json(directory / 'registration/registration.json') == manifest
    rows.append({'case': case, 'state': result['state'], 'arm': result['arm'], 'mode': result['mode'],
        'status': result['status'], 'artifact': result['artifact'],
        'physical_observations': result['physical_observations'],
        'phase_actions': {phase: row['actions'] for phase, row in result['replayed_phases'].items()},
        'pager_snapshots': {phase: row['activation']['action_payload_snapshot']
                            for phase, row in result['replayed_phases'].items()},
        'daemon_identities': result['daemon_identities'],
        'assessment': proof.link(directory / 'assessment.json'),
        'assessment_sha256': proof.digest(directory / 'assessment.json'),
        'capture': proof.link(directory / 'capture.json'), 'capture_sha256': proof.digest(directory / 'capture.json')})
assert rows
passed = sum(row['status'] == 'NORMALIZER_REUSE_CAPABILITY_PASS' for row in rows)
complete = len(rows) == len(manifest['cases']) == 12 and passed == 12
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
entry = {'status': 'FINITE_REUSE_MATRIX_PASS' if complete else 'PARTIAL_REUSE_EVIDENCE',
    'registration': proof.link(evidence / 'frozen/registration.json'),
    'registration_sha256': proof.digest(evidence / 'frozen/registration.json'),
    'bundle_sha256': proof.digest(evidence / 'frozen/bundle-sha256.json'),
    'candidate': manifest['candidate'], 'cases': rows, 'passed_cases': passed, 'required_cases': 12,
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': [
        'One capability run per cell, not a statistical performance comparison.',
        'Resident no-op and new-daemon action/output reuse only; semantic graph persistence is not proved.',
        'Minimal absence is observed for the top-level executable before retrieval; all-closure/transient unnecessary bytes remain unmeasured.',
        'Preparation/seed copy, startup, capture, retrieval, behavior and shutdown are charged separately within each lifecycle; exclusive durable-publication timing and complete CPU/heap attribution remain unqualified.',
        'Source edits, shared-dependency edits, fresh newcomer attachment, recursive/exclusion parity and wider workload identity closure remain open.',
        'This evidence uses the separately pinned candidate executable and does not transfer to later source-only checkpoints.',
    ]}
status['post_checkpoint_prototypes']['normalizer_resident_restart_reuse'] = entry
status['latest_evidence']['normalizer_resident_restart_reuse'] = entry['registration']
assert all(value == status[key] for key, value in protected.items()
           if key not in ('post_checkpoint_prototypes', 'latest_evidence'))
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'passed': passed, 'required': 12, 'qualification': 'M3_HOLD'}))
