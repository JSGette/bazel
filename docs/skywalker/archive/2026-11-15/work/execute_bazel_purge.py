"""Delete only reviewed, inactive Bazel storage; keep an incremental receipt on C:."""
from pathlib import Path
import datetime
import hashlib
import json
import os
import shutil
import subprocess
import sys

results = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results')
prefix = 'bazel-purge-linux-residual' if '--residual' in sys.argv else 'bazel-purge-linux'
plan = json.loads((results / (prefix + '-plan.json')).read_text())
assert json.loads((results / 'bazel-purge-jdk-preservation.json').read_text())['cache_dependency_removed']
assert subprocess.run(['/mnt/skywalker-20261113/jdk25/bin/java', '-version'], capture_output=True).returncode == 0
assert shutil.rmtree.avoids_symlink_attacks
roots = [Path(p) for p in plan['roots']]
defaults = {Path('/home/jgett/.cache/bazel'), Path('/home/jgett/.cache/bazelisk')}
paths = [Path(row['path']) for row in plan['targets']]
assert len(set(paths)) == len(paths)
for path in paths:
    assert path in defaults or any(path != root and path.is_relative_to(root) for root in roots), path
    assert not path.is_symlink() and path.resolve(strict=True) == path, path
    assert not (path / '.git').exists(), path
    assert not any(path != other and path.is_relative_to(other) for other in paths), path


def live_references():
    refs = set()
    for process in Path('/proc').iterdir():
        if not process.name.isdigit():
            continue
        try:
            args = (process / 'cmdline').read_bytes().split(b'\0')
            refs.add((process / 'exe').resolve(strict=True))
            refs.add((process / 'cwd').resolve(strict=True))
        except (OSError, RuntimeError):
            continue
        bases = []
        for arg in args:
            text = arg.decode(errors='replace')
            if text.startswith(('--output_base=', '--output_user_root=', '--repository_cache=',
                                '--repo_contents_cache=', '--disk_cache=', '--install_base=')):
                value = text.split('=', 1)[1]
                if value.startswith('/'):
                    refs.add(Path(value).resolve())
                    if text.startswith('--output_base='):
                        bases.append(Path(value))
        for base in bases:
            external = base / 'external'
            if external.is_dir():
                for entry in external.iterdir():
                    if entry.is_symlink():
                        refs.add(entry.resolve())
    return refs


receipt = {'status': 'PURGE_RUNNING', 'started_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'plan': prefix + '-plan.json', 'free_before': {str(p): shutil.disk_usage(p).free for p in (Path('/'), roots[0])},
           'removed': [], 'skipped': [], 'errors': [], 'compact_logs': []}
destination = results / (prefix + '-receipt.json')
assert not destination.exists()


def save():
    temporary = destination.with_suffix('.tmp')
    temporary.write_text(json.dumps(receipt, indent=2) + '\n')
    temporary.replace(destination)


save()
for row in plan['targets']:
    path = Path(row['path'])
    references = [str(ref) for ref in live_references() if ref == path or ref.is_relative_to(path)]
    if references:
        receipt['skipped'].append(dict(row, reason='Live process reference', references=references))
        save()
        continue
    assert path.resolve(strict=True) == path and not path.is_symlink()
    if row['kind'] == 'Bazel output base':
        for item in path.iterdir():
            if item.is_file() and not item.is_symlink() and (item.name.startswith(('java.log', 'command.log')) or item.name in {'failure_detail.rawproto', 'command.profile.gz'}):
                if item.stat().st_size > 32 * 1024 * 1024:
                    continue
                backup = results / 'bazel-purge-retained-logs' / hashlib.sha256(str(path).encode()).hexdigest()[:16] / item.name
                backup.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(item, backup)
                with item.open('rb') as stream:
                    original_hash = hashlib.file_digest(stream, 'sha256').hexdigest()
                with backup.open('rb') as stream:
                    assert hashlib.file_digest(stream, 'sha256').hexdigest() == original_hash
                receipt['compact_logs'].append({'source': str(item), 'retained': str(backup), 'sha256': original_hash})
    print(json.dumps({'deleting': str(path), 'allocated_bytes': row['allocated_bytes']}), flush=True)
    try:
        shutil.rmtree(path)
        assert not path.exists()
        receipt['removed'].append(row)
    except OSError as error:
        receipt['errors'].append(dict(row, error=str(error)))
    save()
receipt['status'] = 'PURGED' if not receipt['errors'] else 'PURGED_WITH_ERRORS'
receipt['finished_utc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
receipt['allocated_bytes_removed'] = sum(row['allocated_bytes'] for row in receipt['removed'])
receipt['free_after'] = {str(p): shutil.disk_usage(p).free for p in (Path('/'), roots[0])}
save()
print(json.dumps({k: v for k, v in receipt.items() if k not in {'removed', 'compact_logs'}}))
