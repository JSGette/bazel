"""Record a completed v2 diagnostic capture without promoting coverage claims."""
import argparse
from collections import Counter
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('evidence', type=Path)
args = parser.parse_args()
folder = args.evidence.resolve(strict=True) / 'capture'
assert folder.is_relative_to((proof.WORK / 'results/skywalker-m3-tests').resolve())


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


index_path = folder / 'capture.json'
index = proof.read_json(index_path)
assessment_path = folder / 'assessment.json'
assert sha(assessment_path) == index['assessment_sha256']
for relative, identity in index['files'].items():
    path = proof.child(folder, relative)
    assert sha(path) == identity['sha256'] and path.stat().st_size == identity['bytes']
assessment = proof.read_json(assessment_path)
assert assessment['status'] == 'DIAGNOSTIC_CAPABILITY_EVIDENCE_PASS' and not assessment['errors']
assert assessment['diagnostic_protocol_version'] == 2
checks = assessment['checks']
assert checks['output_equality']['all_seven_match']
diagnostics = checks['payload_diagnostics']
telemetry = checks['pager_telemetry']
assert telemetry['reconciliation'] == 'EXACT_ATTEMPT_COUNT_MATCH'
assert telemetry['snapshot']['failures'] == 0
assert all(value == 0 for name, value in telemetry['snapshot'].items()
           if name.lower().endswith('failures'))
records = assessment['observed_rejection_descriptions']
assert len(records) == diagnostics['summary']['records']
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
entry = {
    'status': assessment['status'], 'source_revision': assessment['binary_revision'],
    'binary_sha256': assessment['binary_sha256'], 'bundle_sha256': assessment['bundle_sha256'],
    'assessment': proof.link(assessment_path), 'assessment_sha256': sha(assessment_path),
    'capture': proof.link(index_path), 'capture_sha256': sha(index_path),
    'output_equality': 'All four linked binaries and three generated headers match retained upstream bytes.',
    'observed_rejection_descriptions': records,
    'observed_mnemonics': dict(Counter(row['mnemonic'] for row in records)),
    'diagnostic_summary': diagnostics['summary'],
    'truncated_record_sequences': diagnostics['truncated_record_sequences'],
    'pager_snapshot': telemetry['snapshot'], 'unsupported_reasons': telemetry['unsupported_reasons'],
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': [
        'One fresh capability run; no performance comparison or complete semantic identity claim.',
        'Inner diagnostics do not certify codec applicability, cache consistency, cross-value identity or reclamation.',
        'Bounded samples do not enumerate the complete runfiles closure.',
        'synchronousColdReads counts observations, not physical I/O.',
        'Source and packaged executable provenance remain separate from this workload record.',
    ],
}
finite = checks.get('finite_runfiles_profile')
if finite is not None:
    assert finite['status'] == 'FINITE_RUNFILES_ACTION_VALUES_PASS'
    assert finite['pages'] == 2 and finite['unsupported_action_values'] == 0
    assert not finite['whole_heap_claim'] and not finite['M3_complete']
    assert not records and telemetry['snapshot']['unsupportedValues'] == 0
    entry['finite_runfiles_profile'] = finite
    entry['status'] = 'FINITE_RUNFILES_CGO_CAPABILITY_PASS'
    entry['limits'] = [
        'One fresh finite-profile capability run; no performance comparison or complete provider identity claim.',
        'All attempted action-value registrations passed; this does not enumerate every retained frontend object or prove whole-tree/whole-heap reclamation.',
        'The 192 MiB shared root is a declared pager reservation bound, not a whole-process or native graph memory bound.',
        'Larger runfiles shapes, production disk graph activation, cache/edit/newcomer cohorts and memory plateau remain open.',
        'synchronousColdReads counts observations, not physical I/O; durable publication timing remains unqualified.',
        'Source and packaged executable provenance remain separate from this workload record.',
    ]
    entry_key = 'finite_runfiles_cgo_capability'
else:
    entry_key = 'runfiles_inner_diagnostic_cgo_v2'
status['post_checkpoint_prototypes'][entry_key] = entry
status['latest_evidence']['fresh_cgo_diagnostics'] = entry['assessment']
allowed_updates = {'post_checkpoint_prototypes', 'latest_evidence'}
if finite is not None and status['latest_source_revision'] == entry['source_revision']:
    status['overall_status'] = (
        'INCOMPLETE: full native regression, finite evaluator campaign and fresh cgo/runfiles '
        'capability pass; production disk graph, larger provider closure, reuse cohorts and '
        'M0-M3 memory/measurement qualification remain open')
    note = (' Fresh finite cgo/runfiles validation passes both tests and all seven upstream '
            'output comparisons, with zero rejected action values or pager failures.')
    if note not in status['source_state']:
        status['source_state'] = status['source_state'].replace(
            'fresh real-workload validation and broader closure remain open',
            'broader real-workload closure remains open') + note
    allowed_updates.update(('overall_status', 'source_state'))
assert all(status[name] == value for name, value in protected.items()
           if name not in allowed_updates)
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'records': len(records),
    'omitted': diagnostics['summary']['omitted'], 'outputs_equal': True,
    'milestones_complete': False}))
