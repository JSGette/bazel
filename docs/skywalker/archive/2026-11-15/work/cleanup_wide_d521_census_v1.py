"""Preserve diagnostics, then retire only the six stopped wide scalar-census caches."""
import argparse
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import tempfile
import cleanup_wide_aef21097_survey_v1 as guarded
import record_wide_configured_target_census_v1 as replay

NAME = 'd5210ada-provider-census-v1'
WORK = replay.prep.WORK
NAMESPACE = Path('/home/jgett/skywalker-m3-wide-20261114') / NAME
ROOT = NAMESPACE / replay.prep.ARM
EVIDENCE = WORK / 'results/skywalker-m3-wide-three' / NAME
DEST = EVIDENCE / 'cache-cleanup-v1'
STATUS = WORK.parent / 'outputs/SkyWalker-status.json'
require, sha, read, dump = replay.prep.require, replay.prep.sha, replay.prep.read, replay.prep.dump
GUARDED_SHA = 'a8288ff24274bb4efc073e44d08129dc41617a3e73fd61e4628e45b87832c397'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute', action='store_true')
    args = parser.parse_args()
    require(os.name == 'posix' and os.geteuid() == 0 and shutil.rmtree.avoids_symlink_attacks,
            'Linux root and fd-based removal required')
    require(sha(Path(guarded.__file__)) == GUARDED_SHA
            and sha(Path(guarded.safety.__file__)) == guarded.SAFETY_SHA, 'Safety helper changed')
    guarded.NAMESPACE, guarded.ROOT = NAMESPACE, ROOT
    alias = os.readlink(ROOT / 'base/java.log')
    require(re.fullmatch(r'java\.log\.[A-Za-z0-9._-]+', alias) is not None, 'Unexpected diagnostic alias')
    guarded.KNOWN_ALIASES = {'base/java.log': alias}
    paths = guarded.targets()
    guarded.no_live_users(paths)
    before_status = STATUS.read_bytes()
    status = json.loads(before_status)
    entry = replay.build_entry(NAME)
    require(entry == status['post_checkpoint_prototypes']['wide_configured_target_census_attempts'][NAME]
            and entry['status'] == 'EXACT_OUTPUTS_AND_COMPLETE_CONFIGURED_TARGET_CENSUS_PASS'
            and entry['returncode'] == 0
            and entry['replayed_error'] is None and entry['exact_three_upstream_output_bytes'],
            'Recorded complete scalar-census evidence differs')
    manifest = read(EVIDENCE / 'frozen' / (replay.prep.ARM + '-prepared.json'))
    command = manifest['commands'][0]
    require(manifest['run_root'] == str(ROOT)
            and command['create_new_directories'] == [str(ROOT / name) for name in
                ('tmp', 'repo-cache', 'repo-contents', 'disk-cache')], 'Registered root differs')
    for argv in (command['argv'], command['shutdown_argv']):
        for option, name in (('output_base', 'base'), ('output_user_root', 'user')):
            require([x for x in argv if x.startswith('--' + option + '=')]
                    == ['--' + option + '=' + str(ROOT / name)], 'Registered output differs')
    for option, name in (('repository_cache', 'repo-cache'), ('repo_contents_cache', 'repo-contents'),
                         ('disk_cache', 'disk-cache')):
        require([x for x in command['argv'] if x.startswith('--' + option + '=')]
                == ['--' + option + '=' + str(ROOT / name)], 'Registered cache differs')
    shutdown = read(ROOT / 'shutdown/result.json')
    require(shutdown['argv'] == command['shutdown_argv'] and shutdown['returncode'] == 0
            and shutdown['timed_out'] is False, 'Shutdown not complete')
    capture = read(EVIDENCE / (replay.prep.ARM + '-capture/capture.json'))
    for relative, row in capture['files'].items():
        source = Path(row['source'])
        require(source.is_file() and sha(source) == row['sha256']
                and source.stat().st_size == row['bytes'], 'Original captured evidence changed')
    extra = guarded.additional_evidence()
    identities = {str(p): (p.stat().st_dev, p.stat().st_ino) for p in paths}
    # The shared scan visits the retained upstream seed first for hardlink accounting.
    # Only the six disposable paths belong to the cleanup allocation total.
    scanned_sizes = guarded.safety.allocated_sizes(paths)
    sizes = {str(path): scanned_sizes[str(path)] for path in paths}
    plan = {'status': 'VERIFIED_PLAN', 'namespace': str(NAMESPACE), 'targets': list(map(str, paths)),
            'target_identities': identities, 'allocated_bytes': sizes,
            'allocated_total': sum(sizes.values()), 'additional_evidence': extra,
            'recorded_cohort': entry, 'helper_sha256': sha(Path(__file__)),
            'guarded_helper_sha256': GUARDED_SHA, 'scope': 'Only six stopped scalar-census state directories'}
    if not args.execute:
        print(json.dumps(plan))
        return
    require(not DEST.exists(), 'Cleanup already started')
    require(shutil.disk_usage(EVIDENCE).free > sum(r['bytes'] for r in extra) + (1 << 30),
            'Insufficient preservation space')
    DEST.mkdir()
    dump(DEST / 'plan.json', plan)
    for row in extra:
        source = Path(row['source'])
        require(guarded.diagnostic_metadata(source) == row, 'Diagnostic changed')
        target = DEST / 'native-evidence' / row['relative']
        target.parent.mkdir(parents=True, exist_ok=True)
        with source.open('rb') as original, target.open('xb') as saved:
            shutil.copyfileobj(original, saved, 1 << 20)
        require(sha(target) == row['sha256'] and target.stat().st_size == row['bytes'], 'Copy differs')
    dump(DEST / 'preservation.json', {'status': 'SEALED', 'files': extra})
    require(STATUS.read_bytes() == before_status and guarded.targets() == paths
            and guarded.additional_evidence() == extra, 'Plan changed before removal')
    guarded.no_live_users(paths)
    before = shutil.disk_usage(ROOT).free
    for index, path in enumerate(paths):
        guarded.safety.canonical_directory(path)
        require(path.parent == ROOT and path.name in guarded.CHILDREN
                and (path.stat().st_dev, path.stat().st_ino) == identities[str(path)], 'Target replaced')
        guarded.reject_mounts(paths[index:])
        guarded.no_live_users(paths[index:])
        repaired = 0
        for directory, _, _, fd in os.fwalk(path, follow_symlinks=False):
            info = os.fstat(fd)
            require(Path(directory).is_relative_to(path) and stat.S_ISDIR(info.st_mode)
                    and info.st_dev == ROOT.stat().st_dev and info.st_uid in {0, ROOT.stat().st_uid},
                    'Unexpected directory ownership/device')
            mode = stat.S_IMODE(info.st_mode)
            if mode & stat.S_IRWXU != stat.S_IRWXU:
                os.fchmod(fd, mode | stat.S_IRWXU)
                repaired += 1
        require((path.stat().st_dev, path.stat().st_ino) == identities[str(path)], 'Target replaced')
        guarded.reject_mounts((path,))
        shutil.rmtree(path)
        require(not os.path.lexists(path), 'Removal incomplete')
        dump(DEST / f'removed-{index + 1:02d}.json', {'path': str(path), 'repaired_directories': repaired})
    after = shutil.disk_usage(ROOT).free
    receipt = {'status': 'COMPLETE', 'removed': list(map(str, paths)), 'plan_sha256': sha(DEST / 'plan.json'),
               'preservation_sha256': sha(DEST / 'preservation.json'),
               'free_bytes_before': before, 'free_bytes_after': after, 'free_bytes_change': after - before,
               'measurement': 'Filesystem free-space delta; disjoint concurrent validation may affect it.'}
    dump(DEST / 'receipt.json', receipt)
    require(STATUS.read_bytes() == before_status, 'Status changed during cleanup; receipt retained')
    updated = deepcopy(status)
    updated['post_checkpoint_prototypes']['wide_configured_target_census_attempts'][NAME]['cache_cleanup'] = {
        **receipt, 'receipt': '../work/results/skywalker-m3-wide-three/' + NAME + '/cache-cleanup-v1/receipt.json',
        'receipt_sha256': sha(DEST / 'receipt.json'), 'performance_claim': False, 'qualification': 'M3_HOLD'}
    with tempfile.NamedTemporaryFile(mode='w', dir=STATUS.parent, encoding='utf-8', newline='\n',
            prefix='.SkyWalker-failed-cache-cleanup-', suffix='.tmp', delete=False) as stream:
        temporary = Path(stream.name)
        json.dump(updated, stream, indent=2)
        stream.write('\n')
    require(STATUS.read_bytes() == before_status, 'Status changed before write; receipt retained')
    os.replace(temporary, STATUS)
    print(json.dumps(receipt))


if __name__ == '__main__':
    main()
