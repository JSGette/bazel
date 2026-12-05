"""Verify the full recorded overlay used by the immutable Linux build mirror."""
from pathlib import Path
import hashlib
import json
import sys

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
label = sys.argv[1]
if not label.replace('-', '').isalnum():
    raise ValueError('invalid snapshot label')
manifest_path = work / 'build-snapshots' / label / 'candidate-snapshot.json'
manifest = json.loads(manifest_path.read_text())
mirror = Path('/mnt/skywalker-20261113/candidate-source')
failures = []
for name, expected in manifest['files'].items():
    actual = hashlib.sha256((mirror / name).read_bytes()).hexdigest()
    if actual != expected:
        failures.append({'path': name, 'expected': expected, 'actual': actual})
report = {'snapshot': label, 'files': len(manifest['files']), 'failures': failures,
          'manifest_sha256': hashlib.sha256(manifest_path.read_bytes()).hexdigest()}
with (work / 'results/skywalker-paging' / (label + '-overlay-verification.json')).open('x') as out:
    json.dump(report, out, indent=2)
    out.write('\n')
print(json.dumps(report))
raise SystemExit(bool(failures))
