"""Plan, or explicitly execute, cleanup of the sealed stopped f862 v5 wide cohort only.

The default mode is read-only and prints the verified plan. --execute first preserves
native logs/store diagnostics, then removes the fixed allowlist using Linux Python.
It never removes the upstream disk action cache or any root evidence files.
"""

import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
NAMESPACE = Path('/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v5')
REGISTRATION = WORK / 'results/skywalker-m3-wide-three/f862b1ba-v5'
ARMS = ('upstream', 'candidate', 'candidate_action_paging_zero')
CHILDREN = ('base', 'user', 'repo-cache', 'repo-contents', 'disk-cache', 'tmp')
SEED = NAMESPACE / 'upstream/disk-cache'
EQUALITY_SHA = '7f47b6dbe6e0c8f609a92c2d38edf931059ddc2fb1ada6aad8832561fa6a8860'
BUNDLE_SHA = 'eae2ae09ab074c150c426f3a7383286a6d833301fc7bd44ab5aa06be7e17e396'
DESTINATION = REGISTRATION / 'cache-cleanup-v1'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    return json.loads(path.read_text())


def canonical_directory(path):
    require(path.is_dir() and not path.is_symlink(), f'Not a plain directory: {path}')
    require(path.resolve(strict=True) == path, f'Noncanonical directory: {path}')


def safe_child(parent, relative):
    relative = Path(relative)
    require(not relative.is_absolute() and '..' not in relative.parts, 'Unsafe evidence member')
    child = parent / relative
    require(child.resolve(strict=True).is_relative_to(parent.resolve(strict=True)),
            f'Evidence member escapes parent: {child}')
    return child


def targets():
    canonical_directory(NAMESPACE)
    canonical_directory(SEED)
    result = []
    for arm in ARMS:
        root = NAMESPACE / arm
        canonical_directory(root)
        for name in CHILDREN:
            path = root / name
            if path == SEED:
                continue
            canonical_directory(path)
            require(path.parent == root and path.is_relative_to(NAMESPACE), 'Target escaped namespace')
            require(path.stat().st_dev == NAMESPACE.stat().st_dev, f'Different target device: {path}')
            result.append(path)
    require(len(result) == 17 and SEED not in result, 'Unexpected cleanup allowlist')
    # rmtree must not cross a mount, including a same-device bind mount.
    for line in Path('/proc/self/mountinfo').read_text().splitlines():
        mount = Path(line.split()[4].replace('\\040', ' ').replace('\\011', '\t')
                     .replace('\\012', '\n').replace('\\134', '\\'))
        require(not any(mount == path or mount.is_relative_to(path) for path in result),
                f'Mounted descendant in cleanup target: {mount}')
    return result


def no_live_users(paths):
    """Reject owned cohort processes; inaccessible Bazel/Java process state fails closed."""
    own_uid = os.geteuid()
    for process in Path('/proc').iterdir():
        if not process.name.isdigit() or int(process.name) == os.getpid():
            continue
        try:
            if process.stat().st_uid != own_uid:
                continue
            argv = (process / 'cmdline').read_bytes()
            require(str(NAMESPACE).encode() not in argv,
                    f'Live owned process mentions cohort: pid {process.name}')
            bazel_related = any(word in argv.lower() for word in (b'bazel', b'skywalker', b'java'))
            for name in ('cwd', 'exe'):
                try:
                    resolved = (process / name).resolve(strict=True)
                except FileNotFoundError:
                    continue
                except PermissionError:
                    require(not bazel_related, f'Cannot inspect owned Bazel/Java process: {process.name}')
                    continue
                require(not resolved.is_relative_to(NAMESPACE),
                        f'Live owned process uses cohort {name}: pid {process.name}')
            try:
                descriptors = list((process / 'fd').iterdir())
            except PermissionError:
                require(not bazel_related, f'Cannot inspect owned Bazel/Java descriptors: {process.name}')
                continue
            for fd in descriptors:
                try:
                    linked = Path(os.readlink(fd).removesuffix(' (deleted)'))
                except FileNotFoundError:
                    continue
                except PermissionError:
                    require(not bazel_related, f'Cannot inspect owned Bazel/Java descriptor: {process.name}')
                    continue
                require(not any(linked == p or linked.is_relative_to(p) for p in paths),
                        f'Live owned descriptor uses cleanup target: pid {process.name}')
        except (FileNotFoundError, ProcessLookupError):
            continue
        # Reading an owned process's argv is mandatory. System services with readable non-Bazel
        # argv may restrict cwd/fd inspection; an owned Bazel/Java process never gets that exception.


def verify_evidence():
    equality_path = REGISTRATION / 'three-arm-output-equality.json'
    require(sha(equality_path) == EQUALITY_SHA, 'Exact sealed output-equality proof changed')
    equality = read(equality_path)
    require(equality['status'] == 'THREE_ARM_EXACT_OUTPUTS_PASS' and equality['all_equal'],
            'Output equality is not sealed PASS')
    require(set(equality['arms']) == set(ARMS), 'Missing sealed arm')
    bundle = REGISTRATION / 'frozen/bundle-sha256.json'
    require(sha(bundle) == BUNDLE_SHA, 'Frozen bundle changed')
    for name, digest in read(bundle)['files'].items():
        require(sha(safe_child(bundle.parent, name)) == digest, f'Frozen member changed: {name}')
    for arm in ARMS:
        root = NAMESPACE / arm
        capture = REGISTRATION / (arm + '-capture')
        manifest_path = capture / 'capture.json'
        row = equality['arms'][arm]
        require(sha(manifest_path) == row['capture_sha256'], f'Capture manifest changed: {arm}')
        manifest = read(manifest_path)
        assessment = capture / 'assessment.json'
        require(sha(assessment) == row['assessment_sha256'] == manifest['assessment_sha256'],
                f'Assessment changed: {arm}')
        assessed = read(assessment)
        require(assessed['arm'] == arm and assessed['status'] == 'REGISTERED_CAPABILITY_PASS'
                and assessed['returncode'] == 0, f'Arm is not PASS: {arm}')
        for name, retained in manifest['files'].items():
            path = safe_child(capture, name)
            require(path.stat().st_size == retained['bytes'] and sha(path) == retained['sha256'],
                    f'Retained evidence changed: {arm}/{name}')
        for name, artifact in assessed['executables'].items():
            require(row['artifacts'][name] == {'sha256': artifact['sha256'], 'bytes': artifact['bytes']},
                    f'Executable equality changed: {arm}/{name}')
        result = read(root / 'result.json')
        require(result['status'] == 'CAPABILITY_PROBE_PASS' and result['returncode'] == 0
                and result['shutdown_returncode'] == 0 and not result['timed_out']
                and result['binary_unchanged'] and result['inputs_unchanged'],
                f'Original arm is not stopped/PASS: {arm}')
        require(sha(root / 'result.json') == manifest['files']['run/result.json']['sha256'],
                f'Original result changed: {arm}')
        # All original root evidence and behavioral/shutdown logs must be retained verbatim.
        originals = [p for p in root.iterdir() if p.is_file()]
        for name in ('shutdown', 'wide-three-behavior'):
            originals.extend(p for p in (root / name).rglob('*') if p.is_file())
        for path in originals:
            member = 'run/' + path.relative_to(root).as_posix()
            require(member in manifest['files'] and sha(path) == manifest['files'][member]['sha256'],
                    f'Original evidence missing/changed in capture: {path}')
    return {'output_equality': str(equality_path), 'output_equality_sha256': EQUALITY_SHA,
            'frozen_bundle_sha256': BUNDLE_SHA}


def extra_evidence():
    """Keep all output-base top-level files and native server/remote logs and pager stores."""
    result = []
    for arm in ARMS:
        base = NAMESPACE / arm / 'base'
        candidates = [p for p in base.iterdir() if p.is_file()]
        for name in ('server', 'bazel-remote-logs', 'skywalker'):
            folder = base / name
            if folder.exists():
                candidates.extend(p for p in folder.rglob('*') if p.is_file())
        for path in sorted(candidates):
            require(path.resolve(strict=True).is_relative_to(NAMESPACE / arm),
                    f'Native diagnostic symlink escapes arm: {path}')
            result.append({'source': str(path), 'relative': path.relative_to(NAMESPACE).as_posix(),
                           'sha256': sha(path), 'bytes': path.stat().st_size})
    return result


def allocated_sizes(paths):
    # Visit the retained seed first so any shared hardlinked blocks belong to the retained side.
    output = subprocess.run(['du', '-x', '-B1', '-s', str(SEED), *map(str, paths)],
                            check=True, capture_output=True, text=True).stdout
    return {path: int(size) for size, path in (line.split('\t', 1) for line in output.splitlines())}


def dump_new(path, value):
    with path.open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')


def make_owned_directories_removable(target):
    """Handle read-only Go module directories without following links or changing files."""
    changed = 0
    device = target.stat().st_dev
    for directory, _, _, descriptor in os.fwalk(target, follow_symlinks=False):
        require(Path(directory).is_relative_to(target), 'Directory traversal escaped target')
        info = os.fstat(descriptor)
        require(stat.S_ISDIR(info.st_mode) and info.st_dev == device
                and info.st_uid == os.geteuid(), 'Unexpected cleanup directory ownership/device')
        mode = stat.S_IMODE(info.st_mode)
        if mode & stat.S_IRWXU != stat.S_IRWXU:
            os.fchmod(descriptor, mode | stat.S_IRWXU)
            changed += 1
    return changed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true', help='Delete only after every proof and idle check')
    args = parser.parse_args()
    require(os.name == 'posix' and Path('/proc/self').exists(), 'Run only in the WSL Linux environment')
    paths = targets()
    no_live_users(paths)
    proofs = verify_evidence()
    preserved = extra_evidence()
    sizes = allocated_sizes(paths)
    plan = {'status': 'VERIFIED_PLAN', 'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'namespace': str(NAMESPACE), 'targets': [str(p) for p in paths], 'proofs': proofs,
            'allocated_bytes': sizes, 'target_allocated_bytes': sum(sizes[str(p)] for p in paths),
            'retained_warm_seed': str(SEED), 'additional_native_evidence': preserved,
            'free_bytes_before': shutil.disk_usage(NAMESPACE).free,
            'scope': 'Only 17 named v5 cache/output children. Root evidence, all sealed captures, '
                     'source snapshots, standalone binaries and upstream disk-cache are retained.',
            'qualification': 'No milestone, performance or warm-cache usability claim.',
            'helper_sha256': sha(Path(__file__))}
    if not args.execute:
        print(json.dumps(plan, indent=2))
        return
    require(shutil.rmtree.avoids_symlink_attacks, 'Linux fd-based rmtree is required')
    require(not DESTINATION.exists(), 'Cleanup evidence already exists; do not rerun')
    require(shutil.disk_usage(REGISTRATION).free > sum(p['bytes'] for p in preserved) + (1 << 30),
            'Insufficient space to preserve native diagnostics')
    DESTINATION.mkdir()
    dump_new(DESTINATION / 'plan.json', plan)
    for row in preserved:
        source = Path(row['source'])
        target = DESTINATION / 'native-evidence' / row['relative']
        target.parent.mkdir(parents=True, exist_ok=True)
        require(sha(source) == row['sha256'], f'Native diagnostics changed: {source}')
        shutil.copyfile(source, target)
        require(sha(target) == row['sha256'], f'Native diagnostic copy differs: {source}')
    dump_new(DESTINATION / 'preservation.json', {'status': 'SEALED', 'files': preserved})
    # Revalidate all source/destination proof and processes after copying, before any removal.
    verify_evidence()
    require(targets() == paths, 'Cleanup target set changed')
    no_live_users(paths)
    before = shutil.disk_usage(NAMESPACE).free
    removed = []
    for path in paths:
        canonical_directory(path)
        require(path.parent.name in ARMS and path.parent.parent == NAMESPACE
                and path.name in CHILDREN and path != SEED, 'Invalid deletion target')
        no_live_users(paths)
        changed = make_owned_directories_removable(path)
        shutil.rmtree(path)
        require(not path.exists(), f'Removal incomplete: {path}')
        removed.append(str(path))
        dump_new(DESTINATION / f'removed-{len(removed):02d}.json',
                 {'path': str(path), 'owner_directory_modes_repaired': changed})
    canonical_directory(SEED)
    after = shutil.disk_usage(NAMESPACE).free
    receipt = {'status': 'COMPLETE', 'removed': removed, 'retained_warm_seed': str(SEED),
               'plan_sha256': sha(DESTINATION / 'plan.json'),
               'preservation_sha256': sha(DESTINATION / 'preservation.json'),
               'free_bytes_before': before, 'free_bytes_after': after,
               'free_bytes_change': after - before,
               'measurement': 'Filesystem free-space delta; other jobs and hardlinks can affect it.'}
    dump_new(DESTINATION / 'receipt.json', receipt)
    print(json.dumps(receipt))


if __name__ == '__main__':
    main()
