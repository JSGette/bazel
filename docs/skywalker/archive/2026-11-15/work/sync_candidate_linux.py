"""Apply the recorded isolated-source delta to its disposable Linux build mirror."""
from pathlib import Path
import json
import hashlib
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
src = work / 'skywalker'
dst = Path('/mnt/skywalker-20261113/candidate-source')
manifest = json.loads((work / 'candidate-snapshot.json').read_text())
for name in set(manifest['tracked_changes'] + manifest['new_files']):
    source = src / name
    target = dst / name
    if not target.resolve().is_relative_to(dst.resolve()):
        raise RuntimeError(f'Build mirror path escape: {name}')
    if source.is_file():
        expected = manifest['files'][name]
        data = source.read_bytes()
        if hashlib.sha256(data).hexdigest() != expected:
            raise RuntimeError(f'Source changed after snapshot: {name}')
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        if hashlib.sha256(target.read_bytes()).hexdigest() != expected:
            raise RuntimeError(f'Build mirror write differs from snapshot: {name}')
    elif not source.exists() and target.is_file():
        target.unlink()
print('Build mirror synchronized')
