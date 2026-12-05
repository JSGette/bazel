"""Prepare an immutable six-cell edit registration; execute no native workload."""
import argparse
import datetime
from pathlib import Path
import re
import shutil
import subprocess
import sys

from prepare_normalizer_reuse import WORK, FILES as REUSE_FILES, sha, read, dump

REUSE = WORK / 'results/skywalker-m3-normalizer-reuse/d7265b43-v1/frozen'
REUSE_SHA = 'bb105c6cbd14ee8a552d1cdc95d914a147108afe1904038cc987c8065e86cf57'
SEED = WORK / 'results/skywalker-m3-normalizer-warm/f862b1ba-v1/frozen'
NEW_FILES = ('m3_normalizer_edits.py', 'test_m3_normalizer_edits.py',
             'm3-normalizer-edits-v1-template.json')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def binary_proof(record, snapshot):
    """Validate the existing native binary/source checkpoint, without rebuilding it."""
    binary = read(record)
    require(binary['snapshot'] == snapshot, 'Binary snapshot differs')
    executable = Path(binary['binary'])
    require(executable.is_absolute() and executable.resolve() == executable
            and executable.stat().st_size == binary['binary_bytes']
            and sha(executable) == binary['binary_sha256'], 'Binary bytes differ')
    for field in ('build_log', 'commit_proof', 'source_verification'):
        require(sha(binary[field]) == binary[field + '_sha256'], 'Binary proof changed: ' + field)
    commit, verification = read(binary['commit_proof']), read(binary['source_verification'])
    require(commit['revision'] == verification['revision'] == binary['revision']
            and commit['tree'] == binary['tree'] and commit['snapshot'] == snapshot,
            'Commit/mirror identity differs')
    require(not verification['substantive_source_mismatches'], 'Source mirror differs')
    require('Build completed successfully' in Path(binary['build_log']).read_text(), 'Binary build did not pass')
    source = WORK / 'build-snapshots' / snapshot / 'candidate-snapshot.json'
    require(sha(source) == binary['snapshot_manifest_sha256'] == commit['snapshot_manifest_sha256'],
            'Frozen source manifest differs')
    return binary, source


def checked(argv, directory, destination):
    with destination.open('x', encoding='utf-8') as output:
        result = subprocess.run(argv, cwd=directory, stdout=output, stderr=subprocess.STDOUT)
    require(result.returncode == 0, 'Frozen preparation/check failed; preserve ' + str(destination))


def prepare(snapshot, evidence, namespace, reviewed_sources, reviewed_sha256):
    require(sys.platform == 'linux' and re.fullmatch(r'paging[0-9]+', snapshot),
            'Linux preparation requires an exact paging snapshot')
    require(evidence.is_absolute() and evidence.resolve() == evidence
            and evidence.is_relative_to(WORK / 'results/skywalker-m3-normalizer-edits')
            and not evidence.exists(), 'Evidence path is unsafe or reused')
    require(namespace.is_absolute() and namespace.resolve() == namespace and not namespace.exists()
            and namespace.parent.parent == Path('/home/jgett')
            and namespace.parent.name.startswith('skywalker-m3-normalizer-edits-'),
            'Run namespace is unsafe or reused')
    require(sha(reviewed_sources) == reviewed_sha256, 'Reviewed runtime record changed')
    reviewed = read(reviewed_sources)
    require(reviewed['status'] == 'REVIEWED_FOR_FREEZE' and set(reviewed['files']) == set(NEW_FILES),
            'Reviewed runtime file set differs')
    require(sha(REUSE / 'bundle-sha256.json') == REUSE_SHA, 'Reuse dependency bundle changed')
    old = read(REUSE / 'bundle-sha256.json')['files']
    for relative, digest in old.items():
        path = REUSE / relative
        require(not Path(relative).is_absolute() and '..' not in Path(relative).parts
                and not path.is_symlink() and path.resolve().is_relative_to(REUSE)
                and sha(path) == digest, 'Reuse dependency changed: ' + relative)
    require({p.relative_to(REUSE).as_posix() for p in REUSE.rglob('*') if p.is_file()}
            == set(old) | {'bundle-sha256.json'}, 'Unregistered reuse member')
    source_runtime = WORK / 'skywalker/scripts/skywalker'
    pins = {name: sha(REUSE / name) for name in REUSE_FILES}
    pins.update({name: sha(source_runtime / name) for name in NEW_FILES})
    require(all(pins[name] == reviewed['files'][name] for name in NEW_FILES), 'Runtime bytes differ from review')
    record = WORK / 'results/skywalker-paging' / (snapshot + '-binary.json')
    record_bytes, record_sha = record.read_bytes(), sha(record)
    binary, source_manifest = binary_proof(record, snapshot)
    require(sha(record) == record_sha, 'Binary record changed during preparation')

    frozen = evidence / 'frozen'
    frozen.mkdir(parents=True, exist_ok=False)
    for name, digest in pins.items():
        shutil.copyfile((source_runtime if name in NEW_FILES else REUSE) / name, frozen / name)
        require(sha(frozen / name) == digest, 'Runtime changed while copying: ' + name)
    (frozen / 'candidate-binary.json').write_bytes(record_bytes)
    require(sha(frozen / 'candidate-binary.json') == record_sha, 'Frozen binary record differs')
    provenance = frozen / 'provenance'
    provenance.mkdir()
    proof_inputs = {}
    for field in ('build_log', 'commit_proof', 'source_verification'):
        source = Path(binary[field])
        target = provenance / (field + source.suffix)
        shutil.copyfile(source, target)
        require(sha(source) == sha(target) == binary[field + '_sha256'], 'Proof changed during copy')
        proof_inputs[field] = {'original_path': str(source), 'frozen_path': target.relative_to(frozen).as_posix(),
                               'sha256': sha(target)}
    for source, name, digest in ((source_manifest, 'candidate-snapshot.json', binary['snapshot_manifest_sha256']),
                                (reviewed_sources, 'reviewed-runtime.json', reviewed_sha256)):
        shutil.copyfile(source, provenance / name)
        require(sha(provenance / name) == digest, 'Frozen provenance differs')
    for helper in (Path(__file__).resolve(), WORK / 'prepare_normalizer_reuse.py'):
        shutil.copyfile(helper, frozen / helper.name)
        require(sha(helper) == sha(frozen / helper.name), 'Preparation helper changed')
    registration = frozen / 'registration.json'
    checked([sys.executable, '-B', str(frozen / 'm3_normalizer_edits.py'), 'prepare',
             '--namespace', str(namespace), '--candidate-provenance', str(frozen / 'candidate-binary.json'),
             '--seed-bundle', str(SEED), '--output', str(registration)], frozen, evidence / 'runner-prepare.json')
    manifest = read(registration)
    require(manifest['runtime_files'] == pins and manifest['namespace'] == str(namespace)
            and manifest['candidate']['provenance'] == {
                'path': str(frozen / 'candidate-binary.json'), 'sha256': record_sha}, 'Generated registration differs')
    dump(frozen / 'preparation.json', {
        'registered_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'status': 'REGISTERED_NOT_EXECUTED', 'binary_snapshot': snapshot,
        'binary_revision': binary['revision'], 'binary_record_sha256': record_sha,
        'registration_sha256': sha(registration), 'proof_inputs': proof_inputs,
        'runtime_review_sha256': reviewed_sha256, 'runtime_files': pins,
        'reuse_bundle': {'path': str(REUSE), 'sha256': REUSE_SHA},
        'scope': 'Six toplevel source-edit cells. Both upstream differentials must be sealed before candidates. '
                 'No native execution, performance, semantic graph persistence or M3 completion claim.',
        'run_admission': 'Serial execution only after unrelated native/workload jobs are idle.'})
    dump(frozen / 'bundle-sha256.json', {'files': {
        path.relative_to(frozen).as_posix(): sha(path) for path in sorted(frozen.rglob('*')) if path.is_file()}})
    checked([sys.executable, '-B', '-m', 'unittest', '-v', 'test_m3_normalizer_reuse', 'test_m3_normalizer_edits'],
            frozen, evidence / 'harness-tests.log')
    checked([sys.executable, '-B', str(frozen / 'm3_normalizer_edits.py'), 'run', '--manifest', str(registration),
             '--sha256', sha(registration), '--case', 'local-upstream', '--check'],
            frozen, evidence / 'registration-check.json')
    require(not namespace.exists(), 'Preparation unexpectedly created a run namespace')
    return {'status': 'PREPARED_NOT_EXECUTED', 'registration': str(registration),
            'sha256': sha(registration), 'bundle_sha256': sha(frozen / 'bundle-sha256.json'),
            'cases': manifest['cases']}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot')
    parser.add_argument('evidence', type=Path)
    parser.add_argument('namespace', type=Path)
    parser.add_argument('--reviewed-sources', type=Path, required=True)
    parser.add_argument('--reviewed-sha256', required=True)
    args = parser.parse_args()
    import json
    print(json.dumps(prepare(args.snapshot, args.evidence, args.namespace,
                             args.reviewed_sources, args.reviewed_sha256)))


if __name__ == '__main__':
    main()
