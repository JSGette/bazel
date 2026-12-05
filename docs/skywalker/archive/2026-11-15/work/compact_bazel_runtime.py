"""Repack the purged runtime into a fresh 8 GiB image; retain old image until final verification."""
from pathlib import Path
import datetime
import hashlib
import json
import os
import stat
import subprocess
import sys

root = Path('/mnt/skywalker-20261113')
stage = Path('/mnt/skywalker-compact-20261114')
storage = Path('/mnt/e/CodexTaskStorage/SkyWalker-20261113')
old_image = storage / 'skywalker-runtime.ext4'
new_image = storage / 'skywalker-runtime-compact.ext4'
results = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results')
receipt_path = results / 'bazel-purge-runtime-compaction.json'
manifest_path = results / 'bazel-purge-runtime-preserved-manifest.json'


def run(args):
    result = subprocess.run(args, capture_output=True, text=True)
    assert result.returncode == 0, (args, result.returncode, result.stdout, result.stderr)
    return result.stdout + result.stderr


def inventory(directory):
    entries = {}
    for current, dirs, files in os.walk(directory, followlinks=False):
        if Path(current) == directory:
            dirs[:] = [name for name in dirs if name != 'lost+found']
        for name in dirs + files:
            path = Path(current) / name
            info = path.lstat()
            row = {'mode': info.st_mode, 'uid': info.st_uid, 'gid': info.st_gid}
            if stat.S_ISLNK(info.st_mode):
                row['link'] = os.readlink(path)
            elif stat.S_ISREG(info.st_mode):
                row.update(bytes=info.st_size, mtime_ns=info.st_mtime_ns)
                with path.open('rb') as stream:
                    row['sha256'] = hashlib.file_digest(stream, 'sha256').hexdigest()
            else:
                assert stat.S_ISDIR(info.st_mode), path
            entries[path.relative_to(directory).as_posix()] = row
    return entries


def assert_inactive(directory):
    for process in Path('/proc').iterdir():
        if not process.name.isdigit() or int(process.name) == os.getpid():
            continue
        try:
            refs = [(process / 'cwd').resolve(strict=True), (process / 'exe').resolve(strict=True)]
            for fd in (process / 'fd').iterdir():
                try:
                    refs.append(fd.resolve(strict=True))
                except OSError:
                    pass
            assert not any(p == directory or p.is_relative_to(directory) for p in refs), (process.name, refs)
        except (OSError, RuntimeError):
            continue


def detach_mount(directory, image):
    assert_inactive(directory)
    device = run(['findmnt', '-no', 'SOURCE', str(directory)]).strip()
    assert run(['losetup', '-n', '-O', 'BACK-FILE', device]).strip() == str(image)
    run(['umount', str(directory)])
    seen = set()
    for process in Path('/proc').iterdir():
        if not process.name.isdigit():
            continue
        try:
            namespace = str((process / 'ns/mnt').readlink())
            if namespace in seen:
                continue
            seen.add(namespace)
            mounts = [line for line in (process / 'mountinfo').read_text().splitlines()
                      if line.split()[4] == str(directory)]
            if not mounts:
                continue
            comm = (process / 'comm').read_text().strip()
            assert comm in {'polkitd', 'wsl-pro-service'}, (process.name, comm, mounts)
            assert all((' - ext4 ' + device + ' ') in line for line in mounts), mounts
            run(['nsenter', '-t', process.name, '-m', '--', 'umount', str(directory)])
        except (FileNotFoundError, ProcessLookupError):
            continue
    # No loop association may remain before Windows swaps these files.
    assert not run(['losetup', '-j', str(image)]).strip(), image


if '--verify-final' in sys.argv:
    record = json.loads(receipt_path.read_text())
    assert record['status'] == 'COPIED_VERIFIED_DETACHED'
    assert old_image.stat().st_size == 8 * 1024**3
    assert not subprocess.run(['mountpoint', '-q', str(root)]).returncode == 0
    run(['mount', '-o', 'loop,noatime,nodev,nosuid', str(old_image), str(root)])
    assert inventory(root) == json.loads(manifest_path.read_text())
    run([str(root / 'jdk25/bin/java'), '-version'])
    record.update(status='COMPACTED_REMOUNTED_VERIFIED', finished_utc=datetime.datetime.now(datetime.timezone.utc).isoformat(),
                  final_file_bytes=old_image.stat().st_size, preserved_file_hashes_verified=True)
    receipt_path.write_text(json.dumps(record, indent=2) + '\n')
    print(json.dumps(record))
    sys.exit(0)

assert not receipt_path.exists() and not manifest_path.exists() and not new_image.exists()
assert old_image.resolve(strict=True) == old_image and old_image.stat().st_size == 80 * 1024**3
assert not old_image.is_symlink() and new_image.parent.resolve(strict=True) == storage
assert_inactive(root)
assert subprocess.run(['mountpoint', '-q', str(root)]).returncode == 0
assert not stage.exists()
stage.mkdir()
before = inventory(root)
manifest_path.write_text(json.dumps(before, sort_keys=True) + '\n')
print(json.dumps({'preserved_entries': len(before), 'content_bytes': sum(row.get('bytes', 0) for row in before.values())}), flush=True)
with new_image.open('xb') as output:
    output.truncate(8 * 1024**3)
run(['mkfs.ext4', '-F', '-m', '0', '-L', 'skywalker', str(new_image)])
run(['mount', '-o', 'loop,noatime,nodev,nosuid', str(new_image), str(stage)])
run(['rsync', '-aHAX', '--numeric-ids', '--exclude=/lost+found', '--', str(root) + '/', str(stage) + '/'])
assert inventory(stage) == before
assert inventory(root) == before
print('All preserved contents and file metadata match the compact copy', flush=True)
os.sync()
detach_mount(stage, new_image)
fsck = run(['e2fsck', '-fn', str(new_image)])
detach_mount(root, old_image)
record = {'status': 'COPIED_VERIFIED_DETACHED', 'old_image': str(old_image), 'new_image': str(new_image),
          'original_file_bytes': 80 * 1024**3, 'compact_file_bytes': 8 * 1024**3,
          'preserved_entries': len(before), 'preserved_content_bytes': sum(row.get('bytes', 0) for row in before.values()),
          'manifest_sha256': hashlib.sha256(manifest_path.read_bytes()).hexdigest(),
          'fsck': fsck, 'started_utc': datetime.datetime.now(datetime.timezone.utc).isoformat()}
receipt_path.write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps(record))
