"""Record the registered 23/23 result alongside the failed cross-configuration comparison."""
from copy import deepcopy
import json
from pathlib import Path
import parse_runfiles_admission_v1 as admission
import parse_runfiles_page_coverage_v1 as coverage
import record_runfiles_profile_checkpoint as status_io
from capture_wide_late_tools_v1 import sha, read, require

WORK = Path(__file__).resolve().parent
NAME = '37efb74c-late-tools-v1'
ROOT = WORK / 'results/skywalker-m3-wide-late-tools' / NAME
SAVED = ROOT / 'capture'


def main():
    status_path = WORK.parent / 'outputs/SkyWalker-status.json'
    before = status_path.read_bytes()
    status = json.loads(before)
    original = status['post_checkpoint_prototypes']['wide_late_tool_restoration_attempts'][NAME]
    require(original['status'] == 'LATE_TOOL_CAPTURE_FAILED_OR_INCOMPLETE'
            and original['error'] == 'ValueError: Late consumer native key domain differs from the original 23-page build',
            'Expected preserved cross-configuration comparison failure')
    require(sha(SAVED / 'capture.json') == original['capture_sha256']
            and sha(SAVED / 'assessment.json') == original['assessment_sha256'], 'Capture changed')
    index = read(SAVED / 'capture.json')
    for name in ('run/result.json', 'run/manifest.json', 'run/console.log', 'run/shutdown/result.json'):
        require(sha(SAVED / name) == index['files'][name]['sha256'], 'Captured run file changed')
    result, manifest = read(SAVED / 'run/result.json'), read(SAVED / 'run/manifest.json')
    require(result['status'] == 'LATE_TOOL_23_PAGE_RESTORE_CAPABILITY_PASS'
            and result['build']['returncode'] == result['shutdown_returncode'] == 0
            and '--nocheck_visibility' in result['build']['argv']
            and result['build']['argv'] == manifest['registration']['command']['argv'],
            'Registered separate late-tool probe did not pass')
    console = SAVED / 'run/console.log'
    strict = admission.parse(console.read_text())
    with console.open() as stream:
        parsed = coverage.parse_console(stream)
    measured = coverage.wide_observation(parsed, strict['record']['measurement'])
    require(strict == result['admission_gate'] and measured == result['coverage'], 'Native cold replay differs')
    expected = read(ROOT / 'frozen/base/provenance/v5-upstream-assessment.json')['executables']
    for label, row in original['executables'].items():
        require(row['sha256'] == expected[label]['sha256'] == sha(SAVED / row['file'])
                and row['bytes'] == expected[label]['bytes'], 'Historical output bytes differ')
    require(len(original['executables']) == 3 and (SAVED / 'executables/verified.txt').read_bytes()
            == b'skywalker-late-tools-v1:23\n', 'Missing original executable or late output')
    producer = result['output_oracle']['producer']['late_consumer']
    require(producer['mnemonic'] == 'SkyWalkerLateRunfiles'
            and producer['targetLabel'] == '//skywalker_late_tools:verify'
            and not producer.get('cacheHit', False), 'Late native action differs')
    old_path = WORK / 'results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/page-coverage-observations.json'
    old_keys = {row['native_key'] for row in read(old_path)['pages']}
    new_keys = {row['native_key'] for row in parsed}
    entry = {'status': 'REGISTERED_LATE_TOOL_23_OF_23_COLD_RESTORE_PASS_WITH_DIFFERENT_CONFIGURED_KEYS',
        'source_revision': original['source_revision'], 'capture_sha256': original['capture_sha256'],
        'exact_three_upstream_output_bytes': True, 'native_action_count': 15605,
        'extra_consumer_executed': True, 'rich_publications': 23, 'distinct_first_restored': 23,
        'admission_gate': strict, 'page_coverage': measured,
        'prior_native_key_count': len(old_keys), 'native_key_intersection': len(old_keys & new_keys),
        'same_original_native_key_domain': False, 'visibility_checks_disabled': True,
        'configuration_explanation': 'check_visibility is a CoreOptions fragment field. The diagnostic sets it false; native configured identities differ from the original check-enabled command.',
        'original_three_target_result_changed': False, 'original_capture_gate_status': original['status'],
        'provider_persistence_claim': False, 'performance_claim': False, 'heap_qualification': False,
        'qualification': 'M3_HOLD', 'helper_sha256': sha(Path(__file__)),
        'limits': ['Scoped additive native tool-demand proof only.',
                   'Original three-target build remains 18/23; cross-configuration native-key equality failed.']}
    path = ROOT / 'scoped-late-tool-observations.json'
    if path.exists():
        require(read(path) == entry, 'Existing observation differs')
    else:
        with path.open('x') as stream:
            json.dump(entry, stream, indent=2)
            stream.write('\n')
    updated = deepcopy(status)
    attempts = updated['post_checkpoint_prototypes'].setdefault('wide_late_tool_scoped_observations', {})
    saved = dict(entry, evidence='../' + path.relative_to(WORK.parent).as_posix(), evidence_sha256=sha(path))
    require(NAME not in attempts or attempts[NAME] == saved, 'Existing scoped status differs')
    attempts[NAME] = saved
    status_io.write_status(before, updated)
    print(json.dumps({'status': entry['status'], 'cold_restoration': '23/23',
                      'original_gate_changed': False, 'qualification': 'M3_HOLD'}))


if __name__ == '__main__':
    main()
