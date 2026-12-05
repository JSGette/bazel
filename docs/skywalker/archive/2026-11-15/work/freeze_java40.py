"""Capture the coordinated stable Java slices, excluding in-progress Python workload changes."""
from pathlib import Path
import subprocess

work = Path(__file__).resolve().parent
repo = work / 'skywalker'
paths = set()
for args in (['diff', '--name-only'], ['ls-files', '--others', '--exclude-standard']):
    paths.update(subprocess.check_output(['git', '-C', str(repo), *args], text=True).splitlines())
paths = sorted(p for p in paths if p.startswith('src/') and (p.endswith('.java') or p.endswith('/BUILD')))
assert paths and all('..' not in Path(p).parts for p in paths)
subprocess.run(['wsl', '-d', 'Ubuntu', '-u', 'jgett', '--', 'python3',
    '/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/snapshot_overlay_linux.py',
    'paging39', 'paging40', *paths], check=True)
