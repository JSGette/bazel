"""Publish the identity of a verified validation binary, preserving packaged artifacts."""
from copy import deepcopy
import json
import os
import sys
import tempfile
import update_invocation_status as proof

snapshot, = sys.argv[1:]
commit, provenance = proof.validate_snapshot(snapshot)
path = proof.EVIDENCE / (snapshot + '-binary.json')
binary = proof.read_json(path)
assert binary['revision'] == commit['revision'] and binary['tree'] == commit['tree']
assert binary['snapshot'] == snapshot
assert binary['snapshot_manifest_sha256'] == provenance['manifest_sha256']
for field in ('build_log', 'commit_proof', 'source_verification'):
    # Records contain Linux paths; the same evidence files reside under this local directory.
    recorded = proof.EVIDENCE / binary[field].rsplit('/', 1)[-1]
    assert proof.digest(recorded) == binary[field + '_sha256']
assert 'Build completed successfully' in (proof.EVIDENCE / (snapshot + '-binary-build.log')).read_text()
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
assert status['latest_source_revision'] == commit['revision']
status['latest_validation_binary'] = {
    **binary, 'evidence': proof.link(path), 'evidence_sha256': proof.digest(path)}
assert all(value == status[name] for name, value in protected.items() if name != 'latest_validation_binary')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'binary_sha256': binary['binary_sha256'],
                  'packaged_binary_changed': False, 'milestones_changed': False}))
