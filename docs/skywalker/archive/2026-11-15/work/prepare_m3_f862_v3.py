"""Freeze three fresh cgo/runfiles capability arms; execute no builds."""
import copy
import json
from pathlib import Path
import shutil
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
sys.path.insert(0, str(WORK / 'skywalker/scripts/skywalker'))
import benchmark
import m3_test_capability

bundle = WORK / 'results/skywalker-m3-tests/f862b1ba-v3'
namespace = Path('/home/jgett/skywalker-m3-capability-20261114')
assert namespace.parent.resolve(strict=True) == namespace.parent
assert not namespace.exists()
assert shutil.disk_usage(namespace.parent).free >= 50 * 1024**3
base_path = WORK / 'results/skywalker-go/registrations/replay-upstream_skymeld-v2.json'
base = json.loads(base_path.read_text())
candidate_path = WORK / 'results/skywalker-paging/paging160-binary.json'
candidate = json.loads(candidate_path.read_text())
assert candidate['revision'] == 'f862b1ba782f48a734f89d849104ee4006335ae5'
assert benchmark.sha(candidate['binary']) == candidate['binary_sha256']
assert benchmark.sha(base['binary']) == base['binary_sha256']
bundle.mkdir(parents=True, exist_ok=False)
files = ['skywalker/scripts/skywalker/benchmark.py',
         'skywalker/scripts/skywalker/m3_test_capability.py',
         'skywalker/scripts/skywalker/workload_commands.py',
         'skywalker/docs/skywalker/benchmark-contract.json']
for name in files:
    destination = bundle / name
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(WORK / name, destination)
runner_path = WORK / 'run_m3_test_capability.py'
runner = runner_path.read_text()
old = "assert root.is_absolute() and root.is_relative_to('/mnt/skywalker-20261113/evidence')"
new = """namespace = Path('/home/jgett/skywalker-m3-capability-20261114')
assert root.is_absolute() and root.is_relative_to(namespace)
assert root.resolve() == root and not root.exists()
assert namespace.parent.resolve(strict=True) == namespace.parent
assert shutil.disk_usage(namespace.parent).free >= 35 * 1024**3
bundle_files = json.loads((work / 'bundle-sha256.json').read_text())
assert all(benchmark.sha(work / name) == digest for name, digest in bundle_files.items())"""
assert runner.count(old) == 1
runner = runner.replace(old, new)
(bundle / 'run_m3_test_capability.py').write_text(runner)
shutil.copyfile(__file__, bundle / 'prepare_m3_f862_v3.py')
shutil.copyfile(candidate_path, bundle / 'candidate-binary.json')
shutil.copyfile(base_path, bundle / 'base-registration.json')
order = ['candidate', 'upstream', 'candidate_action_paging_zero']
for arm in order:
    registration = copy.deepcopy(base)
    registration['arm'] = arm
    is_candidate = arm != 'upstream'
    registration['experimental_skywalker'] = is_candidate
    if is_candidate:
        registration['binary'] = candidate['binary']
        registration['binary_sha256'] = candidate['binary_sha256']
        for command in registration['commands']:
            for key in ('argv', 'shutdown_argv'):
                command[key][0] = candidate['binary']
    prepared = m3_test_capability.prepare(registration, namespace / arm)
    command = prepared['commands'][0]
    extra = ['--action_env=GOMAXPROCS=1']
    if is_candidate:
        extra += ['--experimental_skywalker', '--experimental_skywalker_target_window=1',
                  '--experimental_skywalker_trace']
    if arm == 'candidate_action_paging_zero':
        extra += ['--experimental_skywalker_page_action_values',
                  '--experimental_skywalker_action_payload_target_bytes=0']
    separator = command['argv'].index('--')
    command['argv'][separator:separator] = extra
    prepared.update(capability_configuration_version=3,
                    candidate_revision=candidate['revision'] if is_candidate else None,
                    registration_sha256=benchmark.sha(base_path),
                    additional_flags=extra,
                    cache_state='Fresh isolated output, repository, repository-content and disk caches',
                    os_cache='uncontrolled',
                    resource_scope='Bazel scheduling flags only; no dedicated cgroup ceiling',
                    differences_from_v2=['Fresh candidate revision', 'Home filesystem cache roots',
                        'Matched explicit action_env GOMAXPROCS=1',
                        'Candidate target window 1 and explicit trace', 'Explicit three-arm order'])
    benchmark.dump(bundle / (arm + '.json'), prepared)
benchmark.dump(bundle / 'protocol.json', {
    'status': 'REGISTERED_BEFORE_EXECUTION', 'run_order': order,
    'namespace': str(namespace), 'candidate': candidate,
    'base_registration_sha256': benchmark.sha(base_path),
    'runner_original_sha256': benchmark.sha(runner_path),
    'runner_adaptation': 'Owned canonical home namespace, free-space and frozen-bundle checks only',
    'timeout_seconds': 900, 'sampling_interval_seconds': 0.5,
    'performance_claim': False, 'qualification': 'M3_HOLD',
    'claim': 'Named uncached real cgo/runfiles tests and exactly one producer for each generated header',
    'pending': ['Full toolchain attestation', 'Whole semantic identity coverage',
                'Lifecycle and cost qualification', 'Remaining M3 workload and cache cohorts']})
benchmark.dump(bundle / 'bundle-sha256.json', {
    str(path.relative_to(bundle)): benchmark.sha(path)
    for path in sorted(bundle.rglob('*')) if path.is_file()})
print(json.dumps({'bundle': str(bundle), 'arms': order, 'status': 'PREPARED_NOT_EXECUTED'}))
