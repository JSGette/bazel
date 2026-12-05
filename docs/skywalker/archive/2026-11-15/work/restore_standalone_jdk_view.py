"""Recreate the original clean JAVA_HOME view over the preserved standalone JDK."""
from pathlib import Path
import hashlib
import json
import os
import subprocess

runtime = Path('/mnt/skywalker-20261113')
source = runtime / 'tools/jdk25-zulu25.0.4'
view = runtime / 'tools/jdk25-view'
link = runtime / 'jdk25'
assert link.is_symlink() and link.resolve(strict=True) == source
assert not view.exists()
names = ('readme.txt', 'Welcome.html', 'lib', 'legal', 'jmods', 'man', 'bin', 'include',
         'conf', 'DISCLAIMER', 'demo', 'REPO.bazel', 'release')
assert all((source / name).exists() for name in names)
view.mkdir()
for name in names:
    (view / name).symlink_to(Path('../jdk25-zulu25.0.4') / name)
temporary = runtime / 'jdk25-view-swap'
assert not temporary.exists()
temporary.symlink_to(view, target_is_directory=True)
os.replace(temporary, link)
java = subprocess.run([str(link / 'bin/java'), '-version'], capture_output=True, text=True, check=True)
record = {'status': 'RESTORED_CLEAN_JAVA_HOME_VIEW', 'java_home': str(link),
          'view': str(view), 'standalone_source': str(source), 'entries': list(names),
          'reason': 'Remote JDK extraction contains generated BUILD.bazel; local_java_repository writes its own BUILD.bazel before linking Java home files.',
          'jdk_payload_modified': False, 'java_version': java.stderr,
          'source_release_sha256': hashlib.sha256((source / 'release').read_bytes()).hexdigest()}
destination = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-paging/jdk-view-after-purge.json')
with destination.open('x') as output:
    json.dump(record, output, indent=2)
    output.write('\n')
print(json.dumps(record))
