"""Bundle checkpoint36 tests/replays without relabeling later prototype results."""
from pathlib import Path
import hashlib
import json
import zipfile

root = Path(__file__).resolve().parent.parent
results, out = root / 'work/results', root / 'outputs'
destination = out / 'SkyWalker-c0a5c4c4-evidence.zip'
assert not destination.exists()
sources = {}
for name in ('skywalker-paging/paging36-full-focused', 'skywalker-paging/paging36-regression',
             'skywalker-m3-tests/candidate-c0a5c4c4-tree-zero-evidence',
             'skywalker-m3-tests/candidate-c0a5c4c4-tree-zero-toolchain-attestation',
             'skywalker-m3-tests/upstream-v2-toolchain-attestation',
             'skywalker-m3-tests/frozen-harness-2ff10938-v2'):
    for path in sorted((results / name).rglob('*')):
        if path.is_file() and '__pycache__' not in path.parts:
            sources[str(path.relative_to(results)).replace('\\', '/')] = path
for name in ('paging36-binary.json', 'paging36-commit.json', 'paging36-overlay-verification.json',
             'paging36-git-mirror-verification.json', 'native-paging-c0a5c4c4-restore-assessment.json'):
    sources['skywalker-paging/' + name] = results / 'skywalker-paging' / name
for name in ('candidate-c0a5c4c4-tree-action-paging-zero-v2-prepared.json',
             'candidate-c0a5c4c4-toolchain-comparison.json',
             'tree-paging-forced-zero-replay-template.json'):
    sources['skywalker-m3-tests/' + name] = results / 'skywalker-m3-tests' / name
sources['build-provenance.json'] = out / 'SkyWalker-c0a5c4c4-build-provenance.json'
sources['milestone-status-at-capture.json'] = out / 'SkyWalker-status.json'
sources['candidate-snapshot.json'] = root / 'work/build-snapshots/paging36/candidate-snapshot.json'
hashes = {}
with zipfile.ZipFile(destination, 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
    for name, path in sorted(sources.items()):
        data = path.read_bytes()
        hashes[name] = hashlib.sha256(data).hexdigest()
        archive.writestr(name, data)
    archive.writestr('evidence-sha256.json', json.dumps(hashes, indent=2) + '\n')
    archive.writestr('scope.json', json.dumps({
        'source_revision': 'c0a5c4c48e95349e6c477799171d20549b38876f',
        'scope': 'Snapshot36 native suites, eight executable replay checks, actual cgo/runfiles tree-paging replay and toolchain comparison.',
        'M0_through_M3_complete': False, 'performance_claim': False,
        'unique_junit_cases': 2125,
        'full_native_replays': 'Retained in task runtime; compact manifests/results/progress guard bundled.',
        'historical_cgo_manifests': 'Frozen original harness includes earlier 2ff10938 registrations; use the separately bound c0a5c4c4 registration for this evidence.',
        'post_checkpoint_status': 'Milestone status explicitly distinguishes uncommitted work excluded from this executable.',
        'replay': 'Re-register unused owned paths and attest pinned binaries/sources before replay; recorded runs must not be overwritten.'}, indent=2) + '\n')
with zipfile.ZipFile(destination) as archive:
    assert archive.testzip() is None
    for name, digest in hashes.items():
        assert hashlib.sha256(archive.read(name)).hexdigest() == digest, name
with destination.open('rb') as stream:
    digest = hashlib.file_digest(stream, 'sha256').hexdigest()
checksum_path = out / 'SkyWalker-c0a5c4c4-SHA256.json'
checksums = json.loads(checksum_path.read_text())
checksums[destination.name] = {'sha256': digest, 'bytes': destination.stat().st_size}
checksum_path.write_text(json.dumps(checksums, indent=2) + '\n')
print(json.dumps({'archive': str(destination), 'files': len(hashes), 'sha256': digest,
                  'bytes': destination.stat().st_size, 'archive_integrity': 'PASS'}))
