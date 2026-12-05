import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

git = ['/mnt/c/Program Files/Git/cmd/git.exe', '-C',
       r'C:\Users\jgett\Documents\Codex\2026-11-13\rea\work\skywalker']
mirror = Path('/mnt/skywalker-20261113/candidate-source')
bad, count, total, line_endings = [], 0, 0, []
for entry in subprocess.check_output(git + ['ls-tree', '-r', '-z', 'HEAD']).split(b'\0'):
    if not entry:
        continue
    meta, name = entry.split(b'\t', 1)
    mode, kind, want = meta.split()
    path = mirror / name.decode()
    count += 1
    if kind != b'blob':
        bad.append([name.decode(), 'nonblob'])
        continue
    data = os.readlink(path).encode() if mode == b'120000' else path.read_bytes()
    actual = hashlib.sha1(b'blob ' + str(len(data)).encode() + b'\0' + data).hexdigest()
    total += len(data)
    if actual != want.decode():
        bad.append([name.decode(), want.decode(), actual])
        normalized = data.replace(b'\r\n', b'\n')
        normalized_id = hashlib.sha1(b'blob ' + str(len(normalized)).encode() + b'\0' + normalized).hexdigest()
        if normalized_id == want.decode():
            line_endings.append(name.decode())
result = {'tracked_entries': count, 'total_bytes': total, 'git_blob_mismatches': bad,
          'line_ending_only_differences': line_endings,
          'substantive_source_mismatches': [x for x in bad if x[0] not in line_endings]}
output = (Path(sys.argv[1]) if len(sys.argv) > 1 else Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-delivery/build/mirror-git-blob-verification.json'))
if output.exists():
    raise FileExistsError(output)
result['revision'] = subprocess.check_output(git + ['rev-parse', 'HEAD']).decode().strip()
output.write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result))
