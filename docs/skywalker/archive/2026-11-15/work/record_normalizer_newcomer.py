"""Record sealed first-build cache attachment cases without promoting M3."""
from copy import deepcopy
import argparse
import json
import os
from pathlib import Path
import sys
import tempfile
import update_invocation_status as proof
import run_normalizer_newcomer_capacity_v2 as recovery

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('name')
parser.add_argument('--capacity-v2', action='store_true',
                    help='Attach the separate completed one-cell recovery, preserving original v1 partial status')
args = parser.parse_args()
name = args.name
proof.require(__debug__, 'Status recording requires ordinary Python, without -O')
assert sys.platform == 'linux', 'Linux matrix-helper paths required'
assert '/' not in name and '\\' not in name and '..' not in name
evidence = proof.WORK / 'results/skywalker-m3-normalizer-newcomer' / name
frozen = evidence / 'frozen'
manifest = proof.read_json(frozen / 'registration.json')
bundle_sha = proof.digest(frozen / 'bundle-sha256.json')
matrix_path = evidence / 'matrix-from-0.json'
matrix = proof.read_json(matrix_path)
matrix_sha = proof.digest(matrix_path)
assert matrix['cases'] == manifest['cases'] and matrix['bundle_sha256'] == bundle_sha
assert matrix['registration_sha256'] == proof.digest(frozen / 'registration.json')
for pin in matrix['helpers'].values():
    assert proof.digest(Path(pin['path'])) == pin['sha256']
for relative, digest in proof.read_json(frozen / 'bundle-sha256.json')['files'].items():
    assert proof.digest(proof.child(frozen, relative)) == digest
rows = []
for case in manifest['cases']:
    directory = evidence / (case + '-capture')
    if not directory.exists():
        continue
    index = proof.read_json(directory / 'capture.json')
    assessment = directory / 'assessment.json'
    assert proof.digest(assessment) == index['assessment_sha256']
    for relative, pin in index['files'].items():
        path = proof.child(directory, relative)
        assert path.stat().st_size == pin['bytes'] and proof.digest(path) == pin['sha256']
    for helper in ('capture_normalizer_newcomer.py', 'capture_normalizer_f862_v3.py'):
        assert index['files'][helper]['sha256'] == matrix['helpers'][helper]['sha256']
    result = proof.read_json(assessment)
    assert result['case'] == case and result['performance_claim'] is False
    assert result['frozen_bundle_sha256'] == bundle_sha
    assert proof.read_json(directory / 'registration/registration.json') == manifest
    command_path = evidence / (case + '-command.json')
    command = proof.read_json(command_path)
    assert command['case'] == case
    assert command['matrix_registration_sha256'] == matrix_sha
    if result['status'] == 'NORMALIZER_NEWCOMER_CAPABILITY_PASS':
        assert command['runner_returncode'] == command['capture_returncode'] == 0
        assert result['artifacts']['newcomer']['sha256'] == 'a4e26fb81ac494ebb4a407809b8450510d4379613d19e9ad92485a4bbd963fd0'
    rows.append({
        'case': case, 'arm': result['arm'], 'mode': result['mode'], 'status': result['status'],
        'artifacts': result['artifacts'], 'attachment': result['attachment'],
        'physical_observations': result['physical_observations'],
        'phase_actions': {phase: row['actions'] for phase, row in result['replayed_phases'].items()},
        'daemon_identities': result['daemon_identities'],
        'assessment': proof.link(assessment), 'assessment_sha256': proof.digest(assessment),
        'capture': proof.link(directory / 'capture.json'),
        'capture_sha256': proof.digest(directory / 'capture.json'),
        'command': proof.link(command_path), 'command_sha256': proof.digest(command_path),
    })
    observer_path = evidence / (case + '-diagnostic-observer.json')
    if observer_path.exists():
        observer = proof.read_json(observer_path)
        assert observer['case'] == case and observer['performance_claim'] is False
        assert observer['daemon_identity'] == result['daemon_identities'][observer['phase']]
        assert proof.digest(proof.child(evidence, observer['artifact'])) == observer['artifact_sha256']
        rows[-1]['additional_observer'] = {
            'record': proof.link(observer_path), 'sha256': proof.digest(observer_path),
            'scope': observer['scope']}
assert rows
passed = sum(row['status'] == 'NORMALIZER_NEWCOMER_CAPABILITY_PASS' for row in rows)
complete = len(rows) == len(manifest['cases']) == 6 and passed == 6
history = None
if name == recovery.OLD_NAME:
    history = recovery.previous(proof.WORK)
    assert passed == len(rows) == 5 and not complete
    assert [row['case'] for row in rows] == manifest['cases'][:-1]
assert not args.capacity_v2 or history is not None, 'Capacity recovery applies only to the pinned original matrix'
assert proof.digest(matrix_path) == matrix_sha
for pin in matrix['helpers'].values():
    assert proof.digest(Path(pin['path'])) == pin['sha256']
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
entry = {
    'status': 'FINITE_NEWCOMER_MATRIX_PASS' if complete else 'PARTIAL_NEWCOMER_EVIDENCE',
    'registration': proof.link(frozen / 'registration.json'),
    'registration_sha256': proof.digest(frozen / 'registration.json'),
    'bundle_sha256': bundle_sha, 'candidate': manifest['candidate'],
    'matrix': proof.link(matrix_path), 'matrix_sha256': matrix_sha,
    'cases': rows, 'passed_cases': passed, 'required_cases': 6,
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': [
        'One capability observation per arm/output-mode cell, not a statistical performance comparison.',
        'The fresh process attaches directly to the same completed disk-action-cache bytes after the donor exits; it has no private preparatory build.',
        'The donor itself consumes the immutable seed. This proves attachment to completed action results, not donor physical production or concurrent producer deduplication.',
        'All sixteen required seed spawn fingerprints are reused. Semantic graph persistence, full closure identity and transitive native heap are unproved.',
        'Minimal absence is observed for the top-level executable before separate charged retrieval; full-closure and transient unnecessary output bytes remain unmeasured.',
        'Source/shared edits, recursive/exclusion parity, wider paging and the remaining M0-M3 measurement gates remain open.',
        'Evidence remains bound to the exact registered executable; later source checkpoints do not inherit these results.',
    ],
}
if history is not None:
    entry['failed_admission'] = {
        'case': recovery.CASE, 'status': 'PRELAUNCH_CAPACITY_GUARD_REJECTED',
        'command': proof.link(Path(history['failed_command']['path'])),
        'command_sha256': history['failed_command']['sha256'],
        'observation': proof.link(Path(history['admission_observation']['path'])),
        'observation_sha256': history['admission_observation']['sha256'],
        'evidence_kind': history['admission_evidence_kind'],
        'case_root': history['failed_case_root'], 'case_root_absent': True,
        'capture_root_absent': True, 'native_invocation_started': False,
        'original_matrix_promoted': False,
    }
if args.capacity_v2:
    plan, recovered = recovery.verified_result(proof.WORK)
    recovery_evidence = recovery.locations(proof.WORK)[1]
    recovery_passed = recovered['status'] == 'REGISTERED_NEWCOMER_SINGLE_CELL_PASS'
    combined = passed + int(recovery_passed)
    entry['capacity_recovery'] = {
        'status': recovered['status'], 'case': recovery.CASE,
        'registration': proof.link(recovery_evidence / 'recovery-registration.json'),
        'registration_sha256': proof.digest(recovery_evidence / 'recovery-registration.json'),
        'bundle_sha256': recovery.NEW_BUNDLE,
        'attempt': proof.link(recovery_evidence / 'recovery-attempt.json'),
        'attempt_sha256': proof.digest(recovery_evidence / 'recovery-attempt.json'),
        'result': proof.link(recovery_evidence / 'recovery-result.json'),
        'result_sha256': proof.digest(recovery_evidence / 'recovery-result.json'),
        'passed_cases': int(recovery_passed), 'required_cases': 1,
        'aggregate_status': ('SIX_COMPATIBLE_CAPABILITY_CELLS_WITH_ADMISSION_RECOVERY_PASS'
                             if combined == 6 else 'PARTIAL_CAPABILITY_CELLS_WITH_FAILED_RECOVERY'),
        'aggregate_passed_cells': combined, 'aggregate_required_cells': 6,
        'original_matrix_status': 'PARTIAL_NEWCOMER_EVIDENCE',
        'original_matrix_passed_cases': 5, 'original_matrix_promoted': False,
        'failed_admission_history_preserved': True,
        'compatibility': 'Same pinned candidate binary/source proof, runtime files, immutable seed, '
                         'cache/reset protocol, output mode, resources and timeouts. Only the fresh owned '
                         'namespace and path to identical candidate provenance differ.',
        'qualification': 'M3_HOLD', 'performance_claim': False,
    }
    if recovery_passed:
        recovered_case = recovery.capture_case(recovery_evidence, recovery.CASE,
                                               recovery.NEW_BUNDLE, plan['helpers'])
        entry['capacity_recovery']['assessment'] = proof.link(
            recovery_evidence / (recovery.CASE + '-capture/assessment.json'))
        entry['capacity_recovery']['assessment_sha256'] = recovered['assessment']['sha256']
        entry['capacity_recovery']['capture'] = proof.link(
            recovery_evidence / (recovery.CASE + '-capture/capture.json'))
        entry['capacity_recovery']['capture_sha256'] = recovered['capture']['sha256']
        entry['capacity_recovery']['artifacts'] = recovered_case['artifacts']
    entry['limits'].append(
        'The original matrix ended at a disk admission error before the sixth native launch. '
        'The separate one-attempt capacity-v2 cell does not retroactively pass that matrix or establish '
        'a matched-environment performance cohort.')
status['post_checkpoint_prototypes']['normalizer_fresh_newcomer_attachment'] = entry
status['latest_evidence']['normalizer_fresh_newcomer_attachment'] = entry['registration']
expected_status = deepcopy(protected)
expected_status['post_checkpoint_prototypes']['normalizer_fresh_newcomer_attachment'] = entry
expected_status['latest_evidence']['normalizer_fresh_newcomer_attachment'] = entry['registration']
assert status == expected_status, 'Unrelated source/package/milestone status changed'
if history is not None:
    assert recovery.previous(proof.WORK) == history
if args.capacity_v2:
    assert recovery.verified_result(proof.WORK) == (plan, recovered)
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'passed': passed, 'required': 6, 'qualification': 'M3_HOLD'}))
