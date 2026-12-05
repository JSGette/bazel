"""Plan or retire only the six stopped wide216 completed-census state directories.

The sealed complete scoped census and successful native build/output evidence remain unchanged.
This is unrelated to every normalizer/newcomer namespace. Only root may execute deletion.
"""
import argparse
import datetime
import json
import hashlib
import os
from pathlib import Path
import shutil
import stat
import subprocess

import cleanup_wide_f862_v5 as safety

NAMESPACE = Path('/home/jgett/skywalker-m3-wide-20261114/aef21097-survey-v1')
ARM = 'candidate_action_paging_zero'
ROOT = NAMESPACE / ARM
EVIDENCE = safety.WORK / 'results/skywalker-m3-wide-three/aef21097-survey-v1'
CAPTURE = EVIDENCE / (ARM + '-capture')
DEST = EVIDENCE / 'cache-cleanup-v1'
STATUS = safety.WORK.parent / 'outputs/SkyWalker-status.json'
STATUS_ENTRY_SHA = 'a70c4c7ea9b45abcae635051abed3a64264a480291f88dba31bcad659ae39c28'
PRECEDENT_SHA = 'f3670f7c8d1ca6d28c42c36c4ace412ead159d361b6fe2fccc4c1ffc9f109e82'
CHILDREN = ('base', 'user', 'repo-cache', 'repo-contents', 'disk-cache', 'tmp')
BUNDLE_SHA = 'c9644b077f66c9cdf97e9b13c96a4a997a200e6cb21d6fa5c239e1c2156cb9e0'
CAPTURE_SHA = '63ece12ff42041ce650aa03bebf8e4ec6e55bca08c027adbe6fb51cfcaccec9e'
ASSESSMENT_SHA = '094b06d1877d507018bfede1f876f23e37a49702aa22b3790239a3b681afb062'
SAFETY_SHA = '76b98089206900f2c79273de958bde98438f9c0078c7882009da05e0a8b73d35'
EQUALITY_SHA = '7f47b6dbe6e0c8f609a92c2d38edf931059ddc2fb1ada6aad8832561fa6a8860'
RAW_BINDING_SHA = '1d7d1eb7b24f31a4b588057309558bd93941410c97ac25efc7d7e1de36bf6aff'
KNOWN_ALIASES = {'base/java.log': 'java.log.jgette.jgett.log.java.20261115-063945.3118556'}
require, sha, read = safety.require, safety.sha, safety.read


def recorded_complete_entry(status=None):
    entry = (read(STATUS) if status is None else status)['post_checkpoint_prototypes']['wide_runfiles_shape_survey_attempts']['aef21097-survey-v1']
    encoded = json.dumps(entry, sort_keys=True, separators=(',', ':')).encode()
    require(hashlib.sha256(encoded).hexdigest() == STATUS_ENTRY_SHA,
            'Recorded complete scoped census entry changed or missing; inspect before cleanup')
    require(sha(EVIDENCE / 'survey-v3-run-binding.json') == RAW_BINDING_SHA, 'Raw replay binding changed')
    require(entry['status'] == 'COMPLETE_SCOPED_RUNFILES_CENSUS_PASS'
            and entry['source_revision'] == 'aef210974e8210204cdaa61a9e35bd94887474ff'
            and entry['source_snapshot'] == 'paging216'
            and entry['bundle_sha256'] == BUNDLE_SHA
            and entry['capture_sha256'] == CAPTURE_SHA and entry['assessment_sha256'] == ASSESSMENT_SHA
            and entry['exact_three_upstream_output_bytes'] is True and entry['raw_binding'] == read(EVIDENCE / 'survey-v3-run-binding.json')
            and entry['qualification'] == 'M3_HOLD' and entry['performance_claim'] is False,
            'Recorded scoped census/output qualification differs')
    return entry


def verify_members(directory, members):
    require(directory.resolve(strict=True) == directory and not directory.is_symlink(), 'Noncanonical evidence directory')
    actual = set()
    for path in directory.rglob('*'):
        require(not path.is_symlink(), 'Symlink in retained evidence')
        if path.is_file():
            actual.add(path.relative_to(directory).as_posix())
    require(actual == set(members), 'Retained evidence membership differs')
    for name, digest in members.items():
        require(sha(safety.safe_child(directory, name)) == digest, 'Retained member changed: ' + name)


def verify_evidence():
    entry = recorded_complete_entry()
    frozen = EVIDENCE / 'frozen'
    require(sha(safety.WORK / 'cleanup_wide_3ca6_survey_v1.py') == PRECEDENT_SHA, 'Audited precedent changed')
    require(sha(Path(safety.__file__)) == SAFETY_SHA, 'Reviewed safety helper changed')
    require(sha(frozen / 'bundle-sha256.json') == BUNDLE_SHA, 'Frozen survey bundle changed')
    members = read(frozen / 'bundle-sha256.json')['files']
    verify_members(frozen, {**members, 'bundle-sha256.json': BUNDLE_SHA})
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
            and sum(row['bytes'] for row in captured['files'].values()) == 4636446006,
            'Sealed capture count or byte total differs')
    verify_members(CAPTURE, {**{name: row['sha256'] for name, row in captured['files'].items()},
                            'capture.json': CAPTURE_SHA, 'assessment.json': ASSESSMENT_SHA})
    for name, row in captured['files'].items():
        path = safety.safe_child(CAPTURE, name)
        require(path.stat().st_size == row['bytes'] and sha(path) == row['sha256'],
                'Retained evidence changed: ' + name)
    summary = assessment['runfiles_shape_survey']['summary']
    require(assessment['arm'] == ARM and assessment['bundle_sha256'] == BUNDLE_SHA
            and assessment['status'] == 'EXACT_OUTPUTS_AND_COMPLETE_SCOPED_RUNFILES_CENSUS_PASS'
            and assessment['runfiles_shape_survey']['status'] == 'COMPLETE_SCOPED_CENSUS'
            and summary['eligible'] == 23 and summary['records'] == summary['complete'] == 23
            and summary['budget_skipped'] == 0
            and all(summary[name] == 0 for name in
                    ('truncated', 'concurrency_skipped', 'record_limit_skipped'))
            and entry['runfiles_shape_survey'] == assessment['runfiles_shape_survey']
            and entry['executables'] == assessment['executables']
            and assessment['qualification'] == 'M3_HOLD' and assessment['performance_claim'] is False,
            'Complete scoped census outcome changed')
    binding = read(EVIDENCE / 'survey-v3-run-binding.json')
    require(binding['status'] == 'SURVEY_V3_RAW_BINDING_PASS'
            and binding['bundle_sha256'] == BUNDLE_SHA and binding['capture_sha256'] == CAPTURE_SHA
            and binding['assessment_sha256'] == ASSESSMENT_SHA and binding['run_root'] == str(ROOT)
            and binding['evidence'] == str(EVIDENCE) and binding['active_owned_processes'] == []
            and binding['captured_files'] == {name: row['sha256'] for name, row in captured['files'].items()}
            and binding['qualification'] == 'M3_HOLD' and binding['performance_claim'] is False
            and binding['paging_coverage'] is False and binding['heap_qualification'] is False
            and binding['whole_object_closure'] is False, 'Raw replay qualification/binding changed')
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
    for relative in ('base/java.log', 'base/server/jvm.out'):
        source = ROOT / relative
        row = captured['files']['run/' + relative]
        metadata = diagnostic_metadata(source)
        require(row['source'] == str(source) and row['bytes'] == metadata['bytes']
                and row['sha256'] == metadata['sha256'], 'Original captured diagnostic changed')
    return {'bundle_sha256': BUNDLE_SHA, 'capture_sha256': CAPTURE_SHA,
            'assessment_sha256': ASSESSMENT_SHA, 'retained_files': 32, 'retained_bytes': 4636446006,
            'census': 'COMPLETE_SCOPED_CENSUS', 'native_build': 'CAPABILITY_PROBE_PASS',
            'recorded_entry_sha256': STATUS_ENTRY_SHA, 'raw_binding_sha256': RAW_BINDING_SHA, 'census_summary': summary,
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


def diagnostic_metadata(path):
    base = ROOT / 'base'
    relative = path.relative_to(ROOT).as_posix()
    require(path.parent.resolve(strict=True) == path.parent and path.is_file(), 'Noncanonical diagnostic parent/file')
    link = os.readlink(path) if path.is_symlink() else None
    require(link == KNOWN_ALIASES.get(relative), 'New or changed native diagnostic alias')
    resolved = path.resolve(strict=True)
    require(resolved.is_relative_to(base) and stat.S_ISREG(resolved.stat().st_mode), 'Diagnostic escaped owned base')
    if link is None:
        require(resolved == path, 'Unexpected diagnostic alias')
    else:
        require(resolved == base / link, 'Known diagnostic alias resolved elsewhere')
    return {'source': str(path), 'relative': relative, 'bytes': path.stat().st_size,
            'original_mode': stat.S_IMODE(path.stat().st_mode), 'sha256': sha(path),
            'source_symlink_target': link, 'resolved_source': str(resolved)}


def additional_evidence():
    base = ROOT / 'base'
    candidates = [p for p in base.iterdir() if p.is_file()]
    for name in ('server', 'bazel-remote-logs', 'skywalker'):
        candidates += [p for p in (base / name).rglob('*') if p.is_file()]
    rows = [diagnostic_metadata(path) for path in sorted(candidates)]
    require(len({row['relative'] for row in rows}) == len(rows), 'Duplicate diagnostic path')
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true')
    args = parser.parse_args()
    require(os.name == 'posix' and os.geteuid() == 0 and shutil.rmtree.avoids_symlink_attacks,
            'Linux root process inspection and fd-based deletion required')
    paths = targets()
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
        'recorded_complete_entry_sha256': STATUS_ENTRY_SHA,
        'adapted_from': {'helper': 'cleanup_wide_3ca6_survey_v1.py', 'sha256': PRECEDENT_SHA},
        'safety_helper_sha256': SAFETY_SHA, 'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'scope': 'Only six fixed old wide survey state directories; all root evidence, sealed complete scoped '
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
    safety.dump_new(DEST / 'recorded-complete-entry.json', recorded_complete_entry())
    archived_files = []
    for row in extra:
        source, target = Path(row['source']), DEST / 'native-evidence' / row['relative']
        require(diagnostic_metadata(source) == row,
                'Native diagnostic bytes or source permissions changed')
        target.parent.mkdir(parents=True, exist_ok=True)
        with source.open('rb') as original, target.open('xb') as archived:
            shutil.copyfileobj(original, archived, 1 << 20)
        require(sha(target) == row['sha256'] and target.stat().st_size == row['bytes'],
                'Native diagnostic copy bytes differ')
        archived_files.append({**row, 'archive_mode': stat.S_IMODE(target.stat().st_mode),
                               'archive_relative': target.relative_to(DEST).as_posix()})
    safety.dump_new(DEST / 'preservation.json', {'status': 'SEALED', 'files': archived_files,
        'permission_scope': 'Source permission bits are preserved as metadata; archive filesystem modes are recorded separately.'})
    require(verify_evidence() == proofs and targets() == paths and additional_evidence() == extra,
            'Evidence or targets changed')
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
        require((path.stat().st_dev, path.stat().st_ino) == identities[str(path)], 'Deletion target replaced during preparation')
        reject_mounts((path,))
        shutil.rmtree(path)
        require(not os.path.lexists(path), 'Removal incomplete')
        safety.dump_new(DEST / f'removed-{index + 1:02d}.json',
                        {'path': str(path), 'owner_directory_modes_repaired': repaired})
    after = shutil.disk_usage(ROOT).free
    receipt = {'status': 'COMPLETE', 'removed': list(map(str, paths)),
        'plan_sha256': sha(DEST / 'plan.json'), 'preservation_sha256': sha(DEST / 'preservation.json'),
        'recorded_entry_sha256': STATUS_ENTRY_SHA,
        'recorded_entry_archive_sha256': sha(DEST / 'recorded-complete-entry.json'),
        'free_bytes_before': before, 'free_bytes_after': after, 'free_bytes_change': after - before,
        'measurement': 'Filesystem free-space delta; disjoint concurrent workloads can affect it.'}
    safety.dump_new(DEST / 'receipt.json', receipt)
    print(json.dumps(receipt))


if __name__ == '__main__':
    main()
