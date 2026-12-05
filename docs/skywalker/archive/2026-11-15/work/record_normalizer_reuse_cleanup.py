"""Record sealed reuse-cache retirement without changing workload or milestone claims."""
from copy import deepcopy
import json
import os
import tempfile
import update_invocation_status as proof

folder = proof.WORK / 'results/skywalker-m3-normalizer-reuse/d7265b43-v1/cache-cleanup-v1'
receipt = proof.read_json(folder / 'receipt.json')
plan = proof.read_json(folder / 'plan.json')
assert receipt['status'] == 'COMPLETE' and receipt['removed_targets'] == len(plan['targets']) == 72
assert receipt['free_bytes_change'] == receipt['free_bytes_after'] - receipt['free_bytes_before']
for name, field in (('plan.json', 'plan_sha256'), ('preservation.json', 'preservation_sha256')):
    assert proof.digest(folder / name) == receipt[field]
for index, target in enumerate(plan['targets'], 1):
    assert proof.read_json(folder / f'removed-{index:03d}.json')['path'] == target
for row in proof.read_json(folder / 'preservation.json')['files']:
    path = proof.child(folder / 'native-evidence', row['relative'])
    assert path.stat().st_size == row['bytes'] and proof.digest(path) == row['sha256']
for case, digest in plan['capture_proofs'].items():
    capture_path = folder.parent / (case + '-capture') / 'capture.json'
    assert proof.digest(capture_path) == digest
    capture = proof.read_json(capture_path)
    assert proof.digest(capture_path.parent / 'assessment.json') == capture['assessment_sha256']
    for name, pin in capture['files'].items():
        path = proof.child(capture_path.parent, name)
        assert path.stat().st_size == pin['bytes'] and proof.digest(path) == pin['sha256']
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['cache_purge']['sealed_normalizer_reuse_d726_cleanup'] = {
    'status': 'COMPLETE', 'receipt': proof.link(folder / 'receipt.json'),
    'receipt_sha256': proof.digest(folder / 'receipt.json'), 'removed_directories': 72,
    'free_bytes_change': receipt['free_bytes_change'], 'free_bytes_after': receipt['free_bytes_after'],
    'measurement': receipt['measurement'], 'allocated_bytes_before': plan['allocated_total'],
    'preserved': 'All twelve raw captures and executables, source snapshots, standalone binaries, '
                 'frozen runtime/provenance, additional native logs and the immutable warm seed.',
}
assert all(status[name] == value for name, value in protected.items() if name != 'cache_purge')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': 'COMPLETE', 'free_bytes_change': receipt['free_bytes_change']}))
