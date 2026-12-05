"""Freeze selected stable edits over an already frozen build, without copying concurrent work."""
from pathlib import Path
import hashlib
import json
import shutil
import sys

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
parent, name, *paths = sys.argv[1:]
source_options = [p for p in paths if p.startswith('--source-root=')]
if len(source_options) > 1:
    raise ValueError('only one staged source root is allowed')
source_root = Path(source_options[0].split('=', 1)[1]) if source_options else work / 'skywalker'
source_root = source_root.resolve(strict=True)
if not source_root.is_relative_to(work.resolve()):
    raise ValueError('staged source root must remain inside this task work directory')
paths = [p for p in paths if not p.startswith('--source-root=')]
for label in (parent, name):
    if not label.isalnum():
        raise ValueError('invalid snapshot name')
parent_path = work / 'build-snapshots' / parent
prior = json.loads((parent_path / 'candidate-snapshot.json').read_text())
for rel, digest in prior['files'].items():
    if hashlib.sha256((mirror / rel).read_bytes()).hexdigest() != digest:
        raise RuntimeError('build mirror differs from frozen parent: ' + rel)
dest = work / 'build-snapshots' / name
dest.mkdir(exist_ok=False)
changes = {}
source_hashes = {}
for rel in paths:
    if Path(rel).is_absolute() or '..' in Path(rel).parts:
        raise ValueError('unsafe source path')
    src = source_root / rel
    frozen = dest / 'overlay' / rel
    frozen.parent.mkdir(parents=True, exist_ok=True)
    data = src.read_bytes()
    source_hashes[rel] = hashlib.sha256(data).hexdigest()
    # Keep future reviewable source blobs in the repository's normal LF form.
    # Record the original bytes as well; the mirror builds the exact frozen bytes.
    if rel.endswith('.java') or Path(rel).name == 'BUILD':
        data = data.replace(b'\r\n', b'\n')
    frozen.write_bytes(data)
    changes[rel] = hashlib.sha256(frozen.read_bytes()).hexdigest()
    (mirror / rel).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(frozen, mirror / rel)
prior['files'].update(changes)
prior['parent_snapshot'] = parent
prior['overlay_files'] = changes
prior['overlay_source_root'] = str(source_root)
prior['overlay_original_source_hashes'] = source_hashes
prior['overlay_normalization'] = 'CRLF to LF for Java and BUILD files only; original hashes retained'
prior['clean'] = False
prior['snapshot_kind'] = 'immutable parent plus selected complete source files'
(dest / 'candidate-snapshot.json').write_text(json.dumps(prior, indent=2) + '\n')
print(json.dumps({'snapshot': name, 'parent': parent, 'overlay_files': changes}))
