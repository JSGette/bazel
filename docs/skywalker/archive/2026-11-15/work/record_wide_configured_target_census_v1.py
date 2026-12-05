"""Replay a sealed wide configured-target scalar census; never promote provider persistence."""
import argparse
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import tempfile
import capture_wide_configured_target_census_v1 as capture
import prepare_wide_configured_target_census_v1 as prep


def build_entry(name):
    prep.require(re.fullmatch(r'[a-zA-Z0-9-]+', name) is not None, 'invalid cohort name')
    evidence = prep.WORK / 'results/skywalker-m3-wide-three' / name
    frozen, saved = evidence / 'frozen', evidence / (prep.ARM + '-capture')
    bundle_path, index_path = frozen / 'bundle-sha256.json', saved / 'capture.json'
    members = prep.read(bundle_path)['files']
    for relative, digest in members.items():
        prep.require(prep.sha(prep.child(frozen, relative)) == digest, 'frozen bytes changed')
    for helper in ('capture_wide_configured_target_census_v1.py', 'prepare_wide_configured_target_census_v1.py',
                   'parse_runfiles_admission_v1.py', 'parse_action_payload_diagnostics_v2.py',
                   'parse_configured_target_census_v1.py'):
        prep.require(prep.sha(prep.WORK / helper) == members[helper], 'replay helper differs')
    index = prep.read(index_path)
    assessment_path = saved / 'assessment.json'
    prep.require(prep.sha(assessment_path) == index['assessment_sha256'], 'assessment changed')
    for relative, pin in index['files'].items():
        path = prep.child(saved, relative)
        prep.require(prep.sha(path) == pin['sha256'] and path.stat().st_size == pin['bytes'],
                     'captured bytes changed')
    assessment = prep.read(assessment_path)
    registration = prep.read(frozen / 'registration.json')
    manifest = prep.read(frozen / (prep.ARM + '-prepared.json'))
    capture.validate_mode(registration, prep.read(frozen / 'protocol-registration.json'),
                          manifest, prep.read(frozen / 'provenance/v5-prepared.json'))
    capture.validate_provenance(frozen, registration, manifest)
    prep.require(assessment['bundle_sha256'] == prep.sha(bundle_path)
                 and assessment['qualification'] == 'M3_HOLD'
                 and assessment['performance_claim'] is False
                 and assessment['heap_qualification'] is False, 'scope changed')
    result = prep.read(saved / 'run/result.json')
    prep.require(result['argv'] == manifest['commands'][0]['argv']
                 and result['returncode'] == assessment['returncode'], 'actual command differs')
    error = None
    try:
        replay = capture.assess(frozen, saved, manifest, registration, members,
                                assessment['executables'])
    except Exception as failure:
        error = type(failure).__name__ + ': ' + str(failure)
    if error is None:
        prep.require(assessment['status'] == capture.PASS
                     and all(assessment[k] == v for k, v in replay.items()), 'passing replay differs')
    else:
        prep.require(assessment['status'] == capture.FAILED and assessment['error'] == error,
                     'failed replay differs')
    link = '../work/results/skywalker-m3-wide-three/' + name + '/'
    return {'status': assessment['status'], 'source_revision': registration['source_revision'],
            'source_snapshot': registration['source_snapshot'], 'returncode': result['returncode'],
            'bundle_sha256': prep.sha(bundle_path), 'capture': link + saved.name + '/capture.json',
            'capture_sha256': prep.sha(index_path), 'assessment': link + saved.name + '/assessment.json',
            'assessment_sha256': prep.sha(assessment_path), 'replayed_error': error,
            'exact_three_upstream_output_bytes': error is None,
            'configured_target_census': assessment.get('configured_target_census'),
            'runfiles_admission_observation': assessment.get('runfiles_admission_observation'),
            'rich_restoration_coverage_complete': assessment.get('rich_restoration_coverage_complete'),
            'serialized_provider_coverage_claim': False,
            'ordinary_pager': assessment.get('ordinary_pager'),
            'qualification': 'M3_HOLD', 'performance_claim': False, 'heap_qualification': False,
            'limits': assessment['limits'], 'recorder_sha256': prep.sha(__file__)}


def amended(status, name, entry):
    result = deepcopy(status)
    attempts = result['post_checkpoint_prototypes'].setdefault('wide_configured_target_census_attempts', {})
    prep.require(name not in attempts or attempts[name] == entry, 'existing attempt differs')
    attempts[name] = entry
    result['latest_evidence']['wide_configured_target_census'] = entry['assessment']
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('name')
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    entry = build_entry(args.name)
    status = prep.WORK.parent / 'outputs/SkyWalker-status.json'
    before = status.read_bytes()
    after = amended(json.loads(before), args.name, entry)
    if args.record:
        temporary = None
        try:
            with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n',
                    dir=status.parent, prefix='.SkyWalker-wide-paging-', suffix='.tmp', delete=False) as stream:
                temporary = Path(stream.name)
                json.dump(after, stream, indent=2)
                stream.write('\n')
            prep.require(status.read_bytes() == before, 'status changed during replay')
            os.replace(temporary, status)
        finally:
            if temporary is not None and temporary.exists():
                temporary.unlink()
    print(json.dumps({'status': entry['status'], 'recorded': args.record, 'qualification': 'M3_HOLD'}))


if __name__ == '__main__':
    main()
