"""Run a registered newcomer matrix suffix once; preserve each case and stop on failure."""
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
parser.add_argument('--start-case', required=True)
args = parser.parse_args()
work = Path(__file__).resolve().parent
evidence = args.evidence.resolve(strict=True)
common.require(sys.platform == 'linux'
               and evidence.is_relative_to(work / 'results/skywalker-m3-normalizer-newcomer'),
               'Linux owned newcomer evidence required')
frozen = evidence / 'frozen'
common.verify_bundle(frozen, args.bundle_sha256)
manifest_path = frozen / 'registration.json'
manifest = common.read(manifest_path)
registration_sha = common.sha(manifest_path)
start = manifest['cases'].index(args.start_case)
for case in manifest['cases'][:start]:
    folder = evidence / (case + '-capture')
    index = common.read(folder / 'capture.json')
    common.require(common.sha(folder / 'assessment.json') == index['assessment_sha256']
                   and common.read(folder / 'assessment.json')['status'] == 'NORMALIZER_NEWCOMER_CAPABILITY_PASS',
                   'Earlier case lacks preserved passing evidence')
    for name, pin in index['files'].items():
        common.require(common.sha(folder / name) == pin['sha256'], 'Earlier capture changed')
for case in manifest['cases'][start:]:
    common.require(not (Path(manifest['namespace']) / case).exists()
                   and not (evidence / (case + '-capture')).exists(), 'Case already used; never retry')
helpers = {path.name: {'path': str(path), 'sha256': common.sha(path)} for path in (
    Path(__file__).resolve(), work / 'capture_normalizer_newcomer.py', work / 'capture_normalizer_f862_v3.py')}
matrix = evidence / ('matrix-from-' + str(start) + '.json')
common.dump(matrix, {'registered_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'cases': manifest['cases'][start:], 'attempts_each': 1, 'serial': True, 'stop_on_failure': True,
    'registration_sha256': registration_sha, 'bundle_sha256': args.bundle_sha256,
    'helpers': helpers, 'performance_claim': False, 'qualification': 'M3_HOLD'})
for case in manifest['cases'][start:]:
    common.require(common.sha(manifest_path) == registration_sha, 'Registration changed')
    common.verify_bundle(frozen, args.bundle_sha256)
    for pin in helpers.values():
        common.require(common.sha(pin['path']) == pin['sha256'], 'Matrix helper changed')
    command = [sys.executable, '-B', str(frozen / 'm3_normalizer_newcomer.py'), str(manifest_path),
               '--sha256', registration_sha, '--case', case]
    print(json.dumps({'starting_case': case}), flush=True)
    started = datetime.datetime.now(datetime.timezone.utc).isoformat()
    result = subprocess.run(command)
    captured = subprocess.run([sys.executable, '-B', str(work / 'capture_normalizer_newcomer.py'),
        str(evidence), '--bundle-sha256', args.bundle_sha256, '--case', case])
    common.dump(evidence / (case + '-command.json'), {'case': case, 'argv': command,
        'started_at_utc': started, 'finished_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'runner_returncode': result.returncode, 'capture_returncode': captured.returncode,
        'matrix_registration_sha256': common.sha(matrix)})
    if result.returncode != 0 or captured.returncode != 0:
        raise SystemExit(1)
print(json.dumps({'status': 'REGISTERED_NEWCOMER_MATRIX_PASS', 'cases': len(manifest['cases']),
                        'qualification': 'M3_HOLD', 'performance_claim': False}), flush=True)
