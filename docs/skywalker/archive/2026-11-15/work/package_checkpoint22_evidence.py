"""Bundle verified checkpoint evidence with explicit source/runtime provenance."""
from pathlib import Path
import hashlib
import json
import zipfile

root = Path(__file__).resolve().parent.parent
results, out = root / 'work/results', root / 'outputs'
dest = out / 'SkyWalker-2ff10938-evidence.zip'
assert not dest.exists()
sources = {}
for name in ('skywalker-paging/paging22', 'skywalker-paging/paging22-regression',
             'skywalker-m3-tests/candidate-2ff10938-v2-evidence-verified',
             'skywalker-m3-tests/frozen-harness-2ff10938-v2',
             'skywalker-m3-tests/upstream-v2-toolchain-attestation',
             'skywalker-m3-tests/release-v2-toolchain-attestation',
             'skywalker-m3-tests/candidate-2ff10938-ordinary-v2-toolchain-attestation',
             'skywalker-m3-tests/candidate-2ff10938-action-paging-zero-v2-toolchain-attestation',
             'skywalker-m3-normalizer/native-results-2ff10938',
             'skywalker-m3-normalizer/frozen-harness-2ff10938-r2'):
    for path in sorted((results / name).rglob('*')):
        if path.is_file() and '__pycache__' not in path.parts:
            sources[str(path.relative_to(results)).replace('\\', '/')] = path
for name in ('paging22-binary.json', 'paging22-commit.json', 'paging22-overlay-verification.json',
             'paging22-git-mirror-verification.json', 'native-lifetime-proof-snapshot22.json',
             'native-paging-2ff10938-restore-assessment.json'):
    sources['skywalker-paging/' + name] = results / 'skywalker-paging' / name
for name in ('upstream-v2-strict-oracle.json', 'release-v2-strict-oracle.json',
             'v2-toolchain-comparison.json', 'harness-review.json'):
    sources['skywalker-m3-tests/' + name] = results / 'skywalker-m3-tests' / name
sources['build-provenance.json'] = out / 'SkyWalker-2ff10938-build-provenance.json'
sources['milestone-status-at-capture.json'] = out / 'SkyWalker-status.json'
hashes = {}
with zipfile.ZipFile(dest, 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
    for name, path in sorted(sources.items()):
        data = path.read_bytes()
        hashes[name] = hashlib.sha256(data).hexdigest()
        archive.writestr(name, data)
    archive.writestr('evidence-sha256.json', json.dumps(hashes, indent=2) + '\n')
    archive.writestr('scope.json', json.dumps({
        'source_revision': '2ff10938d46187dcf2d20748272236ad604ac81f',
        'scope': 'Checkpoint22 native tests and executable evidence, cgo/runfiles and Datadog normalizer capability.',
        'M0_through_M3_complete': False, 'performance_claim': False,
        'full_native_replay_directories': 'Retained in task runtime; compact replay summary and progress guard are bundled.',
        'post_checkpoint_components': 'Status mentions subsequent work explicitly excluded from checkpoint22 binary.',
        'test_replay': 'Frozen harnesses include historical absolute paths; re-register new owned paths and verify pinned source inputs before a fresh run.'}, indent=2) + '\n')
with zipfile.ZipFile(dest) as archive:
    assert archive.testzip() is None
    for name, digest in hashes.items():
        assert hashlib.sha256(archive.read(name)).hexdigest() == digest, name
with dest.open('rb') as stream:
    digest = hashlib.file_digest(stream, 'sha256').hexdigest()
checksums_path = out / 'SkyWalker-2ff10938-SHA256.json'
checksums = json.loads(checksums_path.read_text())
checksums[dest.name] = {'sha256': digest, 'bytes': dest.stat().st_size}
checksums_path.write_text(json.dumps(checksums, indent=2) + '\n')
print(json.dumps({'archive': str(dest), 'files': len(hashes), 'sha256': digest,
                  'bytes': dest.stat().st_size, 'archive_integrity': 'PASS'}))
