"""Version two: retire six stopped survey-v1 state directories after byte-exact archival.

The sealed incomplete census and successful native build/output evidence remain unchanged.
This is unrelated to every normalizer/newcomer namespace. Only root may execute deletion.
"""
import argparse
import datetime
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess

import cleanup_wide_f862_v5 as safety

NAMESPACE = Path('/home/jgett/skywalker-m3-wide-20261114/1cf3e1eb-survey-v1')
ARM = 'candidate_action_paging_zero'
ROOT = NAMESPACE / ARM
EVIDENCE = safety.WORK / 'results/skywalker-m3-wide-three/1cf3e1eb-survey-v1'
CAPTURE = EVIDENCE / (ARM + '-capture')
DEST = EVIDENCE / 'cache-cleanup-v2'
PRIOR = EVIDENCE / 'cache-cleanup-v1'
PRIOR_PLAN_SHA = '47f06df62c9a6760b023bc0b3cde9594c1f9e5a651354699c859c527901ad4c4'
CHILDREN = ('base', 'user', 'repo-cache', 'repo-contents', 'disk-cache', 'tmp')
BUNDLE_SHA = '08536ccbd25a44c1749b1c5065fb9534ad43a1f00684cba5a32c903f137e8236'
CAPTURE_SHA = '92864fe05f4739b519fe4cc4b32cd1f119eaa040e475deb460227919aabf8bd3'
ASSESSMENT_SHA = '0d6617bd2cb392083bbe5f216090e75ebe98a65b0feefd17471a804116a22a98'
SAFETY_SHA = '76b98089206900f2c79273de958bde98438f9c0078c7882009da05e0a8b73d35'
EQUALITY_SHA = '7f47b6dbe6e0c8f609a92c2d38edf931059ddc2fb1ada6aad8832561fa6a8860'
require, sha, read = safety.require, safety.sha, safety.read


def verify_prior_attempt(paths):
    require(sha(PRIOR / 'plan.json') == PRIOR_PLAN_SHA, 'Partial v1 plan changed')
    require(not list(PRIOR.glob('removed-*.json')) and not (PRIOR / 'receipt.json').exists()
            and not (PRIOR / 'preservation.json').exists(), 'Unexpected v1 progress; inspect before retry')
    prior = read(PRIOR / 'plan.json')
    require(prior['helper_sha256'] == 'c1e0696be569bfda48c71c3eae0607d00030f3f26ad0fd1022b87bc5c6538d54'
            and prior['targets'] == list(map(str, paths))
            and set(prior['target_identities']) == set(map(str, paths)), 'V1 allowlist differs')
    for path in paths:
        require([path.stat().st_dev, path.stat().st_ino] == prior['target_identities'][str(path)],
                'Old state directory changed since stopped v1 attempt')
    original = ROOT / 'base/DO_NOT_BUILD_HERE'
    archived = PRIOR / 'native-evidence/base/DO_NOT_BUILD_HERE'
    row = next(item for item in prior['additional_native_evidence'] if item['source'] == str(original))
    require(original.stat().st_size == archived.stat().st_size == row['bytes'] == 52
            and sha(original) == sha(archived) == row['sha256'], 'V1 partial copy bytes differ')
    return {'plan_sha256': PRIOR_PLAN_SHA, 'status': 'FAILED_BEFORE_DELETION',
            'original_mode': stat.S_IMODE(original.stat().st_mode),
            'archive_mode': stat.S_IMODE(archived.stat().st_mode),
            'byte_sha256': row['sha256'], 'reason': 'Archive filesystem reports different permission bits'}


def verify_evidence():
    frozen = EVIDENCE / 'frozen'
    require(sha(Path(safety.__file__)) == SAFETY_SHA, 'Reviewed safety helper changed')
    require(sha(frozen / 'bundle-sha256.json') == BUNDLE_SHA, 'Frozen survey bundle changed')
    members = read(frozen / 'bundle-sha256.json')['files']
    for name, digest in members.items():
        require(sha(safety.safe_child(frozen, name)) == digest, 'Frozen member changed: ' + name)
    require({p.relative_to(frozen).as_posix() for p in frozen.rglob('*') if p.is_file()}
            == set(members) | {'bundle-sha256.json'}, 'Frozen membership differs')
    registration = read(frozen / 'registration.json')
    prepared = read(frozen / (ARM + '-prepared.json'))
    require(registration['namespace'] == str(NAMESPACE) and registration['arm'] == prepared['arm'] == ARM
            and prepared['run_root'] == str(ROOT) and registration['runfiles_shape_survey'] is True,
            'Registered run root differs')
    require(len(prepared['commands']) == 1, 'Expected one frozen command')
    command = prepared['commands'][0]
    require(command['create_new_directories'] == [str(ROOT / name) for name in
            ('tmp', 'repo-cache', 'repo-contents', 'disk-cache')], 'Registered state directories differ')
    for argv in (command['argv'], command['shutdown_argv']):
        for option, name in (('output_base', 'base'), ('output_user_root', 'user')):
            require([arg for arg in argv if arg.startswith('--' + option)]
                    == ['--' + option + '=' + str(ROOT / name)], 'Registered output path differs')
    for option, name in (('repository_cache', 'repo-cache'), ('repo_contents_cache', 'repo-contents'),
                         ('disk_cache', 'disk-cache')):
        require([arg for arg in command['argv'] if arg.startswith('--' + option)]
                == ['--' + option + '=' + str(ROOT / name)], 'Registered cache path differs')

    require(sha(CAPTURE / 'capture.json') == CAPTURE_SHA
            and sha(CAPTURE / 'assessment.json') == ASSESSMENT_SHA, 'Sealed survey capture changed')
    captured, assessment = read(CAPTURE / 'capture.json'), read(CAPTURE / 'assessment.json')
    require(captured['assessment_sha256'] == ASSESSMENT_SHA
            and captured['script_sha256'] == members['capture_wide_diagnostics_v1.py'],
            'Capture helper/assessment binding differs')
    require(len(captured['files']) == 32
            and sum(row['bytes'] for row in captured['files'].values()) == 4636453373,
            'Sealed capture count or byte total differs')
    require({p.relative_to(CAPTURE).as_posix() for p in CAPTURE.rglob('*') if p.is_file()}
            == set(captured['files']) | {'capture.json', 'assessment.json'}, 'Capture membership differs')
    for name, row in captured['files'].items():
        path = safety.safe_child(CAPTURE, name)
        require(path.stat().st_size == row['bytes'] and sha(path) == row['sha256'],
                'Retained evidence changed: ' + name)
    summary = assessment['runfiles_shape_survey']['summary']
    require(assessment['arm'] == ARM and assessment['bundle_sha256'] == BUNDLE_SHA
            and assessment['status'] == 'DIAGNOSTIC_OR_CAPABILITY_FAILED'
            and assessment['runfiles_shape_survey']['status'] == 'INCOMPLETE_SCOPED_CENSUS'
            and summary['records'] == summary['eligible'] == summary['truncated'] == 23
            and all(summary[name] == 0 for name in
                    ('complete', 'budget_skipped', 'concurrency_skipped', 'record_limit_skipped'))
            and assessment['qualification'] == 'M3_HOLD' and assessment['performance_claim'] is False,
            'Incomplete census outcome changed; cleanup must not promote it')
    result, run = read(ROOT / 'result.json'), read(ROOT / 'manifest.json')
    shutdown = read(ROOT / 'shutdown/result.json')
    registered_path = EVIDENCE / (ARM + '-registered-result.json')
    registered = read(registered_path)
    require(result['status'] == 'CAPABILITY_PROBE_PASS' and result['returncode'] == 0
            and result['shutdown_returncode'] == 0 and result['timed_out'] is False
            and result['binary_unchanged'] is True and result['inputs_unchanged'] is True
            and result['argv'] == command['argv']
            and shutdown['argv'] == command['shutdown_argv'] and shutdown['returncode'] == 0
            and shutdown['timed_out'] is False, 'Original native run/shutdown differs')
    require(run['prepared'] == prepared and run['registered'] == command
            and registered['status'] == 'REGISTERED_CAPABILITY_PASS'
            and registered['workload_result_sha256'] == sha(ROOT / 'result.json')
            and registered['frozen_bundle_unchanged'] is True
            and sha(registered_path) == captured['files'][registered_path.name]['sha256'],
            'Original registration/result binding differs')
    require(sha(frozen / 'provenance/v5-output-equality.json') == EQUALITY_SHA, 'Historical equality changed')
    equality = read(frozen / 'provenance/v5-output-equality.json')
    upstream_path = frozen / 'provenance/v5-upstream-assessment.json'
    require(sha(upstream_path) == equality['arms']['upstream']['assessment_sha256'], 'Upstream baseline changed')
    upstream = read(upstream_path)['executables']
    require(set(assessment['executables']) == set(upstream) == set(result['output_oracle']['targets'])
            and len(upstream) == 3, 'Retained executable set differs')
    for label, row in assessment['executables'].items():
        retained = captured['files'][row['file']]
        require(row['sha256'] == upstream[label]['sha256'] == retained['sha256']
                and row['bytes'] == upstream[label]['bytes'] == retained['bytes'],
                'Retained executable differs from historical upstream')
        behavior = result['output_oracle']['targets'][label]
        source = Path(behavior['argv'][0])
        require(source.resolve(strict=True).is_relative_to(ROOT / 'base')
                and sha(source) == row['sha256'] and source.stat().st_size == row['bytes']
                and behavior['status'] == 'PASS' and behavior['returncode'] == 0,
                'Original executable/behavior differs')

    binary_path = frozen / 'provenance/candidate-binary.json'
    binary = read(binary_path)
    require(sha(binary_path) == registration['binary_record_sha256'] == prepared['candidate_provenance_sha256']
            and binary['binary'] == prepared['binary'] and binary['binary_sha256'] == prepared['binary_sha256']
            and binary['revision'] == registration['source_revision'] == prepared['candidate_commit']
            and binary['snapshot'] == registration['source_snapshot'], 'Binary provenance differs')
    require(sha(Path(binary['binary'])) == binary['binary_sha256']
            and Path(binary['binary']).stat().st_size == binary['binary_bytes'], 'Validation binary changed')
    for field in ('build_log', 'commit_proof', 'source_verification'):
        require(sha(Path(binary[field])) == binary[field + '_sha256'], 'Binary source proof changed')
    commit, verification = read(Path(binary['commit_proof'])), read(Path(binary['source_verification']))
    require(commit['revision'] == verification['revision'] == binary['revision']
            and commit['tree'] == binary['tree'] and commit['snapshot'] == binary['snapshot']
            and commit['snapshot_manifest_sha256'] == binary['snapshot_manifest_sha256']
            and verification['substantive_source_mismatches'] == [], 'Binary source linkage differs')
    require(sha(Path(command['inventory'])) == command['inventory_sha256'], 'Workload inventory changed')
    expected_sources = {}
    for name, row in read(Path(command['inventory'])).items():
        value = {'kind': row['kind'], 'mode': row['mode_before_readonly']}
        if row['kind'] == 'symlink':
            value['target'] = row['target']
        else:
            value['mode'] &= ~0o222
            if row['kind'] == 'file':
                value.update(size=row['bytes'], sha256=row['sha256'])
        expected_sources[name] = value
    require(read(ROOT / 'sources-before.json') == read(ROOT / 'sources-after.json') == expected_sources,
            'Original readonly source proof differs')
    originals = [p for p in ROOT.iterdir() if p.is_file()]
    for name in ('shutdown', 'wide-three-behavior'):
        originals += [p for p in (ROOT / name).rglob('*') if p.is_file()]
    for path in originals:
        name = 'run/' + path.relative_to(ROOT).as_posix()
        row = captured['files'][name]
        require(row['source'] == str(path) and sha(path) == row['sha256']
                and path.stat().st_size == row['bytes'], 'Original evidence is not retained: ' + name)
    return {'bundle_sha256': BUNDLE_SHA, 'capture_sha256': CAPTURE_SHA,
            'assessment_sha256': ASSESSMENT_SHA, 'retained_files': 32, 'retained_bytes': 4636453373,
            'census': 'INCOMPLETE_SCOPED_CENSUS', 'native_build': 'CAPABILITY_PROBE_PASS',
            'executables': assessment['executables'], 'workload_inventory_sha256': command['inventory_sha256']}


def reject_mounts(paths):
    for line in Path('/proc/self/mountinfo').read_text().splitlines():
        mount = Path(line.split()[4].replace('\\040', ' ').replace('\\011', '\t')
                     .replace('\\012', '\n').replace('\\134', '\\'))
        require(not any(mount == p or mount.is_relative_to(p) for p in paths), 'Mounted cleanup descendant')


def targets():
    safety.canonical_directory(NAMESPACE)
    safety.canonical_directory(ROOT)
    result = [ROOT / name for name in CHILDREN]
    for path in result:
        safety.canonical_directory(path)
        require(path.parent == ROOT and path.resolve(strict=True) == path
                and path.stat().st_dev == ROOT.stat().st_dev, 'Unsafe cleanup target')
    reject_mounts(result)
    return result


def no_live_users(paths):
    for process in Path('/proc').iterdir():
        if not process.name.isdigit() or int(process.name) == os.getpid():
            continue
        try:
            if process.stat().st_uid not in {0, ROOT.stat().st_uid}:
                continue
            require(str(NAMESPACE).encode() not in (process / 'cmdline').read_bytes(), 'Live old-run command')
            for name in ('cwd', 'exe'):
                try:
                    linked = (process / name).resolve(strict=True)
                except FileNotFoundError:
                    continue
                require(not linked.is_relative_to(NAMESPACE), 'Live old-run process path')
            for descriptor in (process / 'fd').iterdir():
                try:
                    linked = Path(os.readlink(descriptor).removesuffix(' (deleted)'))
                except FileNotFoundError:
                    continue
                require(not any(linked == p or linked.is_relative_to(p) for p in paths), 'Live old-run descriptor')
        except (FileNotFoundError, ProcessLookupError):
            continue


def additional_evidence():
    base = ROOT / 'base'
    candidates = [p for p in base.iterdir() if p.is_file()]
    for name in ('server', 'bazel-remote-logs', 'skywalker'):
        candidates += [p for p in (base / name).rglob('*') if p.is_file()]
    rows = []
    for path in sorted(candidates):
        require(path.resolve(strict=True).is_relative_to(ROOT), 'Native diagnostic escaped old run')
        rows.append({'source': str(path), 'relative': path.relative_to(ROOT).as_posix(),
                     'bytes': path.stat().st_size, 'original_mode': stat.S_IMODE(path.stat().st_mode),
                     'sha256': sha(path)})
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true')
    args = parser.parse_args()
    require(os.name == 'posix' and os.geteuid() == 0 and shutil.rmtree.avoids_symlink_attacks,
            'Linux root process inspection and fd-based deletion required')
    paths = targets()
    prior_attempt = verify_prior_attempt(paths)
    identities = {str(p): (p.stat().st_dev, p.stat().st_ino) for p in paths}
    no_live_users(paths)
    proofs, extra = verify_evidence(), additional_evidence()
    scan = subprocess.run(['du', '-x', '-B1', '-s', *map(str, paths)], capture_output=True, text=True)
    require(scan.returncode == 0, 'Allocation scan failed')
    sizes = {path: int(size) for size, path in (line.split('\t', 1) for line in scan.stdout.splitlines())}
    require(set(sizes) == set(map(str, paths)), 'Allocation scan target set differs')
    plan = {'status': 'VERIFIED_PLAN', 'namespace': str(NAMESPACE), 'arm': ARM,
        'targets': list(map(str, paths)), 'target_identities': identities, 'proofs': proofs,
        'allocated_bytes': sizes, 'allocated_total': sum(sizes.values()), 'additional_native_evidence': extra,
        'free_bytes_before': shutil.disk_usage(ROOT).free, 'helper_sha256': sha(Path(__file__)),
        'preserved_v1_attempt': prior_attempt,
        'safety_helper_sha256': SAFETY_SHA, 'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'scope': 'Only six fixed old wide survey state directories; all root evidence, sealed incomplete '
                 'census, three captured executables, source snapshots, standalone binaries and every '
                 'normalizer/newcomer namespace remain. No milestone promotion.'}
    if not args.execute:
        print(json.dumps(plan, indent=2))
        return
    require(not DEST.exists(), 'Cleanup already started; inspect receipts before resuming')
    require(shutil.disk_usage(EVIDENCE).free > sum(row['bytes'] for row in extra) + (1 << 30),
            'Insufficient native-log preservation space')
    DEST.mkdir()
    safety.dump_new(DEST / 'plan.json', plan)
    archived_files = []
    for row in extra:
        source, target = Path(row['source']), DEST / 'native-evidence' / row['relative']
        require(sha(source) == row['sha256'] and stat.S_IMODE(source.stat().st_mode) == row['original_mode'],
                'Native diagnostic bytes or source permissions changed')
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        require(sha(target) == row['sha256'] and target.stat().st_size == row['bytes'],
                'Native diagnostic copy bytes differ')
        archived_files.append({**row, 'archive_mode': stat.S_IMODE(target.stat().st_mode),
                               'archive_relative': target.relative_to(DEST).as_posix()})
    safety.dump_new(DEST / 'preservation.json', {'status': 'SEALED', 'files': archived_files,
        'permission_scope': 'Source permission bits are preserved as metadata; archive filesystem modes are recorded separately.'})
    require(verify_evidence() == proofs and targets() == paths, 'Evidence or targets changed')
    require(verify_prior_attempt(paths) == prior_attempt, 'V1 partial evidence or targets changed')
    no_live_users(paths)
    before = shutil.disk_usage(ROOT).free
    for index, path in enumerate(paths):
        safety.canonical_directory(path)
        require(path.parent == ROOT and path.name in CHILDREN
                and (path.stat().st_dev, path.stat().st_ino) == identities[str(path)], 'Deletion target replaced')
        reject_mounts(paths[index:])
        no_live_users(paths[index:])
        repaired = 0
        for directory, _, _, descriptor in os.fwalk(path, follow_symlinks=False):
            info = os.fstat(descriptor)
            require(Path(directory).is_relative_to(path) and stat.S_ISDIR(info.st_mode)
                    and info.st_dev == ROOT.stat().st_dev and info.st_uid in {0, ROOT.stat().st_uid},
                    'Unexpected directory device/owner')
            mode = stat.S_IMODE(info.st_mode)
            if mode & stat.S_IRWXU != stat.S_IRWXU:
                os.fchmod(descriptor, mode | stat.S_IRWXU)
                repaired += 1
        shutil.rmtree(path)
        require(not path.exists(), 'Removal incomplete')
        safety.dump_new(DEST / f'removed-{index + 1:02d}.json',
                        {'path': str(path), 'owner_directory_modes_repaired': repaired})
    after = shutil.disk_usage(ROOT).free
    receipt = {'status': 'COMPLETE', 'removed': list(map(str, paths)),
        'plan_sha256': sha(DEST / 'plan.json'), 'preservation_sha256': sha(DEST / 'preservation.json'),
        'free_bytes_before': before, 'free_bytes_after': after, 'free_bytes_change': after - before,
        'measurement': 'Filesystem free-space delta; disjoint concurrent workloads can affect it.'}
    safety.dump_new(DEST / 'receipt.json', receipt)
    print(json.dumps(receipt))


if __name__ == '__main__':
    main()
