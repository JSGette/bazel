"""Package this task's local source, executable and explicitly scoped evidence."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess
import tarfile

ROOT = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
RUNTIME = Path('/mnt/skywalker-20261113')
OUT = ROOT / 'outputs'
REPO = ROOT / 'work/skywalker'
BASE = '86c127470f4b0ab25a066788d8436e5cde1e9a0d'
REV = '16bbe8ef0468f4004713079409f65f8f4dde28cf'
GIT = ['/mnt/c/Program Files/Git/cmd/git.exe', '-C',
       r'C:\Users\jgett\Documents\Codex\2026-11-13\rea\work\skywalker']

def sha(path):
    with path.open('rb') as file:
        return hashlib.file_digest(file, 'sha256').hexdigest()

def main():
    assert subprocess.check_output(GIT + ['rev-parse', 'HEAD']).decode().strip() == REV
    assert not subprocess.check_output(GIT + ['status', '--porcelain'])
    OUT.mkdir(exist_ok=True)
    patch = OUT / 'SkyWalker-16bbe8e.patch'
    patch.write_bytes(subprocess.check_output(GIT + ['format-patch', '--stdout', '--binary', '-1', REV]))
    # Apply check against the exact untouched exported semantic base; no files are modified.
    subprocess.run(['git', 'apply', '--check', str(patch)],
                   cwd=RUNTIME / 'baseline-source', check=True)
    binary = RUNTIME / 'binaries/skywalker-16bbe8e-linux-x86_64'
    assert sha(binary) == '24643579fb94c44de622dd1b048938509e2a6e3b10fd3b1fa31e1a00344cdb19'
    provenance = {
        'schema': 'skywalker-local-build-provenance-v1',
        'source_base': BASE, 'source_revision': REV,
        'source_tree': '5494a957367f99fbf854bf4f4d0178f561e2593f',
        'source_clean': True,
        'build_mirror_verification': json.loads((ROOT / 'work/results/skywalker-delivery/build/mirror-git-blob-verification.json').read_text()),
        'source_delta_manifest_sha256': sha(ROOT / 'work/candidate-snapshot.json'),
        'source_patch': patch.name, 'source_patch_sha256': sha(patch),
        'platform': 'Linux x86_64; executed in Ubuntu under WSL2',
        'binary_name': 'skywalker-16bbe8e-linux-x86_64',
        'binary_sha256': sha(binary), 'binary_size_bytes': binary.stat().st_size,
        'version_output': 'bazel no_version; source identity above is authoritative',
        'bootstrap_release': 'Bazel 9.3.2',
        'bootstrap_sha256': '2e14c55c298752d71e8a0bbd762665ffce5966c9ad00ec5d1a8b82a58e7bfa06',
        'jdk': 'Zulu Java 25.0.4',
        'build_script': 'build/build_candidate.sh',
        'build_log': 'build/build-final-14.log',
        'experimental_usage': [
            './skywalker-16bbe8e-linux-x86_64', 'build',
            '--noenforce_project_configs', '--experimental_skywalker',
            '--experimental_skywalker_target_window=8', '//your/package:target'],
        'limitations': [
            'The target window bounds active roots only, not native graph bytes.',
            'SQLite completion store is a tested component, not connected native SkyValue eviction.',
            'Build command only; declared recursive/explicit main-repository subset.',
            'No test-command, aspects, lazy PROJECT.scl enforcement or complete Bazel conformance claim.',
            'No M0 economic qualification or M1-M3 completion claim.']
    }
    (OUT / 'SkyWalker-build-provenance.json').write_text(json.dumps(provenance, indent=2) + '\n')
    with tarfile.open(OUT / 'SkyWalker-linux-x86_64.tar.gz', 'w:gz') as archive:
        archive.add(binary, arcname=binary.name, recursive=False)
        archive.add(OUT / 'SkyWalker-build-provenance.json',
                    arcname='build-provenance.json', recursive=False)
    evidence = ROOT / 'work/results/skywalker-delivery'
    evidence.mkdir(exist_ok=True)
    build = evidence / 'build'
    build.mkdir(exist_ok=True)
    for name in ('build_candidate.sh', 'test_final.sh', 'test_ui.sh',
                 'candidate-snapshot.json', 'candidate.patch'):
        shutil.copyfile(ROOT / 'work' / name, build / name)
    for name in ('build-final-14.log', 'final-formatted-tests-13.log', 'ui-tests-14.log'):
        shutil.copyfile(RUNTIME / 'logs' / name, build / name)
    shutil.copyfile(OUT / 'SkyWalker-build-provenance.json', evidence / 'build-provenance.json')
    shutil.copytree(ROOT / 'work/build-snapshots', evidence / 'historical-source-snapshots',
                    dirs_exist_ok=True)
    print(json.dumps({'patch': str(patch), 'binary_archive': str(OUT / 'SkyWalker-linux-x86_64.tar.gz'),
                      'patch_applies_to_pinned_base': True, 'evidence_staging': str(evidence)}, indent=2))

if __name__ == '__main__':
    main()
