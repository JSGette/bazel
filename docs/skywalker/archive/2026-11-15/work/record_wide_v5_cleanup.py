"""Record the completed owned-cache purge without changing source or milestone claims."""
from copy import deepcopy
import json
import os
import tempfile
import update_invocation_status as proof

folder = proof.WORK / 'results/skywalker-m3-wide-three/f862b1ba-v5/cache-cleanup-v1'
receipt = proof.read_json(folder / 'receipt.json')
plan = proof.read_json(folder / 'plan.json')
assert receipt['status'] == 'COMPLETE' and receipt['removed'] == plan['targets']
assert len(receipt['removed']) == 17
assert receipt['retained_warm_seed'] == plan['retained_warm_seed']
assert receipt['free_bytes_change'] == receipt['free_bytes_after'] - receipt['free_bytes_before']
for name, field in (('plan.json', 'plan_sha256'), ('preservation.json', 'preservation_sha256'),
                    ('resume-1.json', 'resume_sha256')):
    assert proof.digest(folder / name) == receipt[field]
for index, target in enumerate(receipt['removed'], 1):
    assert proof.read_json(folder / f'removed-{index:02d}.json')['path'] == target
for row in proof.read_json(folder / 'preservation.json')['files']:
    path = proof.child(folder / 'native-evidence', row['relative'])
    assert path.stat().st_size == row['bytes'] and proof.digest(path) == row['sha256']
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['cache_purge']['sealed_wide_v5_cleanup'] = {
    'status': receipt['status'], 'receipt': proof.link(folder / 'receipt.json'),
    'receipt_sha256': proof.digest(folder / 'receipt.json'), 'removed_directories': 17,
    'free_bytes_change': receipt['free_bytes_change'],
    'free_bytes_after': receipt['free_bytes_after'], 'measurement': receipt['measurement'],
    'retained_warm_seed': receipt['retained_warm_seed'],
    'preserved': 'All sealed captures, source snapshots, standalone binaries and native logs/store diagnostics',
}
assert all(status[name] == value for name, value in protected.items() if name != 'cache_purge')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': receipt['status'], 'free_bytes_change': receipt['free_bytes_change']}))
