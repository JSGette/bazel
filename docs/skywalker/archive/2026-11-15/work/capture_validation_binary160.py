"""Capture a new validation executable; never replace the packaged deliverable."""
import hashlib
import json
from pathlib import Path
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
evidence = work / 'results/skywalker-paging'
commit_path = evidence / 'paging160-commit.json'
commit = json.loads(commit_path.read_text())
assert commit['revision'] == 'f862b1ba782f48a734f89d849104ee4006335ae5'
manifest_path = work / 'build-snapshots/paging160/candidate-snapshot.json'
manifest = json.loads(manifest_path.read_text())
mirror = Path('/mnt/skywalker-20261113/candidate-source')
def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()
assert sha(manifest_path) == commit['snapshot_manifest_sha256']
assert all(sha(mirror / path) == digest for path, digest in manifest['files'].items())
verification_path = evidence / 'paging160-git-mirror-verification.json'
verification = json.loads(verification_path.read_text())
assert verification['revision'] == commit['revision'] and not verification['substantive_source_mismatches']
log = evidence / 'paging160-binary-build.log'
assert 'Build completed successfully' in log.read_text()
source = Path('/home/jgett/skywalker-validation-20261114/output-base/execroot/_main/bazel-out/k8-fastbuild/bin/src/bazel-dev').resolve(strict=True)
folder = Path('/home/jgett/skywalker-binaries-20261114')
folder.mkdir(exist_ok=True)
assert folder.resolve(strict=True) == folder and not folder.is_symlink()
binary = folder / 'skywalker-f862b1ba-linux-x86_64'
with source.open('rb') as incoming, binary.open('xb') as output:
    shutil.copyfileobj(incoming, output, 1 << 20)
binary.chmod(0o555)
assert sha(source) == sha(binary)
record = {
    'revision': commit['revision'], 'tree': commit['tree'], 'snapshot': 'paging160',
    'binary': str(binary), 'binary_sha256': sha(binary), 'binary_bytes': binary.stat().st_size,
    'build_log': str(log), 'build_log_sha256': sha(log),
    'commit_proof': str(commit_path), 'commit_proof_sha256': sha(commit_path),
    'source_verification': str(verification_path), 'source_verification_sha256': sha(verification_path),
    'snapshot_manifest_sha256': sha(manifest_path), 'performance_claim': False,
    'scope': 'Fresh validation binary only; packaged executable and M0-M3 qualification unchanged',
}
with (evidence / 'paging160-binary.json').open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
print(json.dumps(record))
