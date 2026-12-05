from pathlib import Path
import hashlib
import json
import shutil

outputs = Path(__file__).resolve().parent.parent / 'outputs'
path = outputs / 'SkyWalker-SHA256.json'
history = outputs / 'skywalker-history/SkyWalker-SHA256-16bbe8e.json'
if not history.exists():
    shutil.copyfile(path, history)
records = json.loads(path.read_text())
for name in records:
    target = outputs / name
    with target.open('rb') as data:
        records[name] = {'sha256': hashlib.file_digest(data, 'sha256').hexdigest(),
                         'bytes': target.stat().st_size}
path.write_text(json.dumps(records, indent=2) + '\n')
print('Updated output checksums; per-artifact source provenance is unchanged')
