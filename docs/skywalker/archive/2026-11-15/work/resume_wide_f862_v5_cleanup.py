"""Resume the sealed fixed v5 cleanup after a fail-closed live-process inspection stop."""
import json
import os
from pathlib import Path
import shutil
import cleanup_wide_f862_v5 as cleanup

evidence = cleanup.DESTINATION
plan = cleanup.read(evidence / 'plan.json')
preservation = cleanup.read(evidence / 'preservation.json')
cleanup.require(not (evidence / 'receipt.json').exists(), 'Cleanup is already complete')
cleanup.require(not (evidence / 'resume-1.json').exists(), 'This resume attempt already exists')
cleanup.require(plan['helper_sha256'] == cleanup.sha(Path(cleanup.__file__)),
                'Original cleanup implementation changed')
expected = [cleanup.NAMESPACE / arm / child for arm in cleanup.ARMS for child in cleanup.CHILDREN
            if cleanup.NAMESPACE / arm / child != cleanup.SEED]
cleanup.require(plan['namespace'] == str(cleanup.NAMESPACE)
                and plan['targets'] == [str(path) for path in expected], 'Sealed allowlist differs')
cleanup.require(cleanup.verify_evidence() == plan['proofs'], 'Captured proofs changed')
cleanup.require(preservation['status'] == 'SEALED'
                and preservation['files'] == plan['additional_native_evidence'], 'Preservation differs')
for row in preservation['files']:
    path = cleanup.safe_child(evidence / 'native-evidence', row['relative'])
    cleanup.require(path.stat().st_size == row['bytes'] and cleanup.sha(path) == row['sha256'],
                    'Preserved native diagnostic changed')
cleanup.canonical_directory(cleanup.NAMESPACE)
cleanup.canonical_directory(cleanup.SEED)
done = []
for index, path in enumerate(expected, 1):
    receipt = evidence / f'removed-{index:02d}.json'
    if receipt.exists():
        cleanup.require(len(done) == index - 1 and cleanup.read(receipt)['path'] == str(path)
                        and not path.exists() and not path.is_symlink(), 'Invalid removal receipt')
        done.append(path)
    else:
        cleanup.canonical_directory(path)
        cleanup.require(path.stat().st_dev == cleanup.NAMESPACE.stat().st_dev,
                        'Remaining target device differs')
remaining = expected[len(done):]
cleanup.require(len(expected) == 17 and remaining, 'No expected remainder')
for line in Path('/proc/self/mountinfo').read_text().splitlines():
    mount = Path(line.split()[4].replace('\\040', ' ').replace('\\011', '\t')
                 .replace('\\012', '\n').replace('\\134', '\\'))
    cleanup.require(not any(mount == path or mount.is_relative_to(path) for path in remaining),
                    'Mounted descendant in remaining target')
cleanup.no_live_users(expected)
cleanup.require(shutil.rmtree.avoids_symlink_attacks, 'Linux fd-based removal required')
cleanup.dump_new(evidence / 'resume-1.json', {
    'reason': 'Original deletion stopped after seven roots when an active native-test process exposed an inaccessible descriptor; the conservative process check aborted before the next deletion.',
    'plan_sha256': cleanup.sha(evidence / 'plan.json'),
    'already_removed': [str(path) for path in done],
    'remaining': [str(path) for path in remaining], 'helper_sha256': cleanup.sha(Path(__file__)),
    'original_helper_sha256': cleanup.sha(Path(cleanup.__file__)),
})
for index, path in enumerate(remaining, len(done) + 1):
    cleanup.canonical_directory(path)
    cleanup.require(path.parent.name in cleanup.ARMS and path.parent.parent == cleanup.NAMESPACE
                    and path.name in cleanup.CHILDREN and path != cleanup.SEED,
                    'Deletion target escaped fixed namespace')
    cleanup.no_live_users(expected)
    changed = cleanup.make_owned_directories_removable(path)
    shutil.rmtree(path)
    cleanup.require(not path.exists(), 'Removal incomplete')
    cleanup.dump_new(evidence / f'removed-{index:02d}.json',
                     {'path': str(path), 'owner_directory_modes_repaired': changed})
    print(json.dumps({'removed': str(path)}), flush=True)
cleanup.canonical_directory(cleanup.SEED)
after = shutil.disk_usage(cleanup.NAMESPACE).free
receipt = {'status': 'COMPLETE', 'removed': [str(path) for path in expected],
    'retained_warm_seed': str(cleanup.SEED), 'plan_sha256': cleanup.sha(evidence / 'plan.json'),
    'preservation_sha256': cleanup.sha(evidence / 'preservation.json'),
    'resume_sha256': cleanup.sha(evidence / 'resume-1.json'),
    'free_bytes_before': plan['free_bytes_before'], 'free_bytes_after': after,
    'free_bytes_change': after - plan['free_bytes_before'],
    'measurement': 'Filesystem free-space delta across both attempts; concurrent jobs and hardlinks can affect it.'}
cleanup.dump_new(evidence / 'receipt.json', receipt)
print(json.dumps(receipt), flush=True)
