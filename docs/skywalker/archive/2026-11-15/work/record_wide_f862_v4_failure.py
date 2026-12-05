"""Record the failed wider control without changing source or milestone provenance."""
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

evidence = Path(__file__).resolve().parent / 'results/skywalker-m3-wide-three/f862b1ba-v4/failure-capture'
capture = json.loads((evidence / 'capture.json').read_text())
assert sha(evidence / 'assessment.json') == capture['assessment_sha256']
assert all(sha(evidence / name) == row['sha256'] for name, row in capture['files'].items())
assessment = json.loads((evidence / 'assessment.json').read_text())
assert assessment['status'] == 'UPSTREAM_POST_ACTION_HEAP_FAILURE_PRESERVED'
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in ('revision', 'deliverable_artifacts',
    'latest_tested_checkpoint', 'source_tree', 'milestones', 'latest_source_revision', 'source_state')}
entry = {
    'status': assessment['status'], 'upstream_returncode': 33,
    'assessment': '../work/results/skywalker-m3-wide-three/f862b1ba-v4/failure-capture/assessment.json',
    'assessment_sha256': sha(evidence / 'assessment.json'),
    'capture_sha256': sha(evidence / 'capture.json'),
    'observed': assessment['observed'], 'diagnosis_limit': assessment['diagnosis_limit'],
    'remaining_arms': 'NOT_RUN', 'qualification': 'M3_HOLD', 'performance_claim': False,
    'next_trial': 'Separately register --noexecution_log_sort in every arm, preserving the 1536 MiB heap and other v4 settings.',
    'decision_update': 'Source inspection found an optional in-memory action-log sort. The next trial tests unsorted conversion; this supersedes the initially proposed heap increase in the preserved v4 failure assessment.'}
status['post_checkpoint_prototypes']['wide_f862_v4'] = entry
status['latest_evidence']['fresh_wide_capability'] = entry['assessment']
status['overall_status'] = 'INCOMPLETE: latest full native suite passes; wider upstream control fails during finalization from heap exhaustion; M0-M3 remain partial'
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'source_revision': status['latest_source_revision'],
                  'milestones_complete': False}))
