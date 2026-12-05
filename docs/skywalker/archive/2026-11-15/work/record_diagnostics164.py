"""Record the identified rejection families and exact output equality from the real test arm."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

folder = Path(__file__).resolve().parent / 'results/skywalker-m3-tests/289f7ffe-diagnostics-v1/capture'
assessment_path = folder / 'assessment.json'
assessment = json.loads(assessment_path.read_text())
assert assessment['status'] == 'DIAGNOSTIC_CAPABILITY_EVIDENCE_PASS' and not assessment['errors']
assert assessment['checks']['output_equality']['all_seven_match']
assert assessment['binary_revision'] == '289f7ffe74ddf8405e0b9ca051f939341660e9c8'
diagnostics = assessment['checks']['payload_diagnostics']
assert diagnostics['summary']['records'] == 7 and diagnostics['summary']['omitted'] == 0
assert not diagnostics['truncated_record_sequences']
telemetry = assessment['checks']['pager_telemetry']['snapshot']
assert telemetry['failures'] == 0 and telemetry['unsupportedValues'] == 7
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in ('revision', 'deliverable_artifacts',
    'latest_tested_checkpoint', 'source_tree', 'milestones', 'latest_source_revision', 'source_state')}
entry = {'status': assessment['status'], 'source_revision': assessment['binary_revision'],
    'binary_sha256': assessment['binary_sha256'], 'assessment': proof.link(assessment_path),
    'assessment_sha256': proof.digest(assessment_path), 'bundle_sha256': assessment['bundle_sha256'],
    'outputs': 'Four linked binaries and three generated headers equal the retained upstream output bytes.',
    'observed_rejection_descriptions': assessment['observed_rejection_descriptions'],
    'identified_families': {'workspace_status_constant_metadata_artifact': 1,
        'resolved_symlink_metadata': 4, 'runfiles_rich_data': 2},
    'pager_snapshot': telemetry, 'omitted_records': 0, 'truncated_records': 0,
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': ['Rejection observations identify format gaps; they do not close those gaps.',
        'synchronousColdReads counts observations, not physical I/O.',
        'One fresh two-test capability run; no full semantic identity or whole-heap qualification.']}
status['post_checkpoint_prototypes']['action_rejection_diagnostic_cgo164'] = entry
status['latest_evidence']['fresh_cgo_diagnostics'] = entry['assessment']
purge_path = Path(__file__).resolve().parent / 'results/skywalker-m3-wide-three/failed-v3-v4-cache-purge/receipt.json'
purge = json.loads(purge_path.read_text())
assert purge['status'] == 'COMPLETE'
status['post_checkpoint_prototypes']['failed_wide_v3_v4_cache_purge'] = {
    'receipt': proof.link(purge_path), 'receipt_sha256': proof.digest(purge_path),
    'free_bytes_change': purge['free_bytes_change'], 'free_bytes_after': purge['free_bytes_after'],
    'scope': 'Stopped failed v3/v4 outputs and caches only; failure evidence/logs retained; newer runs and seed untouched.'}
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'rejections_identified': 7,
    'output_equality': True, 'reclaimed_bytes': purge['free_bytes_change'], 'milestones_complete': False}))
