"""Reconcile captured wide capability arms without changing milestone/source provenance."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

base = Path(__file__).resolve().parent / 'results/skywalker-m3-wide-three/f862b1ba-v5'
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in ('revision', 'deliverable_artifacts',
    'latest_tested_checkpoint', 'source_tree', 'milestones', 'latest_source_revision', 'source_state')}
arms = {}
for arm in ('upstream', 'candidate', 'candidate_action_paging_zero'):
    folder = base / (arm + '-capture')
    if not (folder / 'capture.json').is_file():
        arms[arm] = {'status': 'NOT_CAPTURED'}
        continue
    capture = json.loads((folder / 'capture.json').read_text())
    assessment = json.loads((folder / 'assessment.json').read_text())
    assert proof.digest(folder / 'assessment.json') == capture['assessment_sha256']
    result = folder / (arm + '-registered-result.json')
    assert proof.digest(result) == capture['files'][result.name]['sha256']
    assert assessment['arm'] == arm
    arms[arm] = {'status': assessment['status'], 'returncode': assessment['returncode'],
        'assessment': proof.link(folder / 'assessment.json'),
        'assessment_sha256': capture['assessment_sha256'],
        'capture': proof.link(folder / 'capture.json'),
        'capture_sha256': proof.digest(folder / 'capture.json'),
        'executables': assessment['executables'], 'activation': assessment['activation']}
assert any(row['status'] != 'NOT_CAPTURED' for row in arms.values())
all_pass = all(row['status'] == 'REGISTERED_CAPABILITY_PASS' for row in arms.values())
entry = {'status': 'THREE_ARM_CAPABILITY_PASS' if all_pass else 'PARTIAL_CAPABILITY_EVIDENCE',
    'arms': arms, 'qualification': 'M3_HOLD', 'performance_claim': False,
    'bundle_sha256': 'eae2ae09ab074c150c426f3a7383286a6d833301fc7bd44ab5aa06be7e17e396',
    'intervention': 'Matched --noexecution_log_sort; same 1536 MiB Java heap and other v4 resource/build flags.',
    'limits': ['Single application-cold capability run per captured arm; OS caches uncontrolled.',
        'Passing unsorted logging supports the prior sorting hypothesis but does not prove the sole OOM retaining owner.',
        'Expanded execution JSON and the existing Python oracle still have workload-sized storage/memory costs.',
        'The validation binary is f862b1ba, distinct from newer source and packaged deliverables.',
        'Exact version behavior covers these three binaries, not daemon or network functionality.',
        'Full semantic closure, all M3 cache/edit/materialization cohorts and economic qualification remain open.']}
status['post_checkpoint_prototypes']['wide_f862_v5'] = entry
status['latest_evidence']['fresh_wide_capability'] = {arm: row.get('assessment') for arm, row in arms.items()}
status['overall_status'] = ('INCOMPLETE: wide capability evidence captured with unsorted execution logging; '
    'native publisher and remaining M0-M3 qualification work continue')
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'arms': {k: v['status'] for k, v in arms.items()},
    'milestones_complete': False}))
