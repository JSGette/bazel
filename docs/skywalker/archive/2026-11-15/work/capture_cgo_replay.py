"""Capture a registered native cgo replay, including failures and post-shutdown store shape."""
from collections import Counter
from pathlib import Path
import argparse
import hashlib
import json
import re
import shutil
import sqlite3
import struct
from urllib.parse import quote


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('manifest', type=Path)
args = parser.parse_args()
manifest = json.loads(args.manifest.read_text())
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
source = Path(manifest['commands'][0]['create_new_directories'][0]).parent
assert source.is_relative_to('/mnt/skywalker-20261113/evidence')
destination = work / 'results/skywalker-m3-tests' / (
    'candidate-' + manifest['candidate_commit'][:8] + '-tree-zero-evidence')
destination.mkdir(exist_ok=False)


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def dump(path, value):
    with path.open('x') as output:
        json.dump(value, output, indent=2)
        output.write('\n')


for path in source.iterdir():
    if path.is_file() and not path.is_symlink():
        shutil.copyfile(path, destination / path.name)
if (source / 'shutdown').is_dir():
    shutil.copytree(source / 'shutdown', destination / 'shutdown')
shutil.copyfile(args.manifest, destination / 'prepared-registration.json')
result = json.loads((source / 'result.json').read_text())
copied_tests = {}
for label, row in result.get('test_oracle', {}).get('tests', {}).items():
    xml = Path(row['path'])
    assert xml.is_relative_to(source / 'base') and sha(xml) == row['sha256']
    target = destination / 'testlogs' / label.removeprefix('//').replace(':', '/')
    target.mkdir(parents=True)
    for name in ('test.xml', 'test.log'):
        if (xml.parent / name).is_file():
            shutil.copyfile(xml.parent / name, target / name)
    copied_tests[label] = str((target / 'test.xml').relative_to(destination))
log = (source / 'console.log').read_text(errors='replace')
snapshots = [{key: int(value) for key, value in re.findall(r'(\w+)=(\d+)', raw)}
             for raw in re.findall(r'Snapshot\[([^\n]+)\]', log)]
unsupported = re.findall(r'unsupported registration attempts: \{([^\n]+)\}', log)
report = {'revision': manifest['candidate_commit'], 'binary_sha256': manifest['binary_sha256'],
          'status': result['status'], 'source_result_sha256': sha(source / 'result.json'),
          'tests': copied_tests, 'snapshots': snapshots,
          'unsupported_registration_attempts': unsupported,
          'inputs_unchanged': result.get('inputs_unchanged'),
          'binary_unchanged': result.get('binary_unchanged'),
          'shutdown_returncode': result.get('shutdown_returncode'),
          'qualification': 'M3_HOLD', 'performance_claim': False,
          'limits': ['Registration attempts are not a unique graph-identity denominator.',
                     'Action paging is not automatic package/provider/whole-graph paging.',
                     'Zero encoded-resident target is not a Java heap limit.',
                     'This is a capability replay, not a matched economic comparison.']}
database = source / 'base/skywalker/action-values.sqlite'
if result.get('shutdown_returncode') == 0 and database.is_file():
    before = sha(database)
    db = sqlite3.connect('file:' + quote(str(database)) + '?mode=ro', uri=True)
    try:
        integrity = db.execute('PRAGMA integrity_check').fetchall()
        rows = db.execute('SELECT digest,data FROM chunks ORDER BY digest').fetchall()
        invalid = []
        for digest, data in rows:
            children = [row[0] for row in db.execute(
                'SELECT child FROM edges WHERE parent=? ORDER BY child', (digest,))]
            encoded = b'SkyWalkerChunkV1' + struct.pack('>II', len(data), len(children))
            encoded += b''.join(bytes.fromhex(child) for child in children) + data
            if hashlib.sha256(encoded).hexdigest() != digest:
                invalid.append(digest)
        shape = {'database_sha256': before, 'database_bytes': database.stat().st_size,
                 'integrity_check': integrity, 'invalid_chunk_digests': invalid,
                 'chunk_count': len(rows),
                 'chunk_size_histogram': dict(sorted(Counter(len(data) for _, data in rows).items())),
                 'edge_count': db.execute('SELECT count(*) FROM edges').fetchone()[0],
                 'retained_candidates': db.execute('SELECT count(*) FROM completed').fetchone()[0],
                 'scope': 'Verified post-shutdown store shape, not access order or latency traces'}
    finally:
        db.close()
    assert sha(database) == before
    dump(destination / 'action-store-shape.json', shape)
    report['store'] = shape
    report['store_integrity_pass'] = integrity == [('ok',)] and not invalid
report['paging_progress_observed'] = (len(snapshots) == 1 and
    snapshots[0].get('encodedResidentTargetBytes') == 0 and
    snapshots[0].get('publications', 0) > 0 and snapshots[0].get('deserializations', 0) > 0 and
    snapshots[0].get('failures') == 0)
dump(destination / 'summary.json', report)
dump(destination / 'evidence-sha256.json', {
    str(path.relative_to(destination)): sha(path) for path in sorted(destination.rglob('*'))
    if path.is_file()})
print(json.dumps({'evidence': str(destination), 'status': report['status'],
                  'paging_progress_observed': report['paging_progress_observed'],
                  'snapshots': snapshots, 'unsupported': unsupported}))
