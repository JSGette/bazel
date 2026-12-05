"""Create a new immutable-name instrumentation tool directory from reviewed source files."""
from pathlib import Path
import hashlib
import json
import re
import sys

version = sys.argv[1]
assert re.fullmatch(r'v[1-9][0-9]*', version)
source = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker/scripts/skywalker')
destination = Path('/home/jgett/skywalker-m0-tools-' + version)
assert not destination.exists() and destination.parent.resolve() == destination.parent
destination.mkdir(mode=0o700)
names = ('run_instrumentation.py', 'qualify_instrumentation.py', 'benchmark.py',
         'cgroup_accounting.py', 'qualify_bazel_cgroups.py', 'test_qualify_instrumentation.py',
         'test_run_instrumentation.py', 'm0-instrumentation-preregistration-template.json')
hashes = {}
for name in names:
    data = (source / name).read_bytes()
    (destination / name).write_bytes(data)
    hashes[name] = hashlib.sha256(data).hexdigest()
(destination / 'frozen-source.json').write_text(json.dumps(hashes, indent=2) + '\n')
print(json.dumps({'directory': str(destination), 'source_sha256': hashes}))
