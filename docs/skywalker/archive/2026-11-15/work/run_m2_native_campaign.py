"""Preregister and run the fixed native request-order campaign once on a frozen snapshot."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

label, = sys.argv[1:]
assert re.fullmatch(r'paging[0-9]+', label)
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
state = '/home/jgett/skywalker-validation-20261114'
assert os.environ.get('SKYWALKER_VALIDATION_STATE') == state
manifest_path = work / 'build-snapshots' / label / 'candidate-snapshot.json'
manifest = json.loads(manifest_path.read_text())


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


assert all(sha(mirror / name) == digest for name, digest in manifest['files'].items())
source = 'src/test/java/com/google/devtools/build/skyframe/InvocationDependencyCampaignTest.java'
build = 'src/test/java/com/google/devtools/build/skyframe/BUILD'
assert source in manifest['files'] and build in manifest['files']
folder = work / 'results/skywalker-paging'
registration = folder / (label + '-m2-campaign-registration.json')
log = folder / (label + '-m2-native-campaign.log')
result_path = folder / (label + '-m2-campaign-command.json')
assert not registration.exists() and not log.exists() and not result_path.exists()
target = '//src/test/java/com/google/devtools/build/skyframe:InvocationDependencyCampaignTest'
argv = ['bash', str(work / 'run_logged.sh'), str(work / 'test_paging_ct.sh'), str(log),
        target, '--cache_test_results=no', '--runs_per_test=1', '--flaky_test_attempts=1']
record = {
    'schema': 'm2-native-orders-registration-v1', 'status': 'REGISTERED_NOT_EXECUTED',
    'snapshot': label, 'snapshot_manifest_sha256': sha(manifest_path),
    'source_sha256': {source: sha(mirror / source), build: sha(mirror / build)},
    'helpers_sha256': {name: sha(work / name) for name in
                      ('run_m2_native_campaign.py', 'run_logged.sh', 'test_paging_ct.sh')},
    'argv': argv, 'environment': {'SKYWALKER_VALIDATION_STATE': state,
                                'SKYWALKER_TEST_TIMEOUT': '900'},
    'seed_first': 0, 'seed_last': 9999, 'expected_cases': 10000,
    'expected_evaluations': 20000, 'expected_edgeless_cases': 5000,
    'expected_rewind_cases': 2500, 'expected_receipts_per_seed': 9,
    'maximum_nodes': 48, 'maximum_declared_edges': 96, 'maximum_ledger_bytes': 4096,
    'evaluator_workers': 'one or two by fixed seed bit', 'ledger_workers': 1,
    'evaluation_timeout_seconds': 5, 'cleanup_timeout_seconds': 5,
    'campaign_timeout_seconds': 840, 'junit_timeout_seconds': 850,
    'external_timeout_seconds': 900, 'attempts': 1, 'test_result_cache': False,
    'local_test_jobs': 1, 'build_jobs': 2, 'local_cpu': 2,
    'local_memory_mb': 3072, 'build_server_heap_mb': 1536,
    'resource_scope': 'Declared validation resources; not a hard whole-cohort memory limit',
    'qualification': 'M2_HOLD', 'performance_claim': False,
    'limits': ['Gated native reference readiness, not physical disk paging',
               'Finite evaluator graph/request proof, not Bazel provider closure or whole heap',
               'No retry, seed-count extension or timeout relaxation'],
    'registered_unix_ns': time.time_ns(),
}
with registration.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
environment = dict(os.environ, SKYWALKER_TEST_TIMEOUT='900')
started = time.time_ns()
result = subprocess.run(argv, env=environment)
finished = time.time_ns()
with result_path.open('x') as stream:
    json.dump({'snapshot': label, 'registration_sha256': sha(registration),
               'returncode': result.returncode, 'started_unix_ns': started,
               'finished_unix_ns': finished, 'log_sha256': sha(log)}, stream, indent=2)
    stream.write('\n')
sys.exit(result.returncode)
