"""Commit a tested frozen overlay chain without staging concurrent worktree edits."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import subprocess


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('label')
parser.add_argument('parent_snapshot')
parser.add_argument('parent_revision')
parser.add_argument('message_file', type=Path)
parser.add_argument('evidence', nargs='+')
args = parser.parse_args()
work = Path(__file__).resolve().parent
repo = work / 'skywalker'


def git(*argv, data=None, env=None):
    return subprocess.check_output(['git', '-C', str(repo), *argv], input=data, env=env)


for value in (args.label, args.parent_snapshot, *args.evidence):
    if not value.replace('-', '').isalnum():
        raise ValueError('invalid snapshot/evidence label')
assert git('rev-parse', 'HEAD').decode().strip() == args.parent_revision
assert not git('diff', '--cached', '--name-only')
branch = git('symbolic-ref', 'HEAD').decode().strip()
assert branch == 'refs/heads/skywalker/m0-m3-20261113'
chain, cursor = [], args.label
while cursor != args.parent_snapshot:
    folder = work / 'build-snapshots' / cursor
    manifest = json.loads((folder / 'candidate-snapshot.json').read_text())
    chain.append((cursor, folder, manifest))
    cursor = manifest['parent_snapshot']
    assert cursor not in [row[0] for row in chain]
manifest_path = work / 'build-snapshots' / args.label / 'candidate-snapshot.json'
manifest_hash = hashlib.sha256(manifest_path.read_bytes()).hexdigest()
verified = json.loads((work / 'results/skywalker-paging' /
                       (args.label + '-overlay-verification.json')).read_text())
assert verified['manifest_sha256'] == manifest_hash and not verified['failures']
validation = {}
for name in args.evidence:
    summary_path = work / 'results/skywalker-paging' / name / 'summary.json'
    summary = json.loads(summary_path.read_text())
    assert summary['targets']
    assert all(row['testcases'] > 0 and row['failed_testcases'] == 0
               for row in summary['targets'])
    validation[name] = {'cases': sum(row['testcases'] for row in summary['targets']),
                        'summary_sha256': hashlib.sha256(summary_path.read_bytes()).hexdigest()}
index = work / (args.label + '-commit.index')
record_path = work / 'results/skywalker-paging' / (args.label + '-commit.json')
assert not index.exists() and not record_path.exists()
message = args.message_file.read_bytes()
assert len(message) > 40
env = dict(os.environ, GIT_INDEX_FILE=str(index))
git('read-tree', args.parent_revision, env=env)
for name, folder, manifest in reversed(chain):
    for rel, digest in manifest['overlay_files'].items():
        data = (folder / 'overlay' / rel).read_bytes()
        assert hashlib.sha256(data).hexdigest() == digest, (name, rel)
        blob = git('hash-object', '-w', '--stdin', data=data).decode().strip()
        git('update-index', '--add', '--cacheinfo', '100644,' + blob + ',' + rel, env=env)
tree = git('write-tree', env=env).decode().strip()
revision = git('commit-tree', tree, '-p', args.parent_revision, data=message).decode().strip()
record = {'revision': revision, 'tree': tree, 'parent': args.parent_revision,
          'snapshot': args.label, 'overlay_chain': [row[0] for row in reversed(chain)],
          'concurrent_worktree_edits_preserved': True, 'validation': validation,
          'snapshot_manifest_sha256': manifest_hash}
git('update-ref', branch, revision, args.parent_revision)
git('read-tree', revision)
with record_path.open('x') as output:
    json.dump(record, output, indent=2)
    output.write('\n')
print(json.dumps(record))
