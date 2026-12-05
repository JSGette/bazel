"""Archive verified stopped task-owned native cohorts, then reclaim their runtime copies."""
from pathlib import Path
import hashlib
import json
import os
import shutil
import stat
import sys
import tarfile

runtime = Path('/mnt/skywalker-20261113').resolve(strict=True)
evidence = runtime / 'evidence'
destination = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/archived-runtime')
destination.mkdir(exist_ok=True)
names = ['native-paging-cd920725', 'native-paging-7b1a5d77',
         'native-paging-2ff10938', 'native-paging-68209348']
if sys.argv[1:] == ['--resume-on-d']:
    # The first archive passed full verification before its original was removed.
    # The second C-drive archive failed and is not used to authorize reclamation.
    prior = destination / 'native-paging-cd920725-reclaimed.json'
    assert json.loads(prior.read_text())['runtime_copy_removed'] is True
    destination = Path('/mnt/d/CodexTaskStorage/SkyWalker-20261113/archived-runtime')
    destination.mkdir(exist_ok=True)
    names = names[1:]
else:
    assert not sys.argv[1:]
targets = [evidence / name for name in names]
for target in targets:
    assert target.resolve(strict=True) == target and target.parent == evidence
    report = json.loads((target / 'summary.json').read_text())
    assert len(report['cohorts']) == 4
    assert all(row['status'] == 'FUNCTIONAL_PASS' for row in report['cohorts'])
    assert not (destination / (target.name + '.tar.gz')).exists()
    assert not (destination / (target.name + '-archive.json')).exists()


def check_processes():
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit():
            continue
        try:
            command = (proc / 'cmdline').read_bytes()
        except (FileNotFoundError, PermissionError, ProcessLookupError):
            continue
        assert not any(str(target).encode() in command for target in targets), proc.name


def digest_file(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def inventory(target):
    result = {}
    for directory, dirs, files in os.walk(target, followlinks=False):
        for path in [Path(directory)] + [Path(directory) / n for n in dirs + files]:
            key = path.relative_to(evidence).as_posix()
            if key in result:
                continue
            info = path.lstat()
            mode = stat.S_IMODE(info.st_mode)
            if stat.S_ISLNK(info.st_mode):
                row = {'type': 'link', 'target': os.readlink(path), 'mode': mode}
            elif stat.S_ISDIR(info.st_mode):
                row = {'type': 'directory', 'mode': mode}
            elif stat.S_ISREG(info.st_mode):
                row = {'type': 'file', 'bytes': info.st_size, 'mode': mode,
                       'sha256': digest_file(path)}
            else:
                raise ValueError('Cannot preserve special file: ' + str(path))
            result[key] = row
    return result


check_processes()
# Refuse reclamation if another task namespace has a symlink into these cohorts.
incoming = []
for directory, dirs, files in os.walk(runtime, followlinks=False):
    dirs[:] = [n for n in dirs if Path(directory) / n not in targets]
    for name in dirs + files:
        link = Path(directory) / name
        if not link.is_symlink():
            continue
        resolved = link.resolve(strict=False)
        if any(resolved == target or resolved.is_relative_to(target) for target in targets):
            incoming.append(str(link))
assert not incoming, incoming
print(json.dumps({'status': 'NO_ACTIVE_PROCESSES_OR_EXTERNAL_SYMLINKS', 'targets': names}), flush=True)
for target in targets:
    check_processes()
    before_free = shutil.disk_usage(runtime).free
    before = inventory(target)
    archive = destination / (target.name + '.tar.gz')
    with archive.open('xb') as output:
        with tarfile.open(fileobj=output, mode='w:gz', compresslevel=1, dereference=False) as tar:
            tar.add(target, arcname=target.name)
    checked = {}
    with tarfile.open(archive, 'r:gz') as tar:
        for member in tar:
            assert member.name in before and member.name not in checked, member.name
            expected = before[member.name]
            assert member.mode == expected['mode']
            if expected['type'] == 'link':
                assert member.issym() and member.linkname == expected['target']
            elif expected['type'] == 'directory':
                assert member.isdir()
            else:
                assert member.isfile() or member.islnk()
                with tar.extractfile(member) as stream:
                    assert hashlib.file_digest(stream, 'sha256').hexdigest() == expected['sha256']
            checked[member.name] = True
    assert set(checked) == set(before)
    assert inventory(target) == before
    record = {'status': 'ARCHIVE_VERIFIED_BEFORE_RECLAMATION', 'source': str(target),
              'archive': str(archive), 'archive_sha256': digest_file(archive),
              'archive_bytes': archive.stat().st_size, 'entries': before,
              'restore': 'Extract archive under /mnt/skywalker-20261113/evidence with same owner/modes before using archived runtime paths.',
              'performance_claim': False, 'incoming_symlinks': [], 'active_processes': []}
    record_path = destination / (target.name + '-archive.json')
    with record_path.open('x') as output:
        json.dump(record, output, indent=2)
        output.write('\n')
    check_processes()
    assert target.resolve(strict=True) == target and target.parent == evidence
    shutil.rmtree(target)
    reclaimed = shutil.disk_usage(runtime).free - before_free
    with (destination / (target.name + '-reclaimed.json')).open('x') as output:
        json.dump({'source': str(target), 'archive_record_sha256': digest_file(record_path),
                   'observed_free_space_change_bytes': reclaimed, 'runtime_copy_removed': not target.exists()}, output, indent=2)
        output.write('\n')
    print(json.dumps({'archived': target.name, 'entries_verified': len(before),
                      'archive_bytes': archive.stat().st_size,
                      'observed_free_space_change_bytes': reclaimed}), flush=True)
