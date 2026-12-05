"""Record sealed study-cache reclamation, preserving all milestone and source claims."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

folder = proof.WORK / 'results/skywalker-m0/v5-193-study-1/cache-cleanup-v1'
receipt = proof.read_json(folder / 'receipt.json')
assert receipt['status'] == 'COMPLETE' and receipt['removed_targets'] == 312
assert proof.digest(folder / 'plan.json') == receipt['plan_sha256']
assert proof.digest(folder / 'preservation.json') == receipt['preservation_sha256']
plan = proof.read_json(folder / 'plan.json')
reassessment = proof.read_json(folder / 'post-cleanup-reassessment.json')
assert reassessment['status'] == 'PASS' and reassessment['reassessment_provenance']['raw_native_evidence_rechecked']
assert len(plan['targets']) == 312
assert len(list(folder.glob('removed-*.json'))) == 312
for row in proof.read_json(folder / 'preservation.json')['files']:
    path = proof.child(folder / 'native-evidence', row['relative'])
    assert path.stat().st_size == row['bytes'] and proof.digest(path) == row['sha256']
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree',
    'milestones', 'latest_validation_binary', 'latest_source_revision')}
status['post_checkpoint_prototypes']['native_instrumentation_v5_193']['cache_cleanup'] = {
    'status': 'COMPLETE', 'removed_disposable_directories': 312,
    'free_bytes_change': receipt['free_bytes_change'],
    'receipt': proof.link(folder / 'receipt.json'), 'receipt_sha256': proof.digest(folder / 'receipt.json'),
    'preserved_native_diagnostic_files': 572, 'preserved_native_diagnostic_bytes': 6350928,
    'post_cleanup_raw_replay': proof.link(folder / 'post-cleanup-reassessment.json'),
    'post_cleanup_raw_replay_sha256': proof.digest(folder / 'post-cleanup-reassessment.json'),
    'scope': 'Only the 52 completed study runs. Raw evidence, workspaces/reports, frozen helpers, binary and warm seeds remain.',
    'measurement': receipt['measurement'],
}
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'removed': 312, 'freed_bytes': receipt['free_bytes_change']}))
