"""Prepare two exact candidate capability variants and freeze their Python harness."""
from pathlib import Path
import copy
import hashlib
import json
import shutil
import sys

work = Path(__file__).resolve().parent
sys.path.insert(0, str(work / 'skywalker/scripts/skywalker'))
import benchmark
import m3_test_capability

root = work / 'results/skywalker-m3-tests'
base_path = work / 'results/skywalker-go/registrations/replay-upstream_skymeld-v2.json'
base = json.loads(base_path.read_text())
binary = '/mnt/skywalker-20261113/binaries/skywalker-2ff10938-linux-x86_64'
expected = '8a6897c8c646d0d1612857d1163bda01e60ff9f0ee0eaa381836dcc17ed5f8c3'
assert benchmark.sha(binary) == expected
manifest_paths = []
for variant, extra in (
    ('ordinary', ['--experimental_skywalker']),
    ('action-paging-zero', ['--experimental_skywalker',
                            '--experimental_skywalker_page_action_values',
                            '--experimental_skywalker_action_payload_target_bytes=0'])):
    registration = copy.deepcopy(base)
    registration.update(arm='candidate_2ff10938_' + variant.replace('-', '_'),
                        binary=binary, binary_sha256=expected, experimental_skywalker=True)
    for command in registration['commands']:
        command['argv'][0] = binary
        command['shutdown_argv'][0] = binary
        separator = command['argv'].index('--')
        command['argv'][separator:separator] = extra
    run_root = Path('/mnt/skywalker-20261113/evidence/m3-test-capability-candidate-2ff10938-'
                    + variant + '-v2-20261114')
    manifest = m3_test_capability.prepare(registration, run_root)
    manifest.update(candidate_commit='2ff10938d46187dcf2d20748272236ad604ac81f',
                    variant=variant, base_registration=str(base_path),
                    base_registration_sha256=benchmark.sha(base_path),
                    differences_from_upstream_control=extra,
                    preparation_script_sha256=benchmark.sha(__file__),
                    run_order='ordinary first; paging-zero is a separately preregistered experiment')
    if variant == 'action-paging-zero':
        manifest['paging_observation_scope'] = {
            'required': ['cumulative async action-payload snapshot',
                         'unsupported registration attempt reasons if any',
                         'eviction/hydration/failure and pending publication counts'],
            'limits': ['snapshot may precede asynchronous publication completion',
                       'unsupported counts are registration attempts, not unique semantic nodes',
                       'action payload support is not configured-target/package/whole-graph coverage',
                       'zero is a soft encoded-resident target, not a total native heap bound'],
            'no_fallback': 'preserve any failed run; never disable paging inside this variant'}
    path = root / ('candidate-2ff10938-' + variant + '-v2-prepared.json')
    benchmark.dump(path, manifest)
    manifest_paths.append(path)

frozen = root / 'frozen-harness-2ff10938-v2'
frozen.mkdir(exist_ok=False)
files = ['run_m3_test_capability.py',
         'skywalker/scripts/skywalker/benchmark.py',
         'skywalker/scripts/skywalker/m3_test_capability.py',
         'skywalker/scripts/skywalker/workload_commands.py',
         'skywalker/docs/skywalker/benchmark-contract.json']
hashes = {}
for name in files:
    destination = frozen / name
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / name, destination)
    hashes[name] = benchmark.sha(destination)
for path in manifest_paths:
    shutil.copyfile(path, frozen / path.name)
    hashes[path.name] = benchmark.sha(path)
benchmark.dump(frozen / 'bundle-sha256.json', {
    'files': hashes, 'qualification': 'M3_HOLD', 'performance_claim': False,
    'scope': 'Frozen runnable harness and prepared registrations; no workload executed',
    'command': 'python3 run_m3_test_capability.py <prepared manifest path>'})
print(json.dumps({'prepared': [str(p) for p in manifest_paths], 'frozen': str(frozen)}))
