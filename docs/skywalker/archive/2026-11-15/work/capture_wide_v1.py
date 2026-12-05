"""Preserve the timed-out upstream wide-three capability run without changing its outcome."""
from pathlib import Path
import hashlib
import json
import re
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
source = Path('/mnt/skywalker-20261113/evidence/m3-wide-three-upstream-v1-20261114')
destination = work / 'results/skywalker-m3-wide-three/upstream-v1-timeout-evidence'
destination.mkdir(exist_ok=False)
for path in source.iterdir():
    if path.is_file() and not path.is_symlink():
        shutil.copyfile(path, destination / path.name)
shutil.copytree(source / 'shutdown', destination / 'shutdown')
result = json.loads((source / 'result.json').read_text())
assert result['timed_out'] and result['shutdown_returncode'] == 0
log = (source / 'console.log').read_text(errors='replace')
progress = re.findall(r'\[([\d,]+) / ([\d,]+)\]', log)
change = work / 'results/skywalker-runtime-expansion80.json'
shutil.copyfile(change, destination / 'runtime-expansion80.json')
report = {'status': 'PREREGISTERED_CAPABILITY_TIMEOUT',
          'registered_build_timeout_seconds': 900,
          'returncode': result['returncode'], 'timed_out': result['timed_out'],
          'wall_seconds': result['wall_seconds'], 'lifecycle_seconds': result['lifecycle_seconds'],
          'shutdown_returncode': result['shutdown_returncode'],
          'inputs_unchanged': result['inputs_unchanged'], 'binary_unchanged': result['binary_unchanged'],
          'behavior_status': result['output_oracle']['status'],
          'last_reported_action_progress': [int(v.replace(',', '')) for v in progress[-1]],
          'reported_progress_scope': 'Bazel progress display, not a unique completed-action or graph-identity denominator.',
          'termination': 'Harness timeout; Bazel logged terminate signal and interrupted build while OpenSSL foreign-cc action was running.',
          'runtime_disk_change': 'Task image expanded64→80GiB during this functional run; recorded separately, never an economic comparison.',
          'qualification': 'M3_HOLD', 'performance_claim': False,
          'next_registration': 'A changed resource/timeout configuration must use separate v2 manifests; v1 remains failed.'}
(destination / 'capture-summary.json').write_text(json.dumps(report, indent=2) + '\n')
hashes = {}
for path in sorted(destination.rglob('*')):
    if path.is_file():
        with path.open('rb') as stream:
            hashes[str(path.relative_to(destination))] = hashlib.file_digest(stream, 'sha256').hexdigest()
(destination / 'evidence-sha256.json').write_text(json.dumps(hashes, indent=2) + '\n')
print(json.dumps({'destination': str(destination), 'files': len(hashes), **report}))
