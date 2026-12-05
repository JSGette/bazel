"""Retire the exact empty diagnostic cohort, preserving its final raw counters."""
from pathlib import Path
import json
import sys
sys.path.insert(0, '/home/jgett/skywalker-m0-tools-v4')
import cgroup_accounting as cg

root = Path('/sys/fs/cgroup/skywalker-20261114/skywalker-cg-12848e25d33d4b1cb3c90b5bd0d73822')
expected = {'': 68033, 'control': 68077, 'observer': 68165, 'launcher': 68209,
            'blaze_110727_spawns.slice': 68253,
            'blaze_110727_spawns.slice/skywalker_m0_counter_retention': 68297}
evidence = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-m0/v4-preflight-1')
manifest = json.loads((evidence / 'pilot-000-observed/run.json').read_text())
assert manifest['control_placement'] == '0::' + str(root / 'control').removeprefix('/sys/fs/cgroup')
actual = {'': root.stat().st_ino}
for path in root.rglob('*'):
    if path.is_dir():
        actual[path.relative_to(root).as_posix()] = path.stat().st_ino
assert actual == expected
records = {}
for relative, inode in expected.items():
    path = root / relative
    assert not path.is_symlink() and path.resolve(strict=True) == path and path.stat().st_ino == inode
    record = cg.snapshot(path)
    assert record['files']['cgroup.events']['populated'] == 0
    assert record['files']['cgroup.procs'] == ''
    records[relative] = record
with (evidence / 'postfailure-counter-recovery.json').open('x') as output:
    json.dump({'status': 'POST_FAILURE_DIAGNOSTIC_ONLY', 'original_run_remains_failed': True,
               'expected_inodes': expected, 'raw': records}, output, indent=2)
for relative in sorted(expected, key=lambda item: (item.count('/'), len(item)), reverse=True):
    path = root / relative
    assert path.stat().st_ino == expected[relative]
    assert cg.flat_counters((path / 'cgroup.events').read_text())['populated'] == 0
    path.rmdir()
with (evidence / 'postfailure-retirement.json').open('x') as output:
    json.dump({'removed_empty_directories': len(expected), 'cohort_absent': not root.exists(),
               'original_run_remains_failed': True}, output, indent=2)
print('Retired six verified empty diagnostic cgroup directories; original run remains failed.')
