"""Capture a committed frozen validation executable without replacing a packaged deliverable."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('snapshot')
args = parser.parse_args()
assert re.fullmatch(r'paging[0-9]+', args.snapshot)
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
evidence = work / 'results/skywalker-paging'
commit_path = evidence / (args.snapshot + '-commit.json')
commit = json.loads(commit_path.read_text())
assert commit['snapshot'] == args.snapshot and re.fullmatch(r'[0-9a-f]{40}', commit['revision'])
manifest_path = work / 'build-snapshots' / args.snapshot / 'candidate-snapshot.json'
manifest = json.loads(manifest_path.read_text())
mirror = Path('/mnt/skywalker-20261113/candidate-source')

def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

assert sha(manifest_path) == commit['snapshot_manifest_sha256']
assert all(sha(mirror / path) == digest for path, digest in manifest['files'].items())
verification_path = evidence / (args.snapshot + '-git-mirror-verification.json')
verification = json.loads(verification_path.read_text())
assert verification['revision'] == commit['revision'] and not verification['substantive_source_mismatches']
log = evidence / (args.snapshot + '-binary-build.log')
assert 'Build completed successfully' in log.read_text()
source = Path('/home/jgett/skywalker-validation-20261114/output-base/execroot/_main/bazel-out/k8-fastbuild/bin/src/bazel-dev').resolve(strict=True)
folder = Path('/home/jgett/skywalker-binaries-20261114')
folder.mkdir(exist_ok=True)
assert folder.resolve(strict=True) == folder and not folder.is_symlink()
binary = folder / ('skywalker-' + commit['revision'][:8] + '-linux-x86_64')
record_path = evidence / (args.snapshot + '-binary.json')
assert not binary.exists() and not record_path.exists()
with source.open('rb') as incoming, binary.open('xb') as output:
    shutil.copyfileobj(incoming, output, 1 << 20)
binary.chmod(0o555)
assert sha(source) == sha(binary)
record = {
    'revision': commit['revision'], 'tree': commit['tree'], 'snapshot': args.snapshot,
    'binary': str(binary), 'binary_sha256': sha(binary), 'binary_bytes': binary.stat().st_size,
    'build_log': str(log), 'build_log_sha256': sha(log),
    'commit_proof': str(commit_path), 'commit_proof_sha256': sha(commit_path),
    'source_verification': str(verification_path), 'source_verification_sha256': sha(verification_path),
    'snapshot_manifest_sha256': sha(manifest_path), 'performance_claim': False,
    'scope': 'Fresh validation binary only; packaged executable and M0-M3 qualification unchanged',
}
with record_path.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
print(json.dumps(record))
