"""Grow only the existing task runtime image from64 to80GiB; never format or shrink."""
from pathlib import Path
import json
import os
import shutil
import subprocess

image = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker-runtime.ext4')
target = Path('/mnt/skywalker-20261113')
record = image.parent / 'results/skywalker-runtime-expansion80.json'
assert os.geteuid() == 0 and image.resolve() == image and image.is_file()
assert image.stat().st_size == 64 * 1024**3 and not record.exists()
assert shutil.disk_usage(image.parent).free > 32 * 1024**3
mount = subprocess.check_output(['findmnt', '-n', '-o', 'SOURCE,FSTYPE,TARGET', str(target)], text=True).split()
assert mount == ['/dev/loop0', 'ext4', str(target)], mount
loops = json.loads(subprocess.check_output(['losetup', '--json', '--list', '--output', 'NAME,BACK-FILE']))['loopdevices']
assert [row for row in loops if row['name'] == mount[0]] == [{'name': mount[0], 'back-file': str(image)}]
result = {'image': str(image), 'target': str(target), 'loop': mount[0],
    'before': subprocess.check_output(['df', '-B1', str(target)], text=True),
    'host_free_before': shutil.disk_usage(image.parent).free,
    'old_image_bytes': image.stat().st_size, 'new_image_bytes': 80 * 1024**3,
    'format_performed': False, 'other_filesystems_modified': False}
with record.open('x') as output:
    json.dump({**result, 'status': 'STARTED'}, output, indent=2)
with image.open('r+b') as output:
    output.truncate(result['new_image_bytes'])
    output.flush()
    os.fsync(output.fileno())
subprocess.run(['losetup', '--set-capacity', mount[0]], check=True)
resized = subprocess.run(['resize2fs', mount[0]], check=True, text=True, capture_output=True)
result.update(status='COMPLETE', resize_stdout=resized.stdout, resize_stderr=resized.stderr,
    after=subprocess.check_output(['df', '-B1', str(target)], text=True),
    host_free_after=shutil.disk_usage(image.parent).free)
record.write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result))
