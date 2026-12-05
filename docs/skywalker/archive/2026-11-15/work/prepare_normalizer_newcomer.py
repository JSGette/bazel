"""Freeze six newcomer capability cells against reviewed runtime bytes; run no build."""
import argparse
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

from prepare_normalizer_reuse import WORK, FILES as REUSE_FILES, sha, read, dump

REUSE = WORK / 'results/skywalker-m3-normalizer-reuse/d7265b43-v1/frozen'
REUSE_SHA = 'bb105c6cbd14ee8a552d1cdc95d914a147108afe1904038cc987c8065e86cf57'
NEW_FILES = ('m3_normalizer_newcomer.py', 'test_m3_normalizer_newcomer.py',
             'm3-normalizer-newcomer-v1-template.json')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot')
    parser.add_argument('evidence', type=Path)
    parser.add_argument('namespace', type=Path)
    parser.add_argument('--reviewed-sources', type=Path, required=True)
    parser.add_argument('--reviewed-sha256', required=True)
    args = parser.parse_args()
    if not __debug__:
        raise RuntimeError('Preparation requires ordinary Python, without -O')
    assert sys.platform == 'linux' and re.fullmatch(r'paging[0-9]+', args.snapshot)
    assert sha(args.reviewed_sources) == args.reviewed_sha256
    reviewed = read(args.reviewed_sources)
    assert reviewed['status'] == 'REVIEWED_FOR_FREEZE' and set(reviewed['files']) == set(NEW_FILES)
    assert args.evidence.is_absolute() and args.evidence.resolve() == args.evidence
    assert args.evidence.is_relative_to(WORK / 'results/skywalker-m3-normalizer-newcomer')
    assert not args.evidence.exists()
    assert args.namespace.is_absolute() and args.namespace.resolve() == args.namespace
    assert args.namespace.parent.parent == Path('/home/jgett') and not args.namespace.exists()
    assert args.namespace.parent.name.startswith('skywalker-m3-normalizer-newcomer-')
    assert sha(REUSE / 'bundle-sha256.json') == REUSE_SHA
    for relative, digest in read(REUSE / 'bundle-sha256.json')['files'].items():
        path = REUSE / relative
        assert not Path(relative).is_absolute() and '..' not in Path(relative).parts
        assert path.resolve().is_relative_to(REUSE) and sha(path) == digest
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
    assert not verification['substantive_source_mismatches']
    assert 'Build completed successfully' in Path(binary['build_log']).read_text()
    snapshot = WORK / 'build-snapshots' / args.snapshot / 'candidate-snapshot.json'
    assert sha(snapshot) == binary['snapshot_manifest_sha256'] == commit['snapshot_manifest_sha256']
    sources = WORK / 'skywalker/scripts/skywalker'
    pins = {name: sha(REUSE / name) for name in REUSE_FILES}
    pins.update({name: sha(sources / name) for name in NEW_FILES})
    assert all(pins[name] == reviewed['files'][name] for name in NEW_FILES)
    frozen = args.evidence / 'frozen'
    frozen.mkdir(parents=True, exist_ok=False)
    for name, pin in pins.items():
        shutil.copyfile((sources if name in NEW_FILES else REUSE) / name, frozen / name)
        assert sha(frozen / name) == pin
    assert sha(record) == record_sha
    (frozen / 'candidate-binary.json').write_bytes(record_bytes)
    provenance = frozen / 'provenance'
    provenance.mkdir()
    proof_inputs = {}
    for field in ('build_log', 'commit_proof', 'source_verification'):
        path = Path(binary[field])
        target = provenance / path.name
        shutil.copyfile(path, target)
        assert sha(path) == sha(target) == binary[field + '_sha256']
        proof_inputs[field] = {'original_path': str(path),
            'frozen_path': target.relative_to(frozen).as_posix(), 'sha256': sha(target)}
    shutil.copyfile(snapshot, provenance / 'candidate-snapshot.json')
    assert sha(provenance / 'candidate-snapshot.json') == binary['snapshot_manifest_sha256']
    shutil.copyfile(args.reviewed_sources, provenance / 'reviewed-runtime.json')
    assert sha(provenance / 'reviewed-runtime.json') == args.reviewed_sha256
    for helper in (Path(__file__).resolve(), WORK / 'prepare_normalizer_reuse.py'):
        shutil.copyfile(helper, frozen / helper.name)
        assert sha(frozen / helper.name) == sha(helper)
    manifest = read(frozen / 'm3-normalizer-newcomer-v1-template.json')
    manifest['namespace'] = str(args.namespace)
    manifest['candidate'] = {key: binary[key] for key in ('revision', 'binary', 'binary_sha256')}
    manifest['candidate']['provenance'] = {'path': str(frozen / 'candidate-binary.json'),
                                         'sha256': sha(frozen / 'candidate-binary.json')}
    manifest['reuse_bundle'] = {'path': str(REUSE), 'sha256': REUSE_SHA}
    manifest['runtime_files'] = pins
    registration = frozen / 'registration.json'
    dump(registration, manifest)
    dump(frozen / 'preparation.json', {
        'registered_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'status': 'REGISTERED_NOT_EXECUTED', 'binary_snapshot': args.snapshot,
        'binary_revision': binary['revision'], 'binary_record_sha256': record_sha,
        'registration_sha256': sha(registration), 'proof_inputs': proof_inputs,
        'runtime_review_sha256': args.reviewed_sha256,
        'runtime_sources': {name: {'path': str((sources if name in NEW_FILES else REUSE) / name),
            'sha256': pin, 'scope': 'Reviewed independent harness' if name in NEW_FILES
                                 else 'Exact immutable twelve-case reuse dependency'} for name, pin in pins.items()},
        'scope': 'Six donor-to-newcomer action-cache attachment cases, no newcomer preparation build. '
                 'No semantic graph persistence, live-task sharing, heap, performance or M3 completion claim.',
        'run_admission': 'Serial execution only after unrelated native/workload jobs are idle.'})
    dump(frozen / 'bundle-sha256.json', {'files': {
        path.relative_to(frozen).as_posix(): sha(path) for path in sorted(frozen.rglob('*')) if path.is_file()}})
    with (args.evidence / 'harness-tests.log').open('x') as output:
        tested = subprocess.run([sys.executable, '-B', '-m', 'unittest', '-v',
            'test_m3_normalizer_reuse', 'test_m3_normalizer_newcomer'], cwd=frozen,
            stdout=output, stderr=subprocess.STDOUT)
    assert tested.returncode == 0, 'Frozen harness validation failed; preserve this preparation'
    with (args.evidence / 'registration-check.json').open('x') as output:
        checked = subprocess.run([sys.executable, '-B', str(frozen / 'm3_normalizer_newcomer.py'),
            str(registration), '--sha256', sha(registration), '--case', manifest['cases'][0], '--check'],
            cwd=frozen, stdout=output)
    assert checked.returncode == 0, 'Registration preflight failed; execute no workload'
    assert not args.namespace.exists()
    print(json.dumps({'status': 'PREPARED_NOT_EXECUTED', 'registration': str(registration),
        'sha256': sha(registration), 'bundle_sha256': sha(frozen / 'bundle-sha256.json'), 'cases': manifest['cases']}))


if __name__ == '__main__':
    main()
