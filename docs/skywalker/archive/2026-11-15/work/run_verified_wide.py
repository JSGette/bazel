"""Verify the frozen wide-three capability harness and run one registered arm."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess
import sys

arm = sys.argv[1]
assert arm in ('upstream', 'candidate-68209348')
root = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-m3-wide-three')
frozen = root / 'frozen-harness-68209348-r2'
bundle = json.loads((frozen / 'bundle-sha256.json').read_text())
for name, expected in bundle['files'].items():
    with (frozen / name).open('rb') as stream:
        assert hashlib.file_digest(stream, 'sha256').hexdigest() == expected, name
disk = shutil.disk_usage('/mnt/skywalker-20261113')
assert disk.free > 12 * 1024**3, disk
manifest = frozen / (arm + '-wide-three-prepared-v1.json')
print(json.dumps({'arm': arm, 'runtime_available_bytes': disk.free,
                  'manifest': str(manifest), 'concurrent_native_builds': False}), flush=True)
raise SystemExit(subprocess.call([sys.executable, str(frozen / 'skywalker/scripts/skywalker/workload_smoke.py'),
                                  str(manifest), 'datadog_wide_three']))
