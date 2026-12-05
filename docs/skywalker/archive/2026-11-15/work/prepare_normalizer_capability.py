"""Prepare matched normalizer capability arms and freeze the runner; executes no workloads."""
from pathlib import Path
import copy
import json
import shutil
import sys

work = Path(__file__).resolve().parent
sys.path.insert(0, str(work / 'skywalker/scripts/skywalker'))
import benchmark
import workload_commands
import m3_normalizer

base_path = work / 'results/skywalker-go/registrations/replay-upstream_skymeld-v2.json'
base = json.loads(base_path.read_text())
command = next(row for row in base['commands'] if row['name'] == 'datadog_normalizer')
contract_path = work / 'skywalker/docs/skywalker/benchmark-contract.json'
contract = json.loads(contract_path.read_text())
pin = contract['workloads']['datadog_normalizer']
assert command['source_revision'] == pin['revision'] and command['git_tree'] == pin['git_tree']
workload_commands.verify_snapshot({'snapshot': command['cwd'], 'readonly': True,
    'inventory': command['inventory'], 'inventory_sha256': command['inventory_sha256']})
output = work / 'results/skywalker-m3-normalizer'
output.mkdir(exist_ok=True)
paths = []
for arm, binary, digest, extra in (
    ('upstream', base['binary'], base['binary_sha256'], []),
    ('candidate-2ff10938', '/mnt/skywalker-20261113/binaries/skywalker-2ff10938-linux-x86_64',
     '8a6897c8c646d0d1612857d1163bda01e60ff9f0ee0eaa381836dcc17ed5f8c3', ['--experimental_skywalker'])):
    assert benchmark.sha(binary) == digest
    old_root = str(Path(command['create_new_directories'][0]).parent)
    run_root = Path('/mnt/skywalker-20261113/evidence/m3-normalizer-' + arm + '-20261114')
    assert not run_root.exists()
    def relocate(value):
        if isinstance(value, str):
            return value.replace(old_root, str(run_root))
        if isinstance(value, list):
            return [relocate(v) for v in value]
        if isinstance(value, dict):
            return {k: relocate(v) for k, v in value.items()}
        return value
    run = relocate(copy.deepcopy(command))
    run['argv'][0] = binary
    run['shutdown_argv'][0] = binary
    offset = run['argv'].index('--')
    run['argv'][offset:offset] = extra
    assert run['argv'][run['argv'].index('--') + 1:] == [m3_normalizer.LABEL]
    for flag in ('--jobs=1', '--local_resources=cpu=1', '--local_resources=memory=1024',
                 '--experimental_merged_skyframe_analysis_execution',
                 '--incompatible_autoload_externally=', '--@rules_go//go/config:pure=true'):
        assert flag in run['argv']
    manifest = {'schema_version': 1, 'status': 'PREPARED_NOT_EXECUTED', 'arm': arm,
                'binary': binary, 'binary_sha256': digest, 'source_base': base['source_base'],
                'candidate_commit': '2ff10938d46187dcf2d20748272236ad604ac81f' if extra else None,
                'commands': [run], 'source_pin': pin, 'run_root': str(run_root),
                'base_registration_sha256': benchmark.sha(base_path),
                'contract_sha256': benchmark.sha(contract_path),
                'oracle_input': m3_normalizer.INPUT.decode(), 'oracle_fields': m3_normalizer.EXPECTED,
                'differences_from_upstream_control': extra,
                'required': ['complete successful reachable target BEP',
                             'one uncached successful target-owned GoLink producer and GoCompilePkg evidence',
                             'normalizer --json --outdir owned-directory switch.yaml',
                             'exactly switch.json with registered fields and unchanged executable/input',
                             'source and Bazel binary pre/post stability and owned-daemon shutdown'],
                'qualification': 'M3_HOLD', 'performance_claim': False,
                'not_proven': ['native graph eviction', '100% supported semantic identity coverage',
                               'native toolchain/sysroot hermetic admission', 'general Datadog compatibility',
                               'M1/M2/M3 economics or completion']}
    path = output / (arm + '-normalizer-prepared.json')
    benchmark.dump(path, manifest)
    paths.append(path)
frozen = output / 'frozen-harness-2ff10938'
frozen.mkdir(exist_ok=False)
files = ['skywalker/scripts/skywalker/benchmark.py',
         'skywalker/scripts/skywalker/workload_commands.py',
         'skywalker/scripts/skywalker/workload_smoke.py',
         'skywalker/scripts/skywalker/m3_normalizer.py',
         'skywalker/docs/skywalker/benchmark-contract.json']
hashes = {}
for name in files:
    destination = frozen / name
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / name, destination)
    hashes[name] = benchmark.sha(destination)
for path in paths:
    shutil.copyfile(path, frozen / path.name)
    hashes[path.name] = benchmark.sha(path)
benchmark.dump(frozen / 'bundle-sha256.json', {
    'files': hashes, 'qualification': 'M3_HOLD', 'performance_claim': False,
    'scope': 'Prepared registrations and frozen runnable harness; no workload executed',
    'command': 'python3 skywalker/scripts/skywalker/workload_smoke.py <manifest> datadog_normalizer'})
print(json.dumps({'prepared': [str(p) for p in paths], 'frozen': str(frozen)}))
