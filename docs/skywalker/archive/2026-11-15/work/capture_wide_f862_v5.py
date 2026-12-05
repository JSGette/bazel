"""Preserve a completed registered wide arm, including failures, without rerunning it."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('arm', choices=('upstream', 'candidate', 'candidate_action_paging_zero'))
args = parser.parse_args()
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
registration = work / 'results/skywalker-m3-wide-three/f862b1ba-v5'
frozen = registration / 'frozen'
root = Path('/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v5') / args.arm
destination = registration / (args.arm + '-capture')

def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def read(path):
    return json.loads(path.read_text())

def dump(path, value):
    with path.open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')

assert not destination.exists() and root.resolve(strict=True) == root
index = frozen / 'bundle-sha256.json'
assert sha(index) == 'eae2ae09ab074c150c426f3a7383286a6d833301fc7bd44ab5aa06be7e17e396'
assert all(sha(frozen / name) == digest for name, digest in read(index)['files'].items())
registered_path = registration / (args.arm + '-registered-result.json')
registered = read(registered_path)
result_path = root / 'result.json'
result = read(result_path)
assert registered['workload_result_sha256'] == sha(result_path)
assert result['inputs_unchanged'] and result['binary_unchanged']
assert result['shutdown_returncode'] == 0 and registered['frozen_bundle_unchanged']
passed = registered['status'] == 'REGISTERED_CAPABILITY_PASS'
if passed:
    assert result['status'] == 'CAPABILITY_PROBE_PASS' and result['returncode'] == 0
    assert result['bep']['complete'] and result['bep']['success']
    assert result['output_oracle']['status'] == 'PASS' and not result['timed_out']
files = [(path, Path('run') / path.name) for path in sorted(root.iterdir()) if path.is_file()]
for directory in ('shutdown', 'wide-three-behavior'):
    if (root / directory).is_dir():
        files += [(path, Path('run') / path.relative_to(root))
                  for path in sorted((root / directory).rglob('*')) if path.is_file()]
for name in ('base/server/jvm.out', 'base/java.log', 'base/failure_detail.rawproto', 'base/blaze_oomed'):
    if (root / name).is_file():
        files.append((root / name, Path('run') / name))
for suffix in ('registered-result.json', 'resource-admission.json'):
    path = registration / (args.arm + '-' + suffix)
    files.append((path, Path(path.name)))
artifacts = {}
if passed:
    for label, row in result['output_oracle']['targets'].items():
        source = Path(row['argv'][0]).resolve(strict=True)
        assert source.is_relative_to((root / 'base').resolve()) and source.is_file()
        assert sha(source) == row['binary_sha256']
        relative = Path('executables') / source.name
        files.append((source, relative))
        artifacts[label] = {'file': str(relative), 'sha256': sha(source), 'bytes': source.stat().st_size}
assert len({str(relative) for _, relative in files}) == len(files)
assert shutil.disk_usage(destination.parent).free > sum(path.stat().st_size for path, _ in files) + (2 << 30)
destination.mkdir()
captured = {}
for source, relative in files:
    target = destination / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    digest = sha(source)
    shutil.copyfile(source, target)
    assert sha(target) == digest
    captured[str(relative)] = {'source': str(source), 'sha256': digest, 'bytes': target.stat().st_size}
shutil.copyfile(__file__, destination / Path(__file__).name)
assessment = {'arm': args.arm, 'status': registered['status'], 'returncode': result['returncode'],
    'bundle_sha256': sha(index), 'executables': artifacts,
    'output_oracle': result['output_oracle'], 'activation': registered.get('activation'),
    'scope': 'Single fresh build/version capability observation; no daemon or performance qualification',
    'qualification': 'M3_HOLD', 'performance_claim': False}
dump(destination / 'assessment.json', assessment)
dump(destination / 'capture.json', {'files': captured,
    'assessment_sha256': sha(destination / 'assessment.json'), 'script_sha256': sha(__file__)})
print(json.dumps({'arm': args.arm, 'status': assessment['status'], 'files': len(captured),
    'bytes': sum(row['bytes'] for row in captured.values()), 'qualification': 'M3_HOLD'}))
