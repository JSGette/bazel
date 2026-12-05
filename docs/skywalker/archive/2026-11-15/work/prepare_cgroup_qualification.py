import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import time

source = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker/scripts/skywalker')
disk = Path('/mnt/skywalker-20261113')
destination = disk / 'tools/cgroup-qualification-20261114-v1'
results = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-cgroup')
if not os.path.ismount(disk) or destination.resolve() != destination or destination.exists():
    raise RuntimeError('owned mounted disk/new destination invariant failed')
destination.parent.mkdir(exist_ok=True)
if destination.parent.stat().st_dev != disk.stat().st_dev:
    raise RuntimeError('runtime tools parent is outside mounted task disk')
destination.mkdir(mode=0o700)
(destination / 'orchestrator-home').mkdir(mode=0o700)
sources = {}
for name in ('qualify_bazel_cgroups.py', 'test_qualify_bazel_cgroups.py',
             'cgroup_accounting.py', 'test_cgroup_accounting.py', 'cgroup_launch.c'):
    data = (source / name).read_bytes()
    (destination / name).write_bytes(data)
    sources[name] = hashlib.sha256(data).hexdigest()
compiler = Path('/usr/bin/cc').resolve(strict=True)
launcher = destination / 'cgroup_launch'
command = [str(compiler), '-O2', '-Wall', '-Wextra', '-Werror',
           str(destination / 'cgroup_launch.c'), '-o', str(launcher)]
compiled = subprocess.run(command, check=False, capture_output=True, text=True)
(destination / 'compiler.stdout').write_text(compiled.stdout)
(destination / 'compiler.stderr').write_text(compiled.stderr)
compiled.check_returncode()
compiler_version = subprocess.run([str(compiler), '--version'], check=True,
                                  capture_output=True, text=True).stdout
python = Path('/usr/bin/python3').resolve(strict=True)
metadata = {
    'status': 'FROZEN_TOOLCHAIN_ONLY_NO_CGROUP_OR_BAZEL_RUN',
    'created_unix_ns': time.time_ns(), 'uid': os.getuid(), 'gid': os.getgid(),
    'kernel': platform.release(), 'frozen_directory': str(destination),
    'source_sha256': sources, 'compiler': str(compiler), 'compiler_version': compiler_version,
    'compiler_sha256': hashlib.sha256(compiler.read_bytes()).hexdigest(),
    'compiler_argv': command, 'compiler_returncode': compiled.returncode,
    'launcher': str(launcher), 'launcher_sha256': hashlib.sha256(launcher.read_bytes()).hexdigest(),
    'python': str(python), 'python_sha256': hashlib.sha256(python.read_bytes()).hexdigest(),
    'performance_claim': False,
}
for path in (destination / 'toolchain.json', results / 'bazel-qualification-v1-toolchain.json'):
    with path.open('x') as stream:
        json.dump(metadata, stream, indent=2, sort_keys=True)
        stream.write('\n')
runroot = disk / 'evidence/cgroup-qualification-paging10-v1'
argv = ['wsl.exe', '-d', 'Ubuntu', '-u', 'root', '--', '/usr/bin/env', '-i',
        'PATH=/usr/bin:/bin', 'LANG=C.UTF-8', 'HOME=' + str(destination / 'orchestrator-home'),
        str(python), '-B', str(destination / 'qualify_bazel_cgroups.py'),
        '--binary', '<BINARY_FROM_CORRECTED_MANIFEST>', '--binary-sha256', '<SHA256_FROM_MANIFEST>',
        '--launcher', str(launcher), '--launcher-sha256', metadata['launcher_sha256'],
        '--delegated-parent', '/sys/fs/cgroup/skywalker-20261114',
        '--disk-root', str(disk), '--runroot', str(runroot), '--python', str(python),
        '--actions', '4', '--jobs', '2', '--heap-mb', '512', '--local-memory-mb', '1024',
        '--action-memory-mb', '256', '--timeout-seconds', '120', '--skywalker']
plan = {'status': 'WAIT_FOR_CORRECTED_BINARY_AND_ROOT_RESOURCE_WINDOW',
        'argv_template': argv, 'runroot_must_not_exist': str(runroot),
        'resources': {'actions': 4, 'jobs': 2, 'heap_mib': 512, 'local_memory_mib': 1024,
                      'action_memory_mib': 256, 'build_timeout_seconds': 120,
                      'shutdown_timeout_seconds': 30, 'outer_deadline_seconds': 160},
        'claimed_scope': 'generated native genrule local linux-sandbox functional accounting only',
        'performance_claim': False,
        'qualification_only_scaffold': ['trusted per-action observer gate',
                                       'empty keeper preserves action-parent final counters'],
        'required_oracles': ['all 4 execution-log records successful uncached linux-sandbox',
                             'each action and 3 short-lived helpers report validated action scope',
                             'owned server PID/start-time/output-base/control membership',
                             'exact owned sibling inode and positive action memory limit',
                             'build and shutdown complete inside control before final quiescence',
                             'aggregate/control/action CPU and memory/stat/peak/PSI retained',
                             'no unknown cgroup child or material CPU residual',
                             'no OOM and no source/binary mutation'],
        'holds': ['not yet executed', 'all general worker/remote/fallback executor paths unqualified',
                  'observer cost, scaffold cost, instrumentation overhead and economics unqualified']}
with (results / 'bazel-qualification-v1-registration-template.json').open('x') as stream:
    json.dump(plan, stream, indent=2)
    stream.write('\n')
print(json.dumps({'frozen_directory': str(destination), 'launcher_sha256': metadata['launcher_sha256'],
                  'compiler_returncode': compiled.returncode, 'workload_executed': False}))
