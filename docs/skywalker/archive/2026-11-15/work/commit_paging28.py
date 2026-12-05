"""Commit only the immutable, tested native ownership/backend snapshot."""
from pathlib import Path
import hashlib
import json
import os
import subprocess

work = Path(__file__).resolve().parent
repo = work / 'skywalker'
parent = '2ff10938d46187dcf2d20748272236ad604ac81f'
label = 'paging28'

def git(*args, data=None, env=None):
    return subprocess.check_output(['git', '-C', str(repo), *args], input=data, env=env)

assert git('rev-parse', 'HEAD').decode().strip() == parent
assert not git('diff', '--cached', '--name-only')
branch = git('symbolic-ref', 'HEAD').decode().strip()
assert branch == 'refs/heads/skywalker/m0-m3-20261113'
chain, cursor = [], label
while cursor != 'paging22':
    folder = work / 'build-snapshots' / cursor
    manifest = json.loads((folder / 'candidate-snapshot.json').read_text())
    chain.append((cursor, folder, manifest))
    cursor = manifest['parent_snapshot']
    assert cursor not in [entry[0] for entry in chain]
validation = {}
for evidence in ('paging28-full-focused', 'paging28-regression'):
    summary = json.loads((work / 'results/skywalker-paging' / evidence / 'summary.json').read_text())
    assert all(row['failed_testcases'] == 0 for row in summary['targets'])
    validation[evidence] = sum(row['testcases'] for row in summary['targets'])
assert validation == {'paging28-full-focused': 263, 'paging28-regression': 2011}
index = work / 'paging28-commit.index'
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
message = b'''feat: retain package result leases through command observers

Acquire native graph values with explicit interruptible ownership and retain
top-level package leases through the final command callbacks. Preserve pins
across graph reset, close on command/shutdown exit, and keep primary failures
when cleanup also fails. Prove paging on/off/on and changed BUILD generations.

Add a separate experimental disk-authoritative ProcessableGraph test backend.
Preserve native node state transitions, versions and ordered dependencies;
reclaim completed wrappers, reject stale incarnations, corruption, unclean
reopen and incompatible codecs. This backend is not wired into production.

Validation: frozen snapshot28 passes 263 focused and 2011 regression cases.
Disk backend reservations are not an exact heap bound; automatic package
paging, production metadata integration and full M0-M3 gates remain open.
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
