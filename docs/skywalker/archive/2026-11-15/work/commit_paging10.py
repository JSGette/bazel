"""Commit an already tested snapshot without staging newer concurrent worktree edits."""
from pathlib import Path
import hashlib
import json
import os
import subprocess
import tarfile

work = Path(__file__).resolve().parent
repo = work / 'skywalker'
frozen = work / 'build-snapshots/paging10'
manifest = json.loads((frozen / 'candidate-snapshot.json').read_text())
parent = 'cd920725d67b01dd293dad97bfed7671f7ad91ec'

def git(*args, data=None, env=None):
    return subprocess.check_output(['git', '-C', str(repo), *args], input=data, env=env)

assert git('rev-parse', 'HEAD').decode().strip() == parent
assert not git('diff', '--cached', '--name-only')
branch = git('symbolic-ref', 'HEAD').decode().strip()
assert branch == 'refs/heads/skywalker/m0-m3-20261113'
index = work / 'paging10-commit.index'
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
message = b'''fix: retain SkyWalker working sets across evaluation restarts

Keep decoded dependencies pinned across missing-dependency restarts and
optional compute-state drops. Detach generation owners before publication,
hold pins through typed progress callbacks, and quiesce workers before
initialization-failure cleanup. Avoid hydration from label interning or
graph teardown, preserving dirty-node last-value semantics.

Prove live dependency-package collection and SQLite restoration without
BUILD reevaluation, plus canonical label transfer and full native
configured-target codec roundtrips. Preserve the earlier executable
restoration-thrashing failure as evidence requiring a fresh replay.

Validation: paging10 focused 185 cases and regression 1980 cases pass
(2005 unique cases across both runs), including 100 seeded discovery orders.
Package lifetime coverage is a narrow test-only probe; configured-target
roundtrip does not prove live lifetime. Total graph/heap byte bounds,
measurement qualification and full M0-M3 gates remain incomplete.
'''
revision = git('commit-tree', tree, '-p', parent, data=message).decode().strip()
git('update-ref', branch, revision, parent)
git('read-tree', revision)
record = {'revision': revision, 'tree': tree, 'parent': parent,
          'snapshot': 'paging10', 'concurrent_worktree_edits_preserved': True,
          'snapshot_manifest_sha256': hashlib.sha256((frozen / 'candidate-snapshot.json').read_bytes()).hexdigest()}
(work / 'results/skywalker-paging/paging10-commit.json').write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps(record))
