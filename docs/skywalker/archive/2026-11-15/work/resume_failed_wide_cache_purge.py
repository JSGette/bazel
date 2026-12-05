"""Finish the recorded purge after readonly Go module directories blocked unlink."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
evidence = work / 'results/skywalker-m3-wide-three/failed-v3-v4-cache-purge'
plan = json.loads((evidence / 'plan.json').read_text())
namespace = Path('/home/jgett/skywalker-m3-wide-20261114')
roots = {namespace / version / arm for version, arm in
    [('f862b1ba-v3', 'candidate'), ('f862b1ba-v3', 'upstream'), ('f862b1ba-v4', 'upstream')]}
targets = [Path(value) for value in plan['targets']]
assert not (evidence / 'receipt.json').exists()
assert namespace.resolve(strict=True) == namespace
for path in targets:
    assert path.parent in roots and path.is_relative_to(namespace)
    assert path.name in ('base', 'user', 'repo-cache', 'repo-contents', 'disk-cache', 'tmp')
    if path.exists():
        assert path.is_dir() and not path.is_symlink() and path.resolve(strict=True) == path
for process in Path('/proc').iterdir():
    if not process.name.isdigit():
        continue
    try:
        argv = (process / 'cmdline').read_bytes().split(b'\0')
    except (FileNotFoundError, ProcessLookupError, PermissionError):
        continue
    assert not any(str(root).encode() in arg for root in roots for arg in argv), process.name
with (evidence / 'readonly-retry.json').open('x') as stream:
    json.dump({'reason': 'First attempt encountered PermissionError unlinking sqlite3_opt_userauth_omit.cgo1.go inside the old candidate base; partial deletions retained.',
        'repair': 'Grant owner rwx only to real directories inside exact planned roots, never following symlinks; then remove only those planned roots.',
        'script_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest()}, stream, indent=2)
directories = 0
for target in targets:
    if not target.exists():
        continue
    assert target.resolve(strict=True) == target
    pending = [target]
    while pending:
        directory = pending.pop()
        info = directory.lstat()
        assert stat.S_ISDIR(info.st_mode) and not stat.S_ISLNK(info.st_mode)
        assert directory.resolve(strict=True).is_relative_to(target)
        os.chmod(directory, stat.S_IMODE(info.st_mode) | stat.S_IRWXU, follow_symlinks=False)
        directories += 1
        with os.scandir(directory) as entries:
            pending.extend(Path(entry.path) for entry in entries if entry.is_dir(follow_symlinks=False))
    assert target.resolve(strict=True) == target and target.parent in roots
    shutil.rmtree(target)
    assert not target.exists()
    print(json.dumps({'removed': str(target)}), flush=True)
after = shutil.disk_usage(namespace).free
receipt = {'status': 'COMPLETE', 'removed': [str(path) for path in targets],
    'owner_directory_modes_checked': directories, 'free_bytes_before': plan['free_bytes_before'],
    'free_bytes_after': after, 'free_bytes_change': after-plan['free_bytes_before'],
    'scope': 'Filesystem free-space delta across both attempts; logs and root evidence preserved.',
    'plan_sha256': hashlib.sha256((evidence / 'plan.json').read_bytes()).hexdigest()}
with (evidence / 'receipt.json').open('x') as stream:
    json.dump(receipt, stream, indent=2)
    stream.write('\n')
print(json.dumps(receipt), flush=True)
