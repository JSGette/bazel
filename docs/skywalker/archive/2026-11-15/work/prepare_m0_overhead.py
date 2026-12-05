"""Freeze the reviewed instrumentation runner and prepare a small isolated download seed."""
from pathlib import Path
import hashlib
import json
import subprocess

source = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker/scripts/skywalker')
tools = Path('/home/jgett/skywalker-m0-tools-v1')
prep = Path('/home/jgett/skywalker-m0-seedprep-v1')
seed = Path('/home/jgett/skywalker-m0-repo-seed-v1')
for path in (tools, prep, seed):
    assert not path.exists() and path.parent.resolve(strict=True) == path.parent
    path.mkdir(mode=0o700)
names = ('run_instrumentation.py', 'qualify_instrumentation.py', 'benchmark.py',
         'cgroup_accounting.py', 'qualify_bazel_cgroups.py', 'test_qualify_instrumentation.py',
         'test_run_instrumentation.py', 'm0-instrumentation-preregistration-template.json')
hashes = {}
for name in names:
    data = (source / name).read_bytes()
    (tools / name).write_bytes(data)
    hashes[name] = hashlib.sha256(data).hexdigest()
(tools / 'frozen-source.json').write_text(json.dumps(hashes, indent=2) + '\n')
workspace = prep / 'workspace'
workspace.mkdir()
(workspace / 'MODULE.bazel').write_text('module(name = "skywalker_cgroup_fixture")\n')
(workspace / 'BUILD.bazel').write_text('genrule(name="seed", outs=["seed.txt"], cmd="echo seed > $@")\n')
binary = Path('/mnt/skywalker-20261113/binaries/skywalker-a6fbcd6e-linux-x86_64')
startup = [str(binary), '--ignore_all_rc_files', '--output_user_root=' + str(prep / 'user'),
           '--output_base=' + str(prep / 'base'), '--host_jvm_args=-Xmx512m',
           '--host_jvm_args=-XX:ActiveProcessorCount=2']
command = startup + ['build', '--nobuild', '--jobs=2', '--local_resources=cpu=2',
    '--incompatible_autoload_externally=', '--lockfile_mode=off', '--noenforce_project_configs',
    '--repository_cache=' + str(seed), '--repo_contents_cache=' + str(prep / 'contents'),
    '--disk_cache=', '--remote_cache=', '--remote_executor=', '--bes_backend=', '//:seed']
(prep / 'command.json').write_text(json.dumps(command, indent=2) + '\n')
try:
    with (prep / 'seed-build.log').open('wb') as log:
        result = subprocess.run(command, cwd=workspace, stdout=log, stderr=subprocess.STDOUT, timeout=180)
    result.check_returncode()
finally:
    with (prep / 'shutdown.log').open('wb') as log:
        subprocess.run(startup + ['shutdown'], cwd=workspace, stdout=log, stderr=subprocess.STDOUT,
                       timeout=30, check=True)
size = sum(p.stat().st_size for p in seed.rglob('*') if p.is_file())
assert 0 < size <= 100 * 1024**2, size
print(json.dumps({'frozen_tools': str(tools), 'source_sha256': hashes,
                  'repository_seed': str(seed), 'bytes': size, 'build_exit': result.returncode,
                  'scope': 'dependency-seed preparation, not a measured invocation'}))
