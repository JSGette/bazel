"""Extract and verify compact evidence before discarding old output-base archives."""
from pathlib import Path, PurePosixPath
import hashlib
import json
import tarfile

project = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
archives = [(project / 'work/archived-runtime', 'cd920725')]
archives += [(Path('/mnt/d/CodexTaskStorage/SkyWalker-20261113/archived-runtime'), rev) for rev in ('7b1a5d77', '2ff10938', '68209348')]
excluded = {'base', 'user', 'repo-cache', 'repo-contents', 'disk-cache'}
records = []
for directory, revision in archives:
    manifest = json.loads((directory / f'native-paging-{revision}-archive.json').read_text())
    archive = directory / f'native-paging-{revision}.tar.gz'
    expected = {name: item for name, item in manifest['entries'].items()
                if item['type'] == 'file' and not excluded.intersection(PurePosixPath(name).parts)}
    destination = project / 'work/results/bazel-purge-archived-evidence'
    found = set()
    with tarfile.open(archive, 'r|gz') as stream:
        for member in stream:
            if member.name not in expected:
                continue
            relative = PurePosixPath(member.name)
            assert member.isfile() and not relative.is_absolute() and '..' not in relative.parts
            target = destination / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            content = stream.extractfile(member).read()
            assert len(content) == expected[member.name]['bytes']
            assert hashlib.sha256(content).hexdigest() == expected[member.name]['sha256']
            with target.open('xb') as output:
                output.write(content)
            assert hashlib.sha256(target.read_bytes()).hexdigest() == expected[member.name]['sha256']
            found.add(member.name)
    assert found == expected.keys()
    records.append({'archive': str(archive), 'archive_bytes': archive.stat().st_size,
                    'retained_files': len(found), 'retained_bytes': sum(x['bytes'] for x in expected.values())})
    print(json.dumps(records[-1]), flush=True)
with (project / 'work/results/bazel-purge-archive-preservation.json').open('x') as output:
    json.dump({'status': 'COMPACT_EVIDENCE_VERIFIED', 'archives': records}, output, indent=2)
    output.write('\n')
