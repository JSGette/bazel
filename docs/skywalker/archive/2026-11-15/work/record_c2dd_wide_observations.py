"""Preserve scoped successful observations alongside the unchanged failed 23-page gate."""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import record_runfiles_profile_checkpoint as status_io
import parse_runfiles_admission_v1 as admission

WORK = Path(__file__).resolve().parent
STATUS = WORK.parent / 'outputs/SkyWalker-status.json'
NAME = 'c2dd9018-runfiles-paging-v1'
ROOT = WORK / 'results/skywalker-m3-wide-three' / NAME
SAVED = ROOT / 'candidate_action_paging_zero-capture'


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    return json.loads(path.read_text())


def main():
    before = STATUS.read_bytes()
    status = json.loads(before)
    original = status['post_checkpoint_prototypes']['wide_runfiles_paging_attempts'][NAME]
    assert original['status'] == 'WIDE_RUNFILES_PAGING_CAPABILITY_FAILED'
    assert original['replayed_error'] == 'ValueError: Fresh-command distinct first-restoration coverage differs'
    assert sha(SAVED / 'capture.json') == original['capture_sha256']
    assert sha(SAVED / 'assessment.json') == original['assessment_sha256']
    index, assessment = read(SAVED / 'capture.json'), read(SAVED / 'assessment.json')
    upstream = read(ROOT / 'frozen/provenance/v5-upstream-assessment.json')['executables']
    files = ['run/console.log', 'candidate_action_paging_zero-registered-result.json']
    assert set(assessment['executables']) == set(upstream) and len(upstream) == 3
    for label, value in assessment['executables'].items():
        assert (value['sha256'], value['bytes']) == (upstream[label]['sha256'], upstream[label]['bytes'])
        files.append(value['file'])
    for name in files:
        path = SAVED / name
        assert path.resolve().is_relative_to(SAVED.resolve())
        assert sha(path) == index['files'][name]['sha256'] and path.stat().st_size == index['files'][name]['bytes']
    console = (SAVED / 'run/console.log').read_text()
    reports = [line for line in console.splitlines()
               if line.removeprefix('INFO: ').startswith(admission.PREFIX)]
    assert len(reports) == 1
    observed = admission.parse_record(reports[0])  # Structural validation, not the failed 23/23 gate.
    measured = observed['measurement']
    assert measured['committedPublications'] == 23 and measured['firstRestoredPages'] == 20
    registered = read(SAVED / 'candidate_action_paging_zero-registered-result.json')
    assert registered['status'] == 'REGISTERED_CAPABILITY_PASS'
    ordinary = registered['activation']['parsed_action_payload_snapshot']
    result = {
        'status': 'SCOPED_OBSERVATIONS_WITH_RESTORATION_COVERAGE_GAP',
        'source_revision': original['source_revision'], 'capture_sha256': original['capture_sha256'],
        'assessment_sha256': original['assessment_sha256'],
        'original_gate_status': original['status'], 'exact_three_upstream_output_bytes': True,
        'executables': assessment['executables'], 'ordinary_pager': ordinary,
        'runfiles_admission_observation': observed, 'rich_pages_published': 23,
        'distinct_rich_pages_restored': 20, 'distinct_rich_pages_unproved': 3,
        'missing_page_identities_known': False, 'qualification': 'M3_HOLD',
        'performance_claim': False, 'heap_qualification': False,
        'scope': 'Preserved executable equality and scalar counts; no promotion of the failed 23/23 gate.',
        'helper_sha256': sha(Path(__file__)),
    }
    path = ROOT / 'scoped-paging-observations.json'
    if path.exists():
        assert read(path) == result
    else:
        with path.open('x') as stream:
            json.dump(result, stream, indent=2)
            stream.write('\n')
    updated = deepcopy(status)
    reports = updated['post_checkpoint_prototypes'].setdefault('wide_runfiles_paging_observations', {})
    entry = dict(result, evidence='../work/results/skywalker-m3-wide-three/' + NAME + '/' + path.name,
                 evidence_sha256=sha(path))
    assert NAME not in reports or reports[NAME] == entry
    reports[NAME] = entry
    assert updated['post_checkpoint_prototypes']['wide_runfiles_paging_attempts'][NAME] == original
    status_io.write_status(before, updated)
    print(json.dumps({'status': result['status'], 'exact_three_upstream_output_bytes': True,
                      'rich_pages_restored': '20/23', 'original_gate_changed': False}))


if __name__ == '__main__':
    main()
