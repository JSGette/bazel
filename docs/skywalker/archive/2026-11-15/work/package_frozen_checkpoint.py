"""Package an immutable source commit and its verified Linux executable."""
from pathlib import Path
import argparse
import hashlib
import json
import subprocess
import tarfile


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('snapshot')
parser.add_argument('--package-paging', action='store_true')
args = parser.parse_args()
assert args.snapshot.isalnum()
root = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
runtime = Path('/mnt/skywalker-20261113')
out = root / 'outputs'
evidence = root / 'work/results/skywalker-paging'
proof = json.loads((evidence / (args.snapshot + '-binary.json')).read_text())
mirror = json.loads((evidence / (args.snapshot + '-git-mirror-verification.json')).read_text())
base = '86c127470f4b0ab25a066788d8436e5cde1e9a0d'
revision = proof['revision']
assert not mirror['substantive_source_mismatches'] and mirror['revision'] == revision
replay = json.loads((evidence / ('native-paging-' + revision[:8] + '-restore-assessment.json')).read_text())
assert replay['status'] == 'NO_PATHOLOGICAL_CHURN_OBSERVED'
assert sum(c['runs'] for c in replay['raw_functional_summary']['cohorts']) == 8
git = ['/mnt/c/Program Files/Git/cmd/git.exe', '-C',
       r'C:\Users\jgett\Documents\Codex\2026-11-13\rea\work\skywalker']


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


binary = Path(proof['binary'])
assert sha(binary) == proof['binary_sha256']
stem = 'SkyWalker-' + revision[:8]
patch = out / (stem + '.patch')
archive = out / (stem + '-linux-x86_64.tar.gz')
provenance_file = out / (stem + '-build-provenance.json')
checksum_file = out / (stem + '-SHA256.json')
assert not any(p.exists() for p in (patch, archive, provenance_file, checksum_file))
with patch.open('xb') as stream:
    stream.write(subprocess.check_output(git + ['diff', '--binary', '--full-index', base, revision]))
subprocess.run(['git', 'apply', '--check', str(patch)], cwd=runtime / 'baseline-source', check=True)
provenance = dict(proof,
    schema='skywalker-local-build-provenance-v3', source_base=base,
    source_revision=revision, source_tree=proof['tree'],
    source_scope='Exact immutable commit; concurrent shared worktree edits excluded',
    source_patch=patch.name, source_patch_sha256=sha(patch),
    build_mirror_verification=mirror,
    bootstrap_release='Bazel 9.3.2',
    bootstrap_sha256='2e14c55c298752d71e8a0bbd762665ffce5966c9ad00ec5d1a8b82a58e7bfa06',
    jdk='Zulu Java 25.0.4', strict_native_executable_checks=8,
    native_restore_progress_guard=replay['status'],
    build_usage=['./' + binary.name, 'build', '--noenforce_project_configs',
                 '--experimental_skywalker', '//your/package:target'],
    test_usage=['./' + binary.name, 'test', '--noenforce_project_configs',
                '--experimental_skywalker', '//your/package:explicit_test'],
    paging_flags=['--experimental_skywalker_page_action_values',
                  '--experimental_skywalker_action_payload_target_bytes=0'],
    limitations=[
        'Experimental Linux x86_64 subset; M0-M3 gates remain incomplete.',
        'Native graph metadata and frontend owners are not bounded by the target window.',
        'Supported local ordinary-file/tree action paging uses a soft encoded-payload target, not a heap bound.',
        ('Strict native genrule/filegroup package paging is opt-in; arbitrary Starlark packages are visibly unsupported.'
         if args.package_paging else 'Native package codec remains component work; no automatic production package pager.'),
        'Experimental disk graph is not selected by production factories; configured-target paging remains test-only.',
        'Package decoder requires checksum-verified same-runtime generated pages; arbitrary untrusted decoding is unsupported.',
        'Test mode requires explicit positive main-repository tests; suites, recursive selection, selection filters and exclusive tests are rejected.',
        'No aspects, coverage, PROJECT.scl enforcement, complete Bazel compatibility or performance claim.',
        'SQLite action payload handles are session-scoped; restart reuse is the native action cache.'])
provenance['automatic_package_paging_supported'] = args.package_paging
if args.package_paging:
    provenance['package_paging_flags'] = ['--experimental_skywalker_page_package_values',
                                         '--experimental_skywalker_package_payload_target_bytes=0']
    provenance['diagnostic_flag'] = '--experimental_skywalker_graph_inventory'
provenance_file.write_text(json.dumps(provenance, indent=2) + '\n')
with tarfile.open(archive, 'w:gz') as package:
    package.add(binary, arcname=binary.name, recursive=False)
    package.add(provenance_file, arcname='build-provenance.json', recursive=False)
with tarfile.open(archive, 'r:gz') as package:
    assert hashlib.file_digest(package.extractfile(binary.name), 'sha256').hexdigest() == proof['binary_sha256']
    assert package.extractfile('build-provenance.json').read() == provenance_file.read_bytes()
checksums = {p.name: {'sha256': sha(p), 'bytes': p.stat().st_size}
             for p in (patch, archive, provenance_file)}
checksum_file.write_text(json.dumps(checksums, indent=2) + '\n')
print(json.dumps({'revision': revision, 'patch_applies_to_base': True,
                  'archive_integrity': 'PASS', 'artifacts': checksums}))
