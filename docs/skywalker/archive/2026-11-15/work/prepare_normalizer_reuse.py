"""Freeze the reviewed reuse harness and twelve-case registration; execute no workload."""
import argparse
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
FILES = ('benchmark.py', 'm3_normalizer.py', 'm3_normalizer_warm.py', 'workload_commands.py',
         'workload_cache.py', 'm3_normalizer_reuse.py', 'test_m3_normalizer_reuse.py',
         'm3-normalizer-reuse-v1-template.json')
REVIEWED = {
    'm3_normalizer_reuse.py': '28402da430ce7131c22ca310fc1fb41dc84e9a0a156dec4e9ef53b20fef34cf4',
    'test_m3_normalizer_reuse.py': '2622d778e6a12e70193d53015a74e2917a7a282c3cbaae8e060583fbaabf5139',
    'm3-normalizer-reuse-v1-template.json': '5c5d0419cc8d81c2b8a93a1637a9d6a7c13a91af51a6fd925b0fc9bb6fe9b458',
}


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    return json.loads(Path(path).read_text())


def dump(path, value):
    with path.open('x') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot')
    parser.add_argument('evidence', type=Path)
    parser.add_argument('namespace', type=Path)
    args = parser.parse_args()
    if not __debug__:
        raise RuntimeError('Preparation guards require ordinary Python, without -O')
    assert sys.platform == 'linux'
    assert re.fullmatch(r'paging[0-9]+', args.snapshot)
    assert args.evidence.is_absolute() and args.evidence.resolve() == args.evidence and not args.evidence.exists()
    assert args.evidence.is_relative_to(WORK / 'results/skywalker-m3-normalizer-reuse')
    assert args.namespace.is_absolute() and args.namespace.resolve() == args.namespace and not args.namespace.exists()
    assert args.namespace.parent.parent == Path('/home/jgett')
    assert args.namespace.parent.name.startswith('skywalker-m3-normalizer-reuse-')
    record = WORK / 'results/skywalker-paging' / (args.snapshot + '-binary.json')
    record_bytes = record.read_bytes()
    record_sha = hashlib.sha256(record_bytes).hexdigest()
    binary = json.loads(record_bytes)
    assert binary['snapshot'] == args.snapshot
    assert Path(binary['binary']).stat().st_size == binary['binary_bytes']
    assert sha(binary['binary']) == binary['binary_sha256']
    for field in ('build_log', 'commit_proof', 'source_verification'):
        assert sha(binary[field]) == binary[field + '_sha256']
    commit, verification = read(binary['commit_proof']), read(binary['source_verification'])
    assert commit['revision'] == verification['revision'] == binary['revision']
    assert commit['tree'] == binary['tree'] and commit['snapshot'] == args.snapshot
    snapshot_manifest = WORK / 'build-snapshots' / args.snapshot / 'candidate-snapshot.json'
    assert sha(snapshot_manifest) == binary['snapshot_manifest_sha256'] == commit['snapshot_manifest_sha256']
    assert not verification['substantive_source_mismatches']
    assert 'Build completed successfully' in Path(binary['build_log']).read_text()
    sources = WORK / 'skywalker/scripts/skywalker'
    pins = {name: sha(sources / name) for name in FILES}
    assert all(pins[name] == expected for name, expected in REVIEWED.items())
    frozen = args.evidence / 'frozen'
    frozen.mkdir(parents=True, exist_ok=False)
    for name in FILES:
        shutil.copyfile(sources / name, frozen / name)
        assert sha(frozen / name) == pins[name]
    assert sha(record) == record_sha
    (frozen / 'candidate-binary.json').write_bytes(record_bytes)
    provenance = frozen / 'provenance'
    provenance.mkdir()
    proof_inputs = {}
    for field in ('build_log', 'commit_proof', 'source_verification'):
        source = Path(binary[field])
        target = provenance / source.name
        shutil.copyfile(source, target)
        assert sha(source) == sha(target) == binary[field + '_sha256']
        proof_inputs[field] = {'original_path': str(source),
                              'frozen_path': target.relative_to(frozen).as_posix(), 'sha256': sha(target)}
    shutil.copyfile(snapshot_manifest, provenance / 'candidate-snapshot.json')
    assert sha(snapshot_manifest) == sha(provenance / 'candidate-snapshot.json') == binary['snapshot_manifest_sha256']
    proof_inputs['snapshot_manifest'] = {'original_path': str(snapshot_manifest),
        'frozen_path': 'provenance/candidate-snapshot.json', 'sha256': binary['snapshot_manifest_sha256']}
    shutil.copyfile(__file__, frozen / Path(__file__).name)
    manifest = read(frozen / 'm3-normalizer-reuse-v1-template.json')
    manifest['namespace'] = str(args.namespace)
    manifest['candidate'] = {key: binary[key] for key in ('revision', 'binary', 'binary_sha256')}
    manifest['candidate']['provenance'] = {
        'path': str(frozen / 'candidate-binary.json'), 'sha256': sha(frozen / 'candidate-binary.json')}
    manifest['runtime_files'] = pins
    registration = frozen / 'registration.json'
    dump(registration, manifest)
    dump(frozen / 'preparation.json', {
        'registered_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'status': 'REGISTERED_NOT_EXECUTED', 'binary_snapshot': args.snapshot,
        'binary_revision': binary['revision'], 'registration_sha256': sha(registration),
        'binary_record_sha256': record_sha, 'proof_inputs': proof_inputs,
        'runtime_sources': {name: {'path': str(sources / name), 'sha256': pin,
            'scope': 'Reviewed pending harness source, frozen independently of executable revision'
                     if name in REVIEWED else 'Existing harness dependency, independently content-pinned'}
            for name, pin in pins.items()},
        'scope': 'Twelve finite normalizer reuse capability cases; no semantic graph persistence, performance or M3 completion claim',
        'run_admission': 'Root schedules cases serially after other native and workload jobs are idle',
    })
    dump(frozen / 'bundle-sha256.json', {'files': {
        path.relative_to(frozen).as_posix(): sha(path) for path in sorted(frozen.rglob('*')) if path.is_file()}})
    # Validate the exact frozen runtime independently of the repository's future edits.
    with (args.evidence / 'harness-tests.log').open('x') as output:
        checked = subprocess.run([sys.executable, '-B', '-m', 'unittest', '-v',
                                  'test_m3_normalizer_reuse'], cwd=frozen, stdout=output, stderr=subprocess.STDOUT)
    assert checked.returncode == 0, 'frozen harness validation failed; preserve this preparation'
    with (args.evidence / 'registration-check.json').open('x') as output:
        checked = subprocess.run([sys.executable, '-B', str(frozen / 'm3_normalizer_reuse.py'),
            str(registration), '--sha256', sha(registration), '--case', manifest['cases'][0], '--check'],
            cwd=frozen, stdout=output)
    assert checked.returncode == 0, 'registration preflight failed; execute no workload'
    assert not args.namespace.exists()
    print(json.dumps({'status': 'PREPARED_NOT_EXECUTED', 'registration': str(registration),
                      'sha256': sha(registration), 'bundle_sha256': sha(frozen / 'bundle-sha256.json'),
                      'cases': manifest['cases']}))


if __name__ == '__main__':
    main()
