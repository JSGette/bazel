"""Run one pinned real-test capability registration; never promote incomplete M3 gates."""
from pathlib import Path
import argparse
import json
import os
import shutil
import subprocess
import sys

work = Path(__file__).resolve().parent
sys.path.insert(0, str(work / 'skywalker/scripts/skywalker'))
import benchmark
import m3_test_capability
import workload_commands

parser = argparse.ArgumentParser()
parser.add_argument('manifest', type=Path)
args = parser.parse_args()
manifest = json.loads(args.manifest.read_text())
assert manifest['status'] == 'PREPARED_NOT_EXECUTED'
assert len(manifest['commands']) == 1
command = manifest['commands'][0]
assert command['name'] == 'rules_go_cgo_runfiles_test'
assert benchmark.sha(manifest['binary']) == manifest['binary_sha256']
assert benchmark.sha(command['inventory']) == command['inventory_sha256']
for key in ('argv', 'shutdown_argv'):
    assert Path(command[key][0]).resolve() == Path(manifest['binary']).resolve()
workload_commands.verify_snapshot({'snapshot': command['cwd'], 'readonly': True,
    'inventory': command['inventory'], 'inventory_sha256': command['inventory_sha256']})
root = Path(command['create_new_directories'][0]).parent
assert root.is_absolute() and root.is_relative_to('/mnt/skywalker-20261113/evidence')
root.mkdir(parents=True, exist_ok=False)
for directory in command['create_new_directories']:
    path = Path(directory)
    assert path.is_relative_to(root)
    path.mkdir()
before = benchmark.snapshot(command['cwd'])
env = {key: os.environ[key] for key in benchmark.SAFE_ENV if key in os.environ}
env.update(command['environment'])
tools = []
for name in ('gcc', 'g++', 'ld', 'ar'):
    located = shutil.which(name, path=env.get('PATH'))
    if located is None:
        tools.append({'name': name, 'available': False})
        continue
    path = Path(located).resolve()
    version = subprocess.run([str(path), '--version'], capture_output=True, text=True, timeout=10, env=env)
    tools.append({'name': name, 'path': str(path), 'sha256': benchmark.sha(path),
                  'version': version.stdout, 'version_exit': version.returncode})
benchmark.dump(root / 'host-toolchain-candidates.json', {
    'tools': tools, 'scope': 'Host PATH candidates, not complete resolved action-toolchain attestation',
    'pending': ['actual action toolchain coverage', 'sysroot and builtin headers/runtime libraries',
                'resolved Go archive/checksum and effective exec/target platforms']})
benchmark.dump(root / 'manifest.json', {'prepared': manifest, 'command': command,
    'registration_sha256': benchmark.sha(args.manifest), 'environment': env,
    'runner_sha256': benchmark.sha(__file__), 'oracle_sha256': benchmark.sha(m3_test_capability.__file__),
    'benchmark_sha256': benchmark.sha(benchmark.__file__), 'performance_claim': False,
    'qualification': 'M3_HOLD'})
benchmark.dump(root / 'sources-before.json', before)
result = {'status': 'CAPABILITY_PROBE_FAILED_OR_INCOMPLETE', 'performance_claim': False,
          'qualification': 'M3_HOLD', 'returncode': None}
try:
    result.update(benchmark.execute(command['argv'], command['cwd'], env, root, 900,
                                    str(root / 'base'), 0.5))
    result['test_oracle'] = m3_test_capability.inspect(root, result['returncode'])
except Exception as error:
    result['runner_error'] = type(error).__name__ + ': ' + str(error)
finally:
    shutdown = root / 'shutdown'
    shutdown.mkdir()
    stopped = benchmark.execute(command['shutdown_argv'], command['cwd'], env, shutdown, 60,
                                str(root / 'base'), 0.5)
    benchmark.dump(shutdown / 'result.json', stopped)
    after = benchmark.snapshot(command['cwd'])
    benchmark.dump(root / 'sources-after.json', after)
    result.update(inputs_unchanged=before == after,
                  binary_unchanged=benchmark.sha(manifest['binary']) == manifest['binary_sha256'],
                  shutdown_returncode=stopped['returncode'])
    if (result.get('test_oracle', {}).get('status') == 'CAPABILITY_EVIDENCE_PASS'
            and result['inputs_unchanged'] and result['binary_unchanged']
            and result['shutdown_returncode'] == 0):
        result['status'] = 'CAPABILITY_EVIDENCE_PASS'
    benchmark.dump(root / 'result.json', result)
    print(json.dumps({'status': result['status'], 'returncode': result['returncode'],
                      'evidence': str(root), 'qualification': 'M3_HOLD'}), flush=True)
raise SystemExit(0 if result['status'] == 'CAPABILITY_EVIDENCE_PASS' else 1)
