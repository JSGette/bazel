from pathlib import Path
import hashlib
import json
import os
import re
import zipfile

runtime = Path('/mnt/skywalker-20261113/reference-tests')
jar = runtime / 'sqlite-jdbc-3.54.1.0.jar'
assert hashlib.sha256(jar.read_bytes()).hexdigest() == 'f8dce420a6016278497f4f0560f65602b9db858de141b541cf91a4644ebe4639'
with zipfile.ZipFile(jar) as archive:
    native = archive.read('org/sqlite/native/Linux/x86_64/libsqlitejdbc.so')
expected_hash = hashlib.sha256(native).hexdigest()
native_dir = runtime / 'native'
native_dir.mkdir(exist_ok=True)
preserved = native_dir / 'libsqlitejdbc.so'
preserved.write_bytes(native)
assert hashlib.sha256(preserved.read_bytes()).hexdigest() == expected_hash
campaign = runtime / 'crash-campaign-01'
start = (campaign / 'crash-campaign.started').stat().st_mtime_ns
task_uid = (campaign / 'crash-campaign.started').stat().st_uid
end = (campaign / 'trial-0210.log').stat().st_mtime_ns
mapped = set()
inaccessible = []
for proc in Path('/proc').iterdir():
    if not proc.name.isdigit():
        continue
    try:
        maps = (proc / 'maps').read_text()
    except FileNotFoundError:
        continue
    except PermissionError:
        inaccessible.append({'pid': proc.name, 'uid': proc.stat().st_uid})
        continue
    for line in maps.splitlines():
        if '/tmp/sqlite-3.54.1.0-' in line:
            mapped.add(line.split()[-1])
assert not inaccessible, inaccessible
pattern = re.compile(r'sqlite-3\.54\.1\.0-[0-9a-f-]{36}-libsqlitejdbc\.so')
verified, skipped = [], []
for path in Path('/tmp').iterdir():
    if not pattern.fullmatch(path.name) or path.is_symlink():
        continue
    stat = path.stat()
    if stat.st_uid != task_uid or not start <= stat.st_mtime_ns <= end:
        continue
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    entry = {'path': str(path), 'bytes': stat.st_size, 'mtime_ns': stat.st_mtime_ns, 'inode': stat.st_ino, 'sha256': digest}
    if digest != expected_hash or str(path) in mapped:
        skipped.append(entry)
    else:
        verified.append(entry)
manifest = {'preserved_native': str(preserved), 'native_sha256': expected_hash,
            'campaign_start_ns': start, 'campaign_end_ns': end, 'mapped': sorted(mapped),
            'inaccessible_foreign_processes': inaccessible, 'verified': verified, 'skipped': skipped}
manifest_path = runtime / 'crash-campaign-01-tmp-cleanup-manifest.json'
manifest_path.write_text(json.dumps(manifest, indent=2) + '\n')
removed_bytes = 0
for entry in verified:
    path = Path(entry['path'])
    current = path.stat()
    assert current.st_ino == entry['inode'] and current.st_mtime_ns == entry['mtime_ns']
    path.unlink()
    lock = Path(str(path) + '.lck')
    if lock.exists() and not lock.is_symlink():
        lock_stat = lock.stat()
        if lock_stat.st_uid == task_uid and lock_stat.st_size == 0 and start <= lock_stat.st_mtime_ns <= end:
            lock.unlink()
    removed_bytes += entry['bytes']
print(json.dumps({'verified_files_removed': len(verified), 'bytes_recovered': removed_bytes,
                  'skipped': skipped, 'native_sha256': expected_hash, 'manifest': str(manifest_path)}))
