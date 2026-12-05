"""Record sealed late-consumer evidence without changing original results or milestone status."""
import argparse
from copy import deepcopy
import json
from pathlib import Path
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
sys.path.insert(0, str(WORK))
import record_runfiles_profile_checkpoint as status_io
from capture_wide_late_tools_v1 import sha, read, require


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bundle', type=Path, required=True)
    parser.add_argument('--bundle-sha256', required=True)
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    frozen = args.bundle.resolve(strict=True)
    sys.path.insert(0, str(frozen))
    import wide_late_tools_v1 as protocol
    registration, fixture = protocol.validate(frozen, args.bundle_sha256)
    saved = frozen.parent / 'capture'
    index, assessment = read(saved / 'capture.json'), read(saved / 'assessment.json')
    require(sha(saved / 'assessment.json') == index['assessment_sha256']
            and sha(WORK / 'capture_wide_late_tools_v1.py') == index['capture_helper_sha256'], 'Capture/assessor binding changed')
    for relative, pin in index['files'].items():
        path = saved / relative
        require(path.resolve().is_relative_to(saved) and path.stat().st_size == pin['bytes']
                and sha(path) == pin['sha256'], 'Captured bytes differ')
    result, run = read(saved / 'run/result.json'), read(saved / 'run/manifest.json')
    require(run['registration'] == registration and run['bundle_sha256'] == args.bundle_sha256
            and result['build']['argv'] == registration['command']['argv'], 'Actual registered invocation differs')
    require(assessment['qualification'] == 'M3_HOLD' and assessment['performance_claim'] is False
            and assessment['original_three_target_result_changed'] is False, 'Claim scope differs')
    if assessment['status'] == 'EXACT_OUTPUTS_AND_SAME_23_NATIVE_KEYS_COLD_RESTORED':
        import parse_runfiles_admission_v1 as admission
        import parse_runfiles_page_coverage_v1 as coverage
        with (saved / 'run/console.log').open() as stream:
            rows = coverage.parse_console(stream)
        strict = admission.parse((saved / 'run/console.log').read_text())
        require(strict == assessment['admission_gate'] == result['admission_gate']
                and coverage.wide_observation(rows, strict['record']['measurement']) == assessment['coverage']
                and assessment['coverage'] == result['coverage'], 'Cold coverage replay differs')
        prior = WORK / 'results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/page-coverage-observations.json'
        require(sha(prior) == assessment['prior_observation_sha256']
                and {r['native_key'] for r in rows} == {r['native_key'] for r in read(prior)['pages']}, 'Original native key domain differs')
        expected = read(frozen / 'base/provenance/v5-upstream-assessment.json')['executables']
        require(set(assessment['executables']) == set(expected), 'Executable domain differs')
        for label, row in assessment['executables'].items():
            require(row['sha256'] == expected[label]['sha256'] == sha(saved / row['file'])
                    and row['bytes'] == expected[label]['bytes'], 'Upstream executable bytes differ')
        require((saved / 'executables/verified.txt').read_bytes() == fixture['expected_extra_output'].encode(), 'Late action output differs')
    else:
        require(assessment['status'] == 'LATE_TOOL_CAPTURE_FAILED_OR_INCOMPLETE'
                and isinstance(assessment.get('error'), str), 'Failure lacks its preserved cause')
    status_path = WORK.parent / 'outputs/SkyWalker-status.json'
    before = status_path.read_bytes()
    status = json.loads(before)
    prefix = '../work/results/skywalker-m3-wide-late-tools/' + protocol.NAME + '/'
    entry = dict(assessment, capture=prefix + 'capture/capture.json', capture_sha256=sha(saved / 'capture.json'),
                 assessment=prefix + 'capture/assessment.json', assessment_sha256=sha(saved / 'assessment.json'),
                 source_snapshot=registration['native_validation_snapshot'],
                 source_fixture_sha256=registration['fixture_sha256'],
                 limits=registration['limits'], recorder_sha256=sha(__file__))
    updated = deepcopy(status)
    attempts = updated['post_checkpoint_prototypes'].setdefault('wide_late_tool_restoration_attempts', {})
    require(protocol.NAME not in attempts or attempts[protocol.NAME] == entry, 'Existing late-tool record differs')
    attempts[protocol.NAME] = entry
    updated['latest_evidence']['wide_late_tool_restoration'] = entry['assessment']
    if args.record:
        status_io.write_status(before, updated)
    print(json.dumps({'status': entry['status'], 'recorded': args.record, 'qualification': 'M3_HOLD'}))


if __name__ == '__main__':
    main()
