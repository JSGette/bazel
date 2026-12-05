"""Commit the tested overlay chain, preserving all newer worktree edits."""
from pathlib import Path
import hashlib
import json
import os
import subprocess

work = Path(__file__).resolve().parent
repo = work / 'skywalker'
parent = '7b1a5d775cfb32aa95a3c32fd42d20c967171eee'
label = 'paging22'

def git(*args, data=None, env=None):
    return subprocess.check_output(['git', '-C', str(repo), *args], input=data, env=env)

assert git('rev-parse', 'HEAD').decode().strip() == parent
assert not git('diff', '--cached', '--name-only')
branch = git('symbolic-ref', 'HEAD').decode().strip()
assert branch == 'refs/heads/skywalker/m0-m3-20261113'
chain = []
cursor = label
while cursor != 'paging10':
    folder = work / 'build-snapshots' / cursor
    manifest = json.loads((folder / 'candidate-snapshot.json').read_text())
    chain.append((cursor, folder, manifest))
    cursor = manifest['parent_snapshot']
    assert cursor not in [entry[0] for entry in chain]

validation = {}
for evidence in (label, label + '-regression'):
    summary = json.loads((work / 'results/skywalker-paging' / evidence / 'summary.json').read_text())
    assert all(row['failed_testcases'] == 0 for row in summary['targets'])
    validation[evidence] = sum(row['testcases'] for row in summary['targets'])
assert validation == {'paging22': 224, 'paging22-regression': 2004}

index = work / 'paging22-commit.index'
assert not index.exists()
env = dict(os.environ, GIT_INDEX_FILE=str(index))
git('read-tree', parent, env=env)
for name, folder, manifest in reversed(chain):
    for rel, digest in manifest['overlay_files'].items():
        data = (folder / 'overlay' / rel).read_bytes()
        assert hashlib.sha256(data).hexdigest() == digest, (name, rel)
        blob = git('hash-object', '-w', '--stdin', data=data).decode().strip()
        git('update-index', '--add', '--cacheinfo', '100644,' + blob + ',' + rel, env=env)
tree = git('write-tree', env=env).decode().strip()
message = b'''feat: run native tests through the lazy SkyWalker pipeline

Admit explicit test targets into native BuildDriver scheduling and preserve
test results, cache behavior, runfiles and command transitions. Reject
unsupported discovery and selection modes before execution.

Allow callers to release exact dependency leases after discarding aliases;
release exhausted package discovery cursors and detach TargetConfiguredEvent
from Package and Target objects. Add live package and configured-target
SQLite restoration probes without BUILD reevaluation or node republication.

Validation: snapshot22 focused 224 and regression 2004 cases pass. This
checkpoint does not establish automatic package/configured-target paging,
whole-graph heap bounds, or completion of the M0-M3 benchmark gates.
'''
revision = git('commit-tree', tree, '-p', parent, data=message).decode().strip()
record = {'revision': revision, 'tree': tree, 'parent': parent, 'snapshot': label,
          'overlay_chain': [entry[0] for entry in reversed(chain)],
          'concurrent_worktree_edits_preserved': True, 'validation': validation,
          'snapshot_manifest_sha256': hashlib.sha256((work / 'build-snapshots' / label / 'candidate-snapshot.json').read_bytes()).hexdigest()}
record_path = work / 'results/skywalker-paging' / (label + '-commit.json')
assert not record_path.exists()
git('update-ref', branch, revision, parent)
git('read-tree', revision)
record_path.write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps(record))
