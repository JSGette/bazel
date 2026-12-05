"""Retire only the twelve sealed normalizer reuse cases' disposable Bazel state."""
import argparse
import datetime
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess

import cleanup_wide_f862_v5 as safety

ROOT = Path('/home/jgett/skywalker-m3-normalizer-reuse-20261115/d7265b43-v1')
CAPTURE = safety.WORK / 'results/skywalker-m3-normalizer-reuse/d7265b43-v1'
DEST = CAPTURE / 'cache-cleanup-v1'
BUNDLE_SHA = 'bb105c6cbd14ee8a552d1cdc95d914a147108afe1904038cc987c8065e86cf57'
REGISTRATION_SHA = '27241841fce0a07b7b5f795714967e69d7443a04c61d3190fb58d0acb0099bb9'
CASES = tuple(f'{state}-{arm}-{mode}' for state in ('resident_noop', 'restart_reuse')
              for arm in ('upstream', 'candidate', 'candidate_action_paging_zero')
              for mode in ('minimal', 'toplevel'))
CHILDREN = ('base', 'user', 'repo-cache', 'repo-contents', 'disk-cache', 'tmp')
require, sha, read = safety.require, safety.sha, safety.read


def verify_evidence():
    frozen = CAPTURE / 'frozen'
    require(sha(frozen / 'bundle-sha256.json') == BUNDLE_SHA, 'Frozen bundle changed')
    for relative, digest in read(frozen / 'bundle-sha256.json')['files'].items():
        require(sha(safety.safe_child(frozen, relative)) == digest, 'Frozen member changed')
    require(sha(frozen / 'registration.json') == REGISTRATION_SHA, 'Registration changed')
    manifest = read(frozen / 'registration.json')
    require(manifest['namespace'] == str(ROOT) and manifest['cases'] == list(CASES),
            'Registered roots differ')
    proofs = {}
    for case in CASES:
        folder = CAPTURE / (case + '-capture')
        capture = read(folder / 'capture.json')
        require(sha(folder / 'assessment.json') == capture['assessment_sha256'], 'Assessment changed')
        assessment = read(folder / 'assessment.json')
        require(assessment['case'] == case and assessment['status'] == 'NORMALIZER_REUSE_CAPABILITY_PASS'
                and assessment['frozen_bundle_sha256'] == BUNDLE_SHA, 'Case did not pass')
        for relative, pin in capture['files'].items():
            path = safety.safe_child(folder, relative)
            require(path.stat().st_size == pin['bytes'] and sha(path) == pin['sha256'],
                    'Captured evidence changed: ' + relative)
        for relative in ('result.json', 'final-shutdown/native-result.json',
                         'final-shutdown/daemon-boundary.json'):
            require(sha(ROOT / case / relative) == capture['files']['run/' + relative]['sha256'],
                    'Live run proof changed: ' + relative)
        boundary = read(ROOT / case / 'final-shutdown/daemon-boundary.json')
        result = read(ROOT / case / 'final-shutdown/native-result.json')
        require(result['returncode'] == 0 and not result['timed_out'] and boundary['old_identity_gone']
                and (boundary['server'] is None or boundary['server'].get('status') == 'stale'),
                'Case daemon did not stop')
        require('executables/normalize_cmd' in capture['files'], 'Executable was not preserved')
        proofs[case] = sha(folder / 'capture.json')
    return proofs


def targets():
    safety.canonical_directory(ROOT)
    paths = []
    for case in CASES:
        safety.canonical_directory(ROOT / case)
        for name in CHILDREN:
            path = ROOT / case / name
            safety.canonical_directory(path)
            require(path.resolve(strict=True) == path and path.parent.parent == ROOT
                    and path.stat().st_dev == ROOT.stat().st_dev, 'Unsafe deletion target')
            paths.append(path)
    for line in Path('/proc/self/mountinfo').read_text().splitlines():
        mount = Path(line.split()[4].replace('\\040', ' ').replace('\\011', '\t')
                     .replace('\\012', '\n').replace('\\134', '\\'))
        require(not any(mount == p or mount.is_relative_to(p) for p in paths), 'Mounted descendant')
    return paths


def no_live_users(paths):
    for process in Path('/proc').iterdir():
        if not process.name.isdigit() or int(process.name) == os.getpid():
            continue
        try:
            if process.stat().st_uid not in {0, ROOT.stat().st_uid}:
                continue
            require(str(ROOT).encode() not in (process / 'cmdline').read_bytes(), 'Live run command')
            for name in ('cwd', 'exe'):
                try:
                    linked = (process / name).resolve(strict=True)
                except FileNotFoundError:
                    continue
                require(not linked.is_relative_to(ROOT), 'Live run process path')
            for descriptor in (process / 'fd').iterdir():
                try:
                    linked = Path(os.readlink(descriptor).removesuffix(' (deleted)'))
                except FileNotFoundError:
                    continue
                require(not any(linked == p or linked.is_relative_to(p) for p in paths),
                        'Live run file descriptor')
        except (FileNotFoundError, ProcessLookupError):
            continue


def additional_evidence():
    rows = []
    for case in CASES:
        base = ROOT / case / 'base'
        candidates = [p for p in base.iterdir() if p.is_file()]
        for name in ('server', 'bazel-remote-logs', 'skywalker'):
            directory = base / name
            if directory.exists():
                candidates.extend(p for p in directory.rglob('*') if p.is_file())
        for path in sorted(candidates):
            require(path.resolve(strict=True).is_relative_to(ROOT / case), 'Diagnostic escaped run')
            rows.append({'source': str(path), 'relative': path.relative_to(ROOT).as_posix(),
                         'bytes': path.stat().st_size, 'sha256': sha(path)})
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true')
    args = parser.parse_args()
    require(os.name == 'posix' and os.geteuid() == 0 and shutil.rmtree.avoids_symlink_attacks,
            'Linux root process inspection and fd-based deletion required')
    paths = targets()
    no_live_users(paths)
    proofs, preserved = verify_evidence(), additional_evidence()
    measured = subprocess.run(['du', '-x', '-B1', '-s', *map(str, paths)], capture_output=True, text=True)
    require(measured.returncode == 0, 'Allocation scan failed')
    allocated = {path: int(size) for size, path in
                 (line.split('\t', 1) for line in measured.stdout.splitlines())}
    plan = {'status': 'VERIFIED_PLAN', 'namespace': str(ROOT), 'targets': list(map(str, paths)),
            'capture_proofs': proofs, 'allocated_bytes': allocated,
            'allocated_total': sum(allocated.values()), 'additional_native_evidence': preserved,
            'helper_sha256': sha(Path(__file__)), 'safety_helper_sha256': sha(Path(safety.__file__)),
            'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'scope': 'Six disposable Bazel state directories per sealed case. Raw observations, captured '
                     'executables, frozen runtime/provenance, original source snapshots and immutable seeds remain.'}
    if not args.execute:
        print(json.dumps({'status': plan['status'], 'targets': len(paths),
              'allocated_bytes': plan['allocated_total'], 'extra_files': len(preserved),
              'extra_bytes': sum(row['bytes'] for row in preserved)}))
        return
    require(not DEST.exists(), 'Cleanup already started; inspect receipts before resuming')
    require(shutil.disk_usage(CAPTURE).free > sum(row['bytes'] for row in preserved) + (1 << 30),
            'Insufficient preservation space')
    DEST.mkdir()
    safety.dump_new(DEST / 'plan.json', plan)
    for row in preserved:
        source, target = Path(row['source']), DEST / 'native-evidence' / row['relative']
        require(sha(source) == row['sha256'], 'Native diagnostic changed')
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        require(sha(target) == row['sha256'], 'Native diagnostic copy differs')
    safety.dump_new(DEST / 'preservation.json', {'status': 'SEALED', 'files': preserved})
    require(verify_evidence() == proofs and targets() == paths, 'Proof or target changed')
    no_live_users(paths)
    before = shutil.disk_usage(ROOT).free
    for index, path in enumerate(paths):
        safety.canonical_directory(path)
        require(path.resolve(strict=True) == path and path.parent.parent == ROOT
                and path.parent.name in CASES and path.name in CHILDREN, 'Deletion escaped allowlist')
        if index % len(CHILDREN) == 0:
            no_live_users(paths[index:])
        repaired = 0
        for directory, _, _, descriptor in os.fwalk(path, follow_symlinks=False):
            info = os.fstat(descriptor)
            require(Path(directory).is_relative_to(path) and stat.S_ISDIR(info.st_mode)
                    and info.st_dev == ROOT.stat().st_dev and info.st_uid in {0, ROOT.stat().st_uid},
                    'Unexpected directory device or owner')
            mode = stat.S_IMODE(info.st_mode)
            if mode & stat.S_IRWXU != stat.S_IRWXU:
                os.fchmod(descriptor, mode | stat.S_IRWXU)
                repaired += 1
        shutil.rmtree(path)
        require(not path.exists(), 'Removal incomplete')
        safety.dump_new(DEST / f'removed-{index + 1:03d}.json',
                        {'path': str(path), 'owner_directory_modes_repaired': repaired})
    after = shutil.disk_usage(ROOT).free
    receipt = {'status': 'COMPLETE', 'removed_targets': len(paths),
               'plan_sha256': sha(DEST / 'plan.json'), 'preservation_sha256': sha(DEST / 'preservation.json'),
               'free_bytes_before': before, 'free_bytes_after': after, 'free_bytes_change': after - before,
               'measurement': 'Filesystem free-space delta; concurrent validation can affect it.'}
    safety.dump_new(DEST / 'receipt.json', receipt)
    print(json.dumps(receipt))


if __name__ == '__main__':
    main()
