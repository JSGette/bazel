"""Keep the single required JDK independent of historical Bazel output caches."""
from pathlib import Path
import hashlib
import json
import os
import shutil
import subprocess

runtime = Path('/mnt/skywalker-20261113')
source = Path('/home/jgett/skycache-20261029/vanilla-build-output/external/rules_java++toolchains+remotejdk25_linux').resolve(strict=True)
target = runtime / 'tools/jdk25-zulu25.0.4'
assert source.is_dir() and not target.exists()


def inventory(root):
    result = {}
    for directory, dirs, files in os.walk(root, followlinks=False):
        for name in dirs + files:
            path = Path(directory) / name
            relative = path.relative_to(root).as_posix()
            if path.is_symlink():
                assert not os.path.isabs(os.readlink(path)), path
                assert path.resolve().is_relative_to(root), path
                result[relative] = {'link': os.readlink(path)}
            elif path.is_file():
                with path.open('rb') as stream:
                    result[relative] = {'sha256': hashlib.file_digest(stream, 'sha256').hexdigest(),
                                        'bytes': path.stat().st_size, 'mode': path.stat().st_mode & 0o777}
    return result


before = inventory(source)
shutil.copytree(source, target, symlinks=True)
assert inventory(target) == before
java = subprocess.run([str(target / 'bin/java'), '-version'], capture_output=True, text=True, check=True)
link_root = runtime / 'jdk25'
assert link_root.is_dir() and not link_root.is_symlink()
assert all(path.is_symlink() and path.resolve().is_relative_to(source) for path in link_root.iterdir())
old = runtime / 'jdk25-old-cache-links'
assert not old.exists()
link_root.rename(old)
link_root.symlink_to(target, target_is_directory=True)
assert subprocess.run([str(link_root / 'bin/java'), '-version'], capture_output=True).returncode == 0
for path in old.iterdir():
    assert path.is_symlink()
    path.unlink()
old.rmdir()
record = {'source_cache': str(source), 'standalone_jdk': str(target),
          'entries_verified': len(before), 'bytes': sum(v.get('bytes', 0) for v in before.values()),
          'inventory_sha256': hashlib.sha256(json.dumps(before, sort_keys=True).encode()).hexdigest(),
          'java_version': java.stderr, 'cache_dependency_removed': True}
path = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/bazel-purge-jdk-preservation.json')
with path.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
print(json.dumps(record))
