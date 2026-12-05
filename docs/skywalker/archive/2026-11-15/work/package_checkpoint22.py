"""Package exact committed sources and the verified binary without staging concurrent edits."""
from pathlib import Path
import hashlib
import json
import subprocess
import tarfile

root = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
runtime = Path('/mnt/skywalker-20261113')
out = root / 'outputs'
evidence = root / 'work/results/skywalker-paging'
proof = json.loads((evidence / 'paging22-binary.json').read_text())
mirror = json.loads((evidence / 'paging22-git-mirror-verification.json').read_text())
base = '86c127470f4b0ab25a066788d8436e5cde1e9a0d'
revision = proof['revision']
assert revision == '2ff10938d46187dcf2d20748272236ad604ac81f'
assert not mirror['substantive_source_mismatches'] and mirror['revision'] == revision
git = ['/mnt/c/Program Files/Git/cmd/git.exe', '-C',
       r'C:\Users\jgett\Documents\Codex\2026-11-13\rea\work\skywalker']

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

binary = Path(proof['binary'])
assert sha(binary) == proof['binary_sha256']
patch = out / 'SkyWalker-2ff10938.patch'
archive = out / 'SkyWalker-2ff10938-linux-x86_64.tar.gz'
provenance_file = out / 'SkyWalker-2ff10938-build-provenance.json'
checksum_file = out / 'SkyWalker-2ff10938-SHA256.json'
assert not any(path.exists() for path in (patch, archive, provenance_file, checksum_file))
data = subprocess.check_output(git + ['diff', '--binary', '--full-index', base, revision])
with patch.open('xb') as stream:
    stream.write(data)
subprocess.run(['git', 'apply', '--check', str(patch)], cwd=runtime / 'baseline-source', check=True)
provenance = dict(proof,
    schema='skywalker-local-build-provenance-v2', source_base=base,
    source_revision=revision, source_tree=proof['tree'],
    source_scope='Exact immutable commit; subsequent shared worktree edits excluded',
    source_patch=patch.name, source_patch_sha256=sha(patch),
    build_mirror_verification=mirror,
    bootstrap_release='Bazel 9.3.2',
    bootstrap_sha256='2e14c55c298752d71e8a0bbd762665ffce5966c9ad00ec5d1a8b82a58e7bfa06',
    jdk='Zulu Java 25.0.4',
    validation={'focused_cases': 224, 'regression_cases': 2004,
                'strict_native_executable_checks': 8},
    build_usage=['./' + binary.name, 'build', '--noenforce_project_configs',
                 '--experimental_skywalker', '//your/package:target'],
    test_usage=['./' + binary.name, 'test', '--noenforce_project_configs',
                '--experimental_skywalker', '//your/package:explicit_test'],
    limitations=[
        'Experimental Linux x86_64 subset; M0-M3 gates remain incomplete.',
        'Native graph metadata and frontend owners are not bounded by the target window.',
        'Action paging is opt-in and uses a soft encoded-payload target, not a Java heap bound.',
        'Package/configured-target eviction probes are test-only; no automatic production pager.',
        'Test mode requires explicit positive main-repository test labels; suites, recursive selection, selection filters and exclusive tests are rejected.',
        'No aspects, coverage, PROJECT.scl enforcement, complete Bazel compatibility or performance claim.',
        'SQLite action payload handles are session-scoped; restart reuse is the native action cache.',
        'Disk-backed graph prototype is later uncommitted work and is excluded from this binary.'])
provenance_file.write_text(json.dumps(provenance, indent=2) + '\n')
with tarfile.open(archive, 'w:gz') as package:
    package.add(binary, arcname=binary.name, recursive=False)
    package.add(provenance_file, arcname='build-provenance.json', recursive=False)
with tarfile.open(archive, 'r:gz') as package:
    assert hashlib.file_digest(package.extractfile(binary.name), 'sha256').hexdigest() == proof['binary_sha256']
    assert package.extractfile('build-provenance.json').read() == provenance_file.read_bytes()
checksums = {path.name: {'sha256': sha(path), 'bytes': path.stat().st_size}
             for path in (patch, archive, provenance_file)}
checksum_file.write_text(json.dumps(checksums, indent=2) + '\n')
print(json.dumps({'revision': revision, 'patch_applies_to_base': True,
                  'archive_integrity': 'PASS', 'artifacts': checksums}))
