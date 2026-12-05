"""Commit an already tested snapshot without staging newer concurrent worktree edits."""
from pathlib import Path
import hashlib
import json
import os
import subprocess
import tarfile

work = Path(__file__).resolve().parent
repo = work / 'skywalker'
frozen = work / 'build-snapshots/paging06'
manifest = json.loads((frozen / 'candidate-snapshot.json').read_text())
parent = '16bbe8ef0468f4004713079409f65f8f4dde28cf'

def git(*args, data=None, env=None):
    return subprocess.check_output(['git', '-C', str(repo), *args], input=data, env=env)

assert git('rev-parse', 'HEAD').decode().strip() == parent
assert not git('diff', '--cached', '--name-only')
branch = git('symbolic-ref', 'HEAD').decode().strip()
assert branch == 'refs/heads/skywalker/m0-m3-20261113'
index = work / 'paging06-commit.index'
assert not index.exists()
env = dict(os.environ, GIT_INDEX_FILE=str(index))
git('read-tree', manifest['base'], env=env)
git('apply', '--cached', '--whitespace=nowarn', str(frozen / 'candidate.patch'), env=env)
with tarfile.open(frozen / 'candidate-new.tar') as archive:
    for member in archive:
        assert member.isfile() and member.name in manifest['new_files']
        data = archive.extractfile(member).read()
        assert hashlib.sha256(data).hexdigest() == manifest['files'][member.name]
        blob = git('hash-object', '-w', '--stdin', data=data).decode().strip()
        git('update-index', '--add', '--cacheinfo', '100644,' + blob + ',' + member.name, env=env)
tree = git('write-tree', env=env).decode().strip()
message = b'''feat: page SkyWalker action payloads through native references

Share one durable payload handle between native DONE nodes and completed
shared-action state. Suspend dependency reads for hydration and preserve
native invalidation, artifact ownership, checked failures and cleanup.

Add opt-in encoded-payload pressure eviction, bounded cleanup scheduling,
strict native-package reconstruction probes, thin discovery-event records,
and explicit-boundary cgroup accounting qualification components.

Validation: paging06 focused 116 cases and regression 1893 cases pass
(1916 unique cases across the two runs), including 100 seeded discovery
orders. Cgroup component: 7 tests pass under recorded privileged orchestration.

Encoded payload targets are soft; total graph/heap bounds and M0-M3 gates
remain incomplete. Package reconstruction is not live package eviction.
'''
revision = git('commit-tree', tree, '-p', parent, data=message).decode().strip()
git('update-ref', branch, revision, parent)
git('read-tree', revision)
record = {'revision': revision, 'tree': tree, 'parent': parent,
          'snapshot': 'paging06', 'concurrent_worktree_edits_preserved': True,
          'snapshot_manifest_sha256': hashlib.sha256((frozen / 'candidate-snapshot.json').read_bytes()).hexdigest()}
(work / 'results/skywalker-paging/paging06-commit.json').write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps(record))
