"""Purge only disposable caches of the sealed 52-run M0 study, retaining raw proof."""
import argparse
import datetime
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess

import cleanup_wide_f862_v5 as safety

ROOT = Path('/home/jgett/skywalker-m0-v5-193-study-1')
CAPTURE = safety.WORK / 'results/skywalker-m0/v5-193-study-1'
DEST = CAPTURE / 'cache-cleanup-v1'
CHILDREN = ('base', 'user', 'repo-cache', 'repo-contents', 'tmp', 'home')
RUNS = tuple(f'{stage}-{block:03d}-{arm}' for stage, count in
             (('pilot', 6), ('confirmation', 20)) for block in range(count)
             for arm in ('observed', 'boundary_only'))
require, sha, read = safety.require, safety.sha, safety.read


def no_live_users(paths):
    # The registered cgroup launcher ran some children as root. Inspect both that uid and
    # the owner of this isolated study; never mistake unreadable root processes for idle.
    owners = {0, ROOT.stat().st_uid}
    for process in Path('/proc').iterdir():
        if not process.name.isdigit() or int(process.name) == os.getpid():
            continue
        try:
            if process.stat().st_uid not in owners:
                continue
            argv = (process / 'cmdline').read_bytes()
            require(str(ROOT).encode() not in argv, 'Live study process: ' + process.name)
            for name in ('cwd', 'exe'):
                try:
                    linked = (process / name).resolve(strict=True)
                except FileNotFoundError:
                    continue
                require(not linked.is_relative_to(ROOT), 'Live study process path: ' + process.name)
            for descriptor in (process / 'fd').iterdir():
                try:
                    linked = Path(os.readlink(descriptor).removesuffix(' (deleted)'))
                except FileNotFoundError:
                    continue
                require(not any(linked == p or linked.is_relative_to(p) for p in paths),
                        'Live study descriptor: ' + process.name)
        except (FileNotFoundError, ProcessLookupError):
            continue


def make_removable(target):
    changed = 0
    for directory, _, _, descriptor in os.fwalk(target, follow_symlinks=False):
        info = os.fstat(descriptor)
        require(Path(directory).is_relative_to(target) and stat.S_ISDIR(info.st_mode)
                and info.st_dev == ROOT.stat().st_dev and info.st_uid in {0, ROOT.stat().st_uid},
                'Unexpected study directory owner/device')
        mode = stat.S_IMODE(info.st_mode)
        if mode & stat.S_IRWXU != stat.S_IRWXU:
            os.fchmod(descriptor, mode | stat.S_IRWXU)
            changed += 1
    return changed


def verify_evidence():
    capture = read(CAPTURE / 'capture.json')
    require(capture['source_run_root'] == str(ROOT) and capture['study_status'] == 'PASS'
            and capture['successful_invocations'] == 52 and not capture['failed_invocations'],
            'Study capture is not complete')
    for name, digest in capture['files_sha256'].items():
        require(sha(safety.safe_child(CAPTURE, name)) == digest, 'Captured evidence changed: ' + name)
    reassessed = read(CAPTURE / 'reassessment.json')
    require(reassessed['status'] == 'PASS' and not reassessed['M0_complete'], 'No scoped raw replay PASS')
    require(sha(ROOT / 'registration.json') == capture['registration_sha256'], 'Registration changed')
    for run in RUNS:
        result_name = run + '-result.json'
        require(sha(ROOT / result_name) == capture['files_sha256'][result_name], 'Source result changed')
        result = read(ROOT / result_name)
        require(result['returncode'] == 0 and result['source_unchanged'], 'Unsuccessful source run')
        require(all(row['quiescent'] for row in result['final_counters'].values()), 'Cohort not quiescent')
        for artifact in range(4):
            name = f'{run}/links/bazel-bin/record_{artifact:03d}.json'
            require(name in capture['files_sha256'], 'Missing retained action output')
    return {'capture_sha256': sha(CAPTURE / 'capture.json'),
            'reassessment_sha256': sha(CAPTURE / 'reassessment.json')}


def targets():
    safety.canonical_directory(ROOT)
    result = []
    for run in RUNS:
        directory = ROOT / run
        safety.canonical_directory(directory)
        for child in CHILDREN:
            path = directory / child
            safety.canonical_directory(path)
            require(path.parent.parent == ROOT and path.is_relative_to(ROOT)
                    and path.stat().st_dev == ROOT.stat().st_dev, 'Unsafe target: ' + str(path))
            result.append(path)
    for line in Path('/proc/self/mountinfo').read_text().splitlines():
        mount = Path(line.split()[4].replace('\\040', ' ').replace('\\011', '\t')
                     .replace('\\012', '\n').replace('\\134', '\\'))
        require(not any(mount == path or mount.is_relative_to(path) for path in result),
                'Mounted descendant: ' + str(mount))
    return result


def additional_evidence():
    rows = []
    for run in RUNS:
        base = ROOT / run / 'base'
        candidates = [p for p in base.iterdir() if p.is_file()]
        for name in ('server', 'bazel-remote-logs', 'skywalker'):
            directory = base / name
            if directory.exists():
                candidates.extend(p for p in directory.rglob('*') if p.is_file())
        for path in sorted(candidates):
            require(path.resolve(strict=True).is_relative_to(ROOT / run), 'Native diagnostic escaped run')
            rows.append({'source': str(path), 'relative': path.relative_to(ROOT).as_posix(),
                         'bytes': path.stat().st_size, 'sha256': sha(path)})
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true')
    args = parser.parse_args()
    require(os.name == 'posix' and shutil.rmtree.avoids_symlink_attacks, 'Linux fd-based cleanup required')
    require(os.geteuid() == 0, 'Root inspection required for root-owned registered cohort artifacts')
    safety.NAMESPACE = ROOT
    paths = targets()
    no_live_users(paths)
    proofs = verify_evidence()
    preserved = additional_evidence()
    measured = subprocess.run(['du', '-x', '-B1', '-s', *map(str, paths)],
                              capture_output=True, text=True)
    require(measured.returncode == 0, 'Allocation scan failed: ' + measured.stderr[:2000])
    sizes = measured.stdout
    allocated = {path: int(size) for size, path in (line.split('\t', 1) for line in sizes.splitlines())}
    plan = {'status': 'VERIFIED_PLAN', 'namespace': str(ROOT), 'targets': [str(p) for p in paths],
            'proofs': proofs, 'allocated_bytes': allocated, 'allocated_total': sum(allocated.values()),
            'additional_native_evidence': preserved, 'helper_sha256': sha(Path(__file__)),
            'safety_helper_sha256': sha(Path(safety.__file__)),
            'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'scope': 'Only six disposable cache/output children for each of 52 completed study runs. '
                     'Raw captures, original reports/workspaces, binary, frozen helpers and all warm seeds remain.'}
    if not args.execute:
        print(json.dumps({'status': plan['status'], 'targets': len(paths),
                          'allocated_bytes': plan['allocated_total'],
                          'extra_evidence_files': len(preserved),
                          'extra_evidence_bytes': sum(row['bytes'] for row in preserved)}))
        return
    require(not DEST.exists(), 'Cleanup already started; inspect receipt before any resumption')
    require(shutil.disk_usage(CAPTURE).free > sum(row['bytes'] for row in preserved) + (1 << 30),
            'Insufficient preservation space')
    DEST.mkdir()
    safety.dump_new(DEST / 'plan.json', plan)
    for row in preserved:
        source, target = Path(row['source']), DEST / 'native-evidence' / row['relative']
        require(sha(source) == row['sha256'], 'Changed native diagnostics')
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        require(sha(target) == row['sha256'], 'Diagnostic copy mismatch')
    safety.dump_new(DEST / 'preservation.json', {'status': 'SEALED', 'files': preserved})
    require(verify_evidence() == proofs and targets() == paths, 'Source proof/targets changed')
    no_live_users(paths)
    before = shutil.disk_usage(ROOT).free
    for index, path in enumerate(paths):
        safety.canonical_directory(path)
        require(path.parent.parent == ROOT and path.parent.name in RUNS and path.name in CHILDREN,
                'Deletion target escaped exact allowlist')
        # Recheck process ownership for each run, before any of its six child removals.
        if index % len(CHILDREN) == 0:
            no_live_users(paths[index:])
        repaired = make_removable(path)
        shutil.rmtree(path)
        require(not path.exists(), 'Removal incomplete')
        safety.dump_new(DEST / f'removed-{index + 1:03d}.json',
                        {'path': str(path), 'owner_directory_modes_repaired': repaired})
    after = shutil.disk_usage(ROOT).free
    receipt = {'status': 'COMPLETE', 'removed_targets': len(paths),
               'plan_sha256': sha(DEST / 'plan.json'), 'preservation_sha256': sha(DEST / 'preservation.json'),
               'free_bytes_before': before, 'free_bytes_after': after, 'free_bytes_change': after - before,
               'measurement': 'Filesystem free-space delta; unrelated jobs/hardlinks can affect it.'}
    safety.dump_new(DEST / 'receipt.json', receipt)
    print(json.dumps(receipt))


if __name__ == '__main__':
    main()
