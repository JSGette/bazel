"""Package fixed-executable evidence with clearly labeled later-source and Go context."""
from pathlib import Path
import hashlib
import json
import zipfile

root = Path(__file__).resolve().parent.parent
out, results = root / 'outputs', root / 'work/results'
destination = out / 'SkyWalker-a6fbcd6e-evidence.zip'
sources = {}
for folder in (
    'skywalker-paging/paging43-full-focused', 'skywalker-paging/paging43-regression',
    'skywalker-paging/paging43-package', 'skywalker-paging/a6fbcd6e-dual-zero-evidence-r2',
    'skywalker-paging/244bc474-dual-zero-failure-v2',
    'skywalker-paging/paging46-full-focused', 'skywalker-paging/paging46-regression',
    'skywalker-paging/paging47-python-protocol',
    'skywalker-m3-tests/candidate-244bc474-action-zero-inventory-evidence'):
    for path in (results / folder).rglob('*'):
        if path.is_file() and '__pycache__' not in path.parts:
            sources[path.relative_to(results).as_posix()] = path
for name in (
    'paging43-binary.json', 'paging43-commit.json', 'paging43-overlay-verification.json',
    'paging43-git-mirror-verification.json', 'native-paging-a6fbcd6e-restore-assessment.json',
    'paging46-commit.json', 'paging46-overlay-verification.json', 'paging46-git-mirror-verification.json',
    'paging46-unique-validation.json', 'paging47-commit.json', 'paging47-overlay-verification.json',
    'paging47-git-mirror-verification.json'):
    sources['skywalker-paging/' + name] = results / 'skywalker-paging' / name
for name in ('skywalker-runtime-relocation.json', 'skywalker-runtime-relocation-fsck.json',
             'skywalker-runtime-storage-devices.json'):
    sources['storage/' + name] = results / name
sources['build-provenance.json'] = out / 'SkyWalker-a6fbcd6e-build-provenance.json'
sources['milestone-status-at-capture.json'] = out / 'SkyWalker-status.json'
sources['candidate-snapshot.json'] = root / 'work/build-snapshots/paging43/candidate-snapshot.json'
hashes = {}
with zipfile.ZipFile(destination, 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
    for name, path in sorted(sources.items()):
        data = path.read_bytes()
        hashes[name] = hashlib.sha256(data).hexdigest()
        archive.writestr(name, data)
    archive.writestr('evidence-sha256.json', json.dumps(hashes, indent=2) + '\n')
    archive.writestr('scope.json', json.dumps({
        'binary_revision': 'a6fbcd6e69804ed2790bc2cd30c59964027ea16c',
        'binary_validation': '356 focused / 2051 broad / 2176 unique JUnit cases, eight standard executable checks, six dual-zero native build stages.',
        'separate_context': 'Go inventory is actual 244bc474 action-only evidence. Later invocation-controller tests are f43fd54e source; protocol tests are c011bcd1 source. Neither is relabeled as this binary.',
        'failure_preserved': '244bc474 cold-package native NPE remains in its original failure bundle.',
        'storage': 'Dual-zero replay used original C runtime. Standard a6 controls ran after verified relocation to E NVMe. No economics comparison.',
        'M0_through_M3_complete': False, 'performance_claim': False,
        'replay': 'Re-register unused output paths and pinned inputs/binaries before replay. Never overwrite recorded runs.'}, indent=2) + '\n')
with zipfile.ZipFile(destination) as archive:
    assert archive.testzip() is None
    for name, digest in hashes.items():
        assert hashlib.sha256(archive.read(name)).hexdigest() == digest
with destination.open('rb') as stream:
    digest = hashlib.file_digest(stream, 'sha256').hexdigest()
checksum_path = out / 'SkyWalker-a6fbcd6e-SHA256.json'
checksums = json.loads(checksum_path.read_text())
checksums[destination.name] = {'sha256': digest, 'bytes': destination.stat().st_size}
checksum_path.write_text(json.dumps(checksums, indent=2) + '\n')
print(json.dumps({'archive': str(destination), 'files': len(hashes), 'sha256': digest,
                  'bytes': destination.stat().st_size, 'integrity': 'PASS'}))
