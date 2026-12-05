"""Run each registered edit cell once, sealing both upstream results before candidates."""
import argparse
import datetime
import json
from pathlib import Path
import subprocess
import sys
import capture_normalizer_f862_v3 as common

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('evidence', type=Path)
parser.add_argument('--bundle-sha256', required=True)
args = parser.parse_args()
work = Path(__file__).resolve().parent
evidence = args.evidence.resolve(strict=True)
common.require(sys.platform == 'linux'
               and evidence.is_relative_to(work / 'results/skywalker-m3-normalizer-edits'),
               'Linux owned edit evidence required')
frozen = evidence / 'frozen'
common.verify_bundle(frozen, args.bundle_sha256)
registration = frozen / 'registration.json'
manifest = common.read(registration)
registration_sha = common.sha(registration)
order = ['local-upstream', 'shared-upstream', 'local-candidate',
         'shared-candidate', 'local-candidate_action_paging_zero',
         'shared-candidate_action_paging_zero']
common.require(len(manifest['cases']) == len(order) and set(manifest['cases']) == set(order),
               'Registered edit matrix differs')
oracle = evidence / 'upstream-oracle.json'
common.require(not oracle.exists(), 'Upstream seal already exists; never overwrite')
for case in order:
    common.require(not (Path(manifest['namespace']) / case).exists()
                   and not (evidence / (case + '-capture')).exists()
                   and not (evidence / (case + '-command.json')).exists(), 'Case already attempted')
helpers = {path.name: {'path': str(path), 'sha256': common.sha(path)} for path in (
    Path(__file__).resolve(), work / 'capture_normalizer_edits.py', work / 'prepare_normalizer_edits.py',
    work / 'prepare_normalizer_reuse.py', work / 'capture_normalizer_f862_v3.py')}
common.dump(evidence / 'matrix-v1.json', {
    'registered_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'order': order, 'attempts_each': 1, 'serial': True, 'stop_on_failure': True,
    'registration_sha256': registration_sha, 'bundle_sha256': args.bundle_sha256,
    'helpers': helpers, 'qualification': 'M3_HOLD', 'performance_claim': False,
    'scope': 'Both upstream mutations are sealed before any candidate; no performance claim'})
matrix_sha = common.sha(evidence / 'matrix-v1.json')
base = [sys.executable, '-B', str(frozen / 'm3_normalizer_edits.py')]
binding = ['--manifest', str(registration), '--sha256', registration_sha]
oracle_sha = None


def verify_pins():
    common.require(common.sha(evidence / 'matrix-v1.json') == matrix_sha, 'Matrix registration changed')
    common.require(common.sha(registration) == registration_sha, 'Registration changed')
    common.verify_bundle(frozen, args.bundle_sha256)
    for pin in helpers.values():
        common.require(common.sha(pin['path']) == pin['sha256'], 'Matrix helper changed')
    if oracle_sha is not None:
        common.require(common.sha(oracle) == oracle_sha, 'Upstream seal changed between candidates')


for index, case in enumerate(order):
    verify_pins()
    if index == 2:
        command = [*base, 'seal-upstream', *binding, '--output', str(oracle)]
        sealed = subprocess.run(command)
        common.dump(evidence / 'upstream-seal-command.json', {
            'argv': command, 'returncode': sealed.returncode,
            'oracle_sha256': common.sha(oracle) if oracle.exists() else None,
            'matrix_registration_sha256': matrix_sha})
        if sealed.returncode != 0:
            raise SystemExit(1)
        oracle_sha = common.sha(oracle)
        verify_pins()
    command = [*base, 'run', *binding, '--case', case]
    if index >= 2:
        common.require(common.sha(oracle) == oracle_sha, 'Upstream seal changed between candidates')
        command += ['--upstream-oracle', str(oracle), '--upstream-oracle-sha256', oracle_sha]
    print(json.dumps({'starting_case': case}), flush=True)
    started = datetime.datetime.now(datetime.timezone.utc).isoformat()
    result = subprocess.run(command)
    verify_pins()
    captured = subprocess.run([sys.executable, '-B', str(work / 'capture_normalizer_edits.py'),
        str(evidence), '--bundle-sha256', args.bundle_sha256, '--case', case])
    verify_pins()
    common.dump(evidence / (case + '-command.json'), {
        'case': case, 'argv': command, 'started_at_utc': started,
        'finished_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'runner_returncode': result.returncode, 'capture_returncode': captured.returncode,
        'matrix_registration_sha256': matrix_sha})
    if result.returncode != 0 or captured.returncode != 0:
        raise SystemExit(1)
verify_pins()
print(json.dumps({'status': 'REGISTERED_EDIT_MATRIX_PASS', 'cases': len(order),
    'qualification': 'M3_HOLD', 'performance_claim': False}), flush=True)
