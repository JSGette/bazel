"""Run the pinned four-invocation minimal cohort serially, once per case.

Importing this module does not register or run anything. Root must wait for unrelated
native/workload jobs to finish and sufficient free space before invoking main().
"""
import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import subprocess
import sys

import capture_normalizer_f862_v3 as common

WORK = Path(__file__).resolve().parent
NAME = 'aef21097-v1'
BUNDLE = '88074c121722b3e0f77621f30b35c7d127f31b941da9ad52f4467d70e4aa774b'
REGISTRATION = '8a4e85240c2f3787232c34afce834ba5253f70d7f82ae8f465b1a54210194483'
ORDER = ['local-upstream', 'shared-upstream', 'local-candidate', 'shared-candidate',
         'local-candidate_action_paging_zero', 'shared-candidate_action_paging_zero']
HELPERS = ('run_normalizer_minimal_edits_matrix.py', 'capture_normalizer_minimal_edits.py',
           'prepare_normalizer_minimal_edits.py', 'capture_normalizer_f862_v3.py')
ORACLE_TOKEN = '$SEALED_UPSTREAM_SHA256'
PASS = 'REGISTERED_MINIMAL_EDIT_MATRIX_PASS'


def now():
    return datetime.now(timezone.utc).isoformat()


def commands(evidence, python):
    frozen = evidence / 'frozen'
    base = [python, '-B', str(frozen / 'm3_normalizer_minimal_edits.py')]
    binding = ['--manifest', str(frozen / 'registration.json'), '--sha256', REGISTRATION]
    cases = {}
    for index, case in enumerate(ORDER):
        argv = [*base, 'run', *binding, '--case', case]
        if index >= 2:
            argv += ['--upstream-oracle', str(evidence / 'upstream-oracle.json'),
                     '--upstream-oracle-sha256', ORACLE_TOKEN]
        cases[case] = {'argv': argv, 'capture_argv': [python, '-B', str(WORK / 'capture_normalizer_minimal_edits.py'),
            str(evidence), '--bundle-sha256', BUNDLE, '--case', case]}
    return cases, [*base, 'seal-upstream', *binding, '--output', str(evidence / 'upstream-oracle.json')]


def plan(evidence, bundle_sha):
    common.require(__debug__ and sys.platform == 'linux', 'Ordinary Linux Python required')
    common.require(evidence.is_absolute() and evidence.resolve(strict=True) == evidence
                   and evidence == WORK / 'results/skywalker-m3-normalizer-minimal-edits' / NAME
                   and bundle_sha == BUNDLE, 'Exact prepared minimal cohort required')
    frozen = evidence / 'frozen'
    common.verify_bundle(frozen, BUNDLE)
    common.require(common.sha(frozen / 'registration.json') == REGISTRATION, 'Registration pin changed')
    manifest = common.read(frozen / 'registration.json')
    common.require(len(manifest['cases']) == 6 and set(manifest['cases']) == set(ORDER), 'Case matrix differs')
    for name in ('matrix-v1.json', 'matrix-result.json', 'upstream-oracle.json',
                 'upstream-seal-attempt.json', 'upstream-seal-command.json'):
        common.require(not (evidence / name).exists() and not (evidence / name).is_symlink(), 'Matrix already attempted')
    for case in ORDER:
        for path in (Path(manifest['namespace']) / case, evidence / (case + '-capture'),
                     evidence / (case + '-attempt.json'), evidence / (case + '-command.json')):
            common.require(not path.exists() and not path.is_symlink(), 'Case already attempted')
    case_commands, seal_command = commands(evidence, sys.executable)
    return {'registered_at_utc': now(), 'order': ORDER, 'attempts_each': 1, 'serial': True,
        'stop_on_failure': True, 'registration_sha256': REGISTRATION, 'bundle_sha256': BUNDLE,
        'helpers': {name: {'path': str(WORK / name), 'sha256': common.sha(WORK / name)} for name in HELPERS},
        'commands': case_commands, 'seal_command': seal_command,
        'qualification': 'M3_HOLD', 'performance_claim': False,
        'scope': 'New upstream local/shared observations are sealed before four candidates. Each case has '
                 'baseline minimal, charged toplevel retrieval, edited minimal and minimal no-op. '
                 'Selected executable observations only; no whole-closure or performance qualification.'}


def verify_pins(evidence, matrix, matrix_sha, oracle_sha):
    common.require(common.sha(evidence / 'matrix-v1.json') == matrix_sha, 'Matrix registration changed')
    common.require(common.sha(evidence / 'frozen/registration.json') == REGISTRATION, 'Registration changed')
    common.verify_bundle(evidence / 'frozen', BUNDLE)
    for pin in matrix['helpers'].values():
        common.require(common.sha(pin['path']) == pin['sha256'], 'Matrix helper changed')
    if oracle_sha is not None:
        common.require(common.sha(evidence / 'upstream-oracle.json') == oracle_sha, 'Upstream seal changed')


def run(evidence, bundle_sha):
    matrix = plan(evidence, bundle_sha)
    common.dump(evidence / 'matrix-v1.json', matrix)
    matrix_sha = common.sha(evidence / 'matrix-v1.json')
    oracle_sha, completed = None, []
    result = {'status': 'FAILED_OR_INCOMPLETE', 'matrix_registration_sha256': matrix_sha,
              'completed_cases': completed, 'qualification': 'M3_HOLD', 'performance_claim': False}
    try:
        for index, case in enumerate(ORDER):
            verify_pins(evidence, matrix, matrix_sha, oracle_sha)
            if index == 2:
                attempt = {'argv': matrix['seal_command'], 'started_at_utc': now(),
                           'matrix_registration_sha256': matrix_sha}
                common.dump(evidence / 'upstream-seal-attempt.json', attempt)
                sealed = subprocess.run(attempt['argv'])
                seal = {**attempt, 'finished_at_utc': now(), 'returncode': sealed.returncode,
                        'oracle_sha256': common.sha(evidence / 'upstream-oracle.json')
                        if (evidence / 'upstream-oracle.json').exists() else None}
                common.dump(evidence / 'upstream-seal-command.json', seal)
                common.require(sealed.returncode == 0 and seal['oracle_sha256'] is not None, 'Upstream seal failed')
                oracle_sha = seal['oracle_sha256']
                verify_pins(evidence, matrix, matrix_sha, oracle_sha)
            registered = matrix['commands'][case]
            command = [oracle_sha if arg == ORACLE_TOKEN else arg for arg in registered['argv']]
            common.require(all(isinstance(arg, str) for arg in command), 'Unsealed candidate command')
            attempt = {'case': case, 'argv': command, 'capture_argv': registered['capture_argv'],
                       'started_at_utc': now(), 'matrix_registration_sha256': matrix_sha}
            common.dump(evidence / (case + '-attempt.json'), attempt)
            completion = {**attempt, 'runner_returncode': None, 'capture_returncode': None}
            try:
                print(json.dumps({'starting_case': case}), flush=True)
                native = subprocess.run(command)
                completion['runner_returncode'] = native.returncode
                verify_pins(evidence, matrix, matrix_sha, oracle_sha)
                captured = subprocess.run(attempt['capture_argv'])
                completion['capture_returncode'] = captured.returncode
                verify_pins(evidence, matrix, matrix_sha, oracle_sha)
            except Exception as error:
                completion['error'] = type(error).__name__ + ': ' + str(error)
                raise
            finally:
                completion['finished_at_utc'] = now()
                common.dump(evidence / (case + '-command.json'), completion)
            common.require(completion['runner_returncode'] == completion['capture_returncode'] == 0,
                           'Runner or capture failed: ' + case)
            completed.append(case)
        verify_pins(evidence, matrix, matrix_sha, oracle_sha)
        result['status'] = PASS
    except Exception as error:
        result['error'] = type(error).__name__ + ': ' + str(error)
    finally:
        result['finished_at_utc'] = now()
        result['upstream_oracle_sha256'] = oracle_sha
        common.dump(evidence / 'matrix-result.json', result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('evidence', type=Path)
    parser.add_argument('--bundle-sha256', required=True)
    args = parser.parse_args()
    result = run(args.evidence, args.bundle_sha256)
    print(json.dumps(result), flush=True)
    return 0 if result['status'] == PASS else 1


if __name__ == '__main__':
    raise SystemExit(main())
