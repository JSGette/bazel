"""Inventory inactive generated Bazel storage without descending into source checkouts."""
from pathlib import Path
import json
import os
import shutil
import subprocess
import sys

residual = '--residual' in sys.argv

roots = [Path(p) for p in ('/mnt/skywalker-20261113',
    '/home/jgett/bazel-multiworktree-20261031', '/home/jgett/skycache-20261029',
    '/home/jgett/skyframe-upstream-20261028')]
runtime = roots[0]
preserved = {runtime / n for n in ('candidate-source', 'baseline-source', 'fixtures', 'workloads',
    'reference-tests', 'binaries', 'tools', 'jdk25', 'logs', 'lost+found')}
cache_names = {'repository-cache', 'repository_cache', 'repo-cache', 'repo_cache',
    'repository-contents', 'repo-contents', 'repository-contents-cache', 'repo-contents-cache',
    'repo_contents_cache', 'disk-cache', 'disk_cache', 'action-cache', 'action_cache'}
storage = []
skipped = []


def live_references():
    refs = set()
    for process in Path('/proc').iterdir():
        if not process.name.isdigit():
            continue
        try:
            args = (process / 'cmdline').read_bytes().split(b'\0')
        except (FileNotFoundError, PermissionError, ProcessLookupError):
            continue
        bases = []
        for arg in args:
            text = arg.decode(errors='replace')
            if text.startswith(('--output_base=', '--output_user_root=', '--repository_cache=',
                                '--repo_contents_cache=', '--disk_cache=')):
                value = text.split('=', 1)[1]
                if value.startswith('/'):
                    refs.add(Path(value).resolve())
                    if text.startswith('--output_base='):
                        bases.append(Path(value))
        if bases:
            if args[0].startswith(b'/'):
                refs.add(Path(args[0].decode()).resolve())
            for base in bases:
                external = base / 'external'
                if external.is_dir():
                    for entry in external.iterdir():
                        if entry.is_symlink():
                            refs.add(entry.resolve())
    return refs


live = live_references()


def add(path, kind):
    assert path.resolve(strict=True) == path and not path.is_symlink(), path
    references = [str(ref) for ref in live if ref == path or ref.is_relative_to(path)]
    if references:
        skipped.append({'path': str(path), 'reason': 'Live Bazel reference', 'references': references})
        return
    allocated = int(subprocess.check_output(['du', '-sx', '-B1', str(path)], text=True).split()[0])
    storage.append({'path': str(path), 'kind': kind, 'allocated_bytes': allocated})
    print(json.dumps({'candidate': str(path), 'kind': kind, 'allocated_bytes': allocated}), flush=True)


def walk(path, depth=0):
    if path in preserved or path.is_symlink() or not path.is_dir():
        return
    entries = {entry.name: entry for entry in path.iterdir()}
    if '.git' in entries:
        return
    names = set(entries)
    if ('DO_NOT_BUILD_HERE' in names
            or ('execroot' in names and ('server' in names or 'action_cache' in names))):
        add(path, 'Bazel output base')
        return
    if path.name in cache_names and not names.intersection({'MODULE.bazel', 'WORKSPACE', 'WORKSPACE.bazel'}):
        add(path, 'Bazel cache')
        return
    if path.name in {'user', 'user-root', 'output-user-root', 'bazel-user-root'} and 'install' in names:
        add(path, 'Bazel install/user cache')
        return
    if residual and path.name == 'cache' and 'repos' in names:
        add(path, 'Bazel repository cache')
        return
    if residual and path.name == 'install' and any((entry / 'A-server.jar').is_file() for entry in entries.values() if entry.is_dir() and not entry.is_symlink()):
        add(path, 'Bazel install cache')
        return
    if depth >= (16 if residual else 8):
        return
    for entry in entries.values():
        if entry.is_dir() and not entry.is_symlink():
            walk(entry, depth + 1)


for cache in ('/home/jgett/.cache/bazel', '/home/jgett/.cache/bazelisk'):
    path = Path(cache)
    if path.exists():
        add(path, 'Default Bazel cache')
for root in roots:
    walk(root)
plan = {'status': 'INVENTORIED_NOT_DELETED', 'targets': storage, 'skipped': skipped,
        'allocated_bytes': sum(row['allocated_bytes'] for row in storage),
        'active_bazel_reference_count': len(live),
        'preserve': 'Source checkouts, compact evidence outside outputs, packaged binaries, standalone tools, active Bazel references',
        'roots': list(map(str, roots)),
        'free_before': {str(root): shutil.disk_usage(root).free for root in (Path('/'), runtime)}}
destination = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results') / ('bazel-purge-linux-residual-plan.json' if residual else 'bazel-purge-linux-plan.json')
with destination.open('x') as stream:
    json.dump(plan, stream, indent=2)
    stream.write('\n')
print(json.dumps({'plan': str(destination), 'targets': len(storage),
                  'allocated_bytes': plan['allocated_bytes'], 'skipped': len(skipped)}))
