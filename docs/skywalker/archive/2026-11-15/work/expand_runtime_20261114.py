"""Grow only the already mounted task image from 32 to 48 GiB; never format or shrink."""
from pathlib import Path
import json
import os
import shutil
import subprocess

image = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker-runtime.ext4')
target = Path('/mnt/skywalker-20261113')
record = image.parent / 'results/skywalker-runtime-expansion.json'
assert os.geteuid() == 0 and image.resolve() == image and image.is_file()
assert image.stat().st_size == 32 * 1024**3 and not record.exists()
assert shutil.disk_usage(image.parent).free > 40 * 1024**3
mount = subprocess.check_output(['findmnt', '-n', '-o', 'SOURCE,FSTYPE,TARGET', str(target)], text=True).split()
assert mount == ['/dev/loop0', 'ext4', str(target)], mount
loops = json.loads(subprocess.check_output(['losetup', '--json', '--list', '--output', 'NAME,BACK-FILE']))['loopdevices']
assert [x for x in loops if x['name'] == mount[0]] == [{'name': mount[0], 'back-file': str(image)}]
before = subprocess.check_output(['df', '-B1', str(target)], text=True)
result = {'image': str(image), 'target': str(target), 'loop': mount[0], 'before': before,
          'old_image_bytes': image.stat().st_size, 'new_image_bytes': 48 * 1024**3,
          'format_performed': False, 'other_filesystems_modified': False}
with record.open('x') as out:
    json.dump({**result, 'status': 'STARTED'}, out, indent=2)
with image.open('r+b') as out:
    out.truncate(result['new_image_bytes'])
    out.flush()
    os.fsync(out.fileno())
subprocess.run(['losetup', '--set-capacity', mount[0]], check=True)
resize = subprocess.run(['resize2fs', mount[0]], check=True, text=True, capture_output=True)
result.update(status='COMPLETE', resize_stdout=resize.stdout, resize_stderr=resize.stderr,
              after=subprocess.check_output(['df', '-B1', str(target)], text=True))
record.write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result))
