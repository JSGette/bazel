"""Remove only stopped, preserved v3/v4 failed workload outputs and caches."""
import datetime
import hashlib
import json
from pathlib import Path
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
namespace = Path('/home/jgett/skywalker-m3-wide-20261114')
evidence = work / 'results/skywalker-m3-wide-three/failed-v3-v4-cache-purge'
assert not evidence.exists() and namespace.resolve(strict=True) == namespace

def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def read(path):
    return json.loads(path.read_text())

def dump(path, value):
    with path.open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')

specs = [('f862b1ba-v3', 'candidate'), ('f862b1ba-v3', 'upstream'), ('f862b1ba-v4', 'upstream')]
roots, targets, captures = [], [], {}
for version, arm in specs:
    root = namespace / version / arm
    assert root.resolve(strict=True) == root and root.is_relative_to(namespace)
    capture = work / 'results/skywalker-m3-wide-three' / version / 'failure-capture'
    index = read(capture / 'capture.json')
    for name, row in index['files'].items():
        assert sha(capture / name) == row['sha256']
    result = read(root / 'result.json')
    assert result['status'] == 'CAPABILITY_PROBE_FAILED_OR_INCOMPLETE'
    assert result['shutdown_returncode'] == 0 and result['inputs_unchanged'] and result['binary_unchanged']
    assert sha(root / 'result.json') == index['files'][arm + '/result.json']['sha256']
    captures[version + '/' + arm] = {'capture': str(capture / 'capture.json'),
        'capture_sha256': sha(capture / 'capture.json'), 'result_sha256': sha(root / 'result.json')}
    roots.append(root)
    for name in ('base', 'user', 'repo-cache', 'repo-contents', 'disk-cache', 'tmp'):
        path = root / name
        if path.exists():
            assert path.is_dir() and not path.is_symlink() and path.resolve(strict=True) == path
            assert path.parent == root and path.is_relative_to(namespace)
            targets.append(path)
# Refuse any live process whose argv mentions one of these exact old namespaces.
for process in Path('/proc').iterdir():
    if not process.name.isdigit():
        continue
    try:
        argv = (process / 'cmdline').read_bytes().split(b'\0')
    except (FileNotFoundError, ProcessLookupError, PermissionError):
        continue
    assert not any(str(root).encode() in arg for root in roots for arg in argv), process.name
evidence.mkdir()
preserved = {}
for root in roots:
    for path in [root / 'base/server/jvm.out', root / 'base/failure_detail.rawproto', root / 'base/blaze_oomed',
                 *sorted((root / 'base').glob('java.log*'))]:
        if not path.is_file():
            continue
        assert path.resolve(strict=True).is_relative_to(root)
        relative = path.relative_to(namespace)
        destination = evidence / 'logs' / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        digest = sha(path)
        shutil.copyfile(path, destination)
        assert sha(destination) == digest
        preserved[str(relative)] = {'sha256': digest, 'bytes': destination.stat().st_size}
before = shutil.disk_usage(namespace).free
dump(evidence / 'plan.json', {'targets': [str(path) for path in targets], 'captures': captures,
    'preserved_server_logs': preserved, 'free_bytes_before': before,
    'scope': 'Only three stopped failed v3/v4 namespaces; keep root evidence, newer runs, seed caches, source and binaries.',
    'utc': datetime.datetime.now(datetime.timezone.utc).isoformat()})
for path in targets:
    # Recheck immediately before each recursive operation, using one native Python/Linux path API.
    assert path.resolve(strict=True) == path and path.parent in roots and path.is_relative_to(namespace)
    shutil.rmtree(path)
    assert not path.exists()
after = shutil.disk_usage(namespace).free
receipt = {'status': 'COMPLETE', 'removed': [str(path) for path in targets],
    'free_bytes_before': before, 'free_bytes_after': after, 'free_bytes_change': after-before,
    'plan_sha256': sha(evidence / 'plan.json'),
    'scope': 'Filesystem free-space delta; concurrent allocation can affect the measured delta.'}
dump(evidence / 'receipt.json', receipt)
print(json.dumps(receipt))
