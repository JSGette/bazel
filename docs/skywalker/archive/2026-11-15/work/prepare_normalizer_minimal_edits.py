"""Prepare an immutable six-cell minimal-edit registration; execute no native workload."""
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
OLD_FILES = ('benchmark.py', 'm3_normalizer.py', 'm3_normalizer_warm.py', 'workload_commands.py',
             'workload_cache.py', 'm3_normalizer_reuse.py', 'test_m3_normalizer_reuse.py',
             'm3-normalizer-reuse-v1-template.json', 'm3_normalizer_edits.py',
             'test_m3_normalizer_edits.py', 'm3-normalizer-edits-v1-template.json')


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, 'Duplicate proof field: ' + key)
            result[key] = value
        return result
    return json.loads(Path(path).read_bytes(), object_pairs_hook=unique,
                      parse_constant=lambda value: (_ for _ in ()).throw(ValueError(value)))


def dump(path, value):
    with Path(path).open('x', encoding='utf-8') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')


HISTORICAL = WORK / 'results/skywalker-m3-normalizer-edits/d7265b43-v1/frozen'
HISTORICAL_SHA = '62f549a9da1e10b277c8670dd5aea7a6007f5f7230b4415b1e1817aa05faba65'
SEED = WORK / 'results/skywalker-m3-normalizer-warm/f862b1ba-v1/frozen'
NEW_FILES = ('m3_normalizer_minimal_edits.py', 'test_m3_normalizer_minimal_edits.py',
             'm3-normalizer-minimal-edits-v1-template.json')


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


def prepare(record, record_sha256, evidence, namespace, reviewed_sources, reviewed_sha256):
    require(record.is_absolute() and record.resolve() == record and not record.is_symlink()
            and sha(record) == record_sha256, 'Explicit binary record pin differs')
    snapshot = read(record)['snapshot']
    require(sys.platform == 'linux' and re.fullmatch(r'paging[0-9]+', snapshot),
            'Linux preparation requires an exact paging snapshot')
    require(evidence.is_absolute() and evidence.resolve() == evidence
            and evidence.is_relative_to(WORK / 'results/skywalker-m3-normalizer-minimal-edits')
            and not evidence.exists(), 'Evidence path is unsafe or reused')
    require(namespace.is_absolute() and namespace.resolve() == namespace and not namespace.exists()
            and namespace.parent.parent == Path('/home/jgett')
            and namespace.parent.name.startswith('skywalker-m3-normalizer-minimal-edits-'),
            'Run namespace is unsafe or reused')
    require(sha(reviewed_sources) == reviewed_sha256, 'Reviewed runtime record changed')
    reviewed = read(reviewed_sources)
    require(reviewed['status'] == 'REVIEWED_FOR_FREEZE' and set(reviewed['files']) == set(NEW_FILES),
            'Reviewed runtime file set differs')
    require(sha(HISTORICAL / 'bundle-sha256.json') == HISTORICAL_SHA, 'Historical edit dependency bundle changed')
    old = read(HISTORICAL / 'bundle-sha256.json')['files']
    for relative, digest in old.items():
        path = HISTORICAL / relative
        require(not Path(relative).is_absolute() and '..' not in Path(relative).parts
                and not path.is_symlink() and path.resolve().is_relative_to(HISTORICAL)
                and sha(path) == digest, 'Historical edit dependency changed: ' + relative)
    require({p.relative_to(HISTORICAL).as_posix() for p in HISTORICAL.rglob('*') if p.is_file()}
            == set(old) | {'bundle-sha256.json'}, 'Unregistered historical edit member')
    source_runtime = WORK / 'skywalker/scripts/skywalker'
    pins = {name: sha(HISTORICAL / name) for name in OLD_FILES}
    pins.update({name: sha(source_runtime / name) for name in NEW_FILES})
    require(all(pins[name] == reviewed['files'][name] for name in NEW_FILES), 'Runtime bytes differ from review')
    record_bytes, record_sha = record.read_bytes(), sha(record)
    require(record_sha == record_sha256, 'Binary record changed before proof validation')
    binary, source_manifest = binary_proof(record, snapshot)
    require(sha(record) == record_sha, 'Binary record changed during preparation')

    frozen = evidence / 'frozen'
    frozen.mkdir(parents=True, exist_ok=False)
    for name, digest in pins.items():
        shutil.copyfile((source_runtime if name in NEW_FILES else HISTORICAL) / name, frozen / name)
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
    helper = Path(__file__).resolve()
    shutil.copyfile(helper, frozen / helper.name)
    require(sha(helper) == sha(frozen / helper.name), 'Preparation helper changed')
    registration = frozen / 'registration.json'
    checked([sys.executable, '-B', str(frozen / 'm3_normalizer_minimal_edits.py'), 'prepare',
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
        'historical_edits_bundle': {'path': str(HISTORICAL), 'sha256': HISTORICAL_SHA},
        'explicit_binary_record': {'path': str(record), 'sha256': record_sha256},
        'scope': 'Six four-invocation minimal source-edit cells with separately charged baseline retrieval. '
                 'Both NEW upstream differentials must be sealed before candidates; old candidate outputs are never an oracle. '
                 'No native execution, performance, semantic graph persistence or M3 completion claim.',
        'run_admission': 'Serial execution only after unrelated native/workload jobs are idle.'})
    dump(frozen / 'bundle-sha256.json', {'files': {
        path.relative_to(frozen).as_posix(): sha(path) for path in sorted(frozen.rglob('*')) if path.is_file()}})
    checked([sys.executable, '-B', '-m', 'unittest', '-v', 'test_m3_normalizer_reuse', 'test_m3_normalizer_edits', 'test_m3_normalizer_minimal_edits'],
            frozen, evidence / 'harness-tests.log')
    checked([sys.executable, '-B', str(frozen / 'm3_normalizer_minimal_edits.py'), 'run', '--manifest', str(registration),
             '--sha256', sha(registration), '--case', 'local-upstream', '--check'],
            frozen, evidence / 'registration-check.json')
    require(not namespace.exists(), 'Preparation unexpectedly created a run namespace')
    return {'status': 'PREPARED_NOT_EXECUTED', 'registration': str(registration),
            'sha256': sha(registration), 'bundle_sha256': sha(frozen / 'bundle-sha256.json'),
            'cases': manifest['cases']}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('candidate_record', type=Path)
    parser.add_argument('--candidate-record-sha256', required=True)
    parser.add_argument('evidence', type=Path)
    parser.add_argument('namespace', type=Path)
    parser.add_argument('--reviewed-sources', type=Path, required=True)
    parser.add_argument('--reviewed-sha256', required=True)
    args = parser.parse_args()
    print(json.dumps(prepare(args.candidate_record, args.candidate_record_sha256, args.evidence, args.namespace,
                             args.reviewed_sources, args.reviewed_sha256)))


if __name__ == '__main__':
    main()
