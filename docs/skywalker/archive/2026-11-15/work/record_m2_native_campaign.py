"""Record a preserved fixed campaign attempt without claiming a milestone or binary upgrade."""
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile

from capture_m2_native_campaign import assess_rows

label, = sys.argv[1:]
assert re.fullmatch(r'paging[0-9]+', label)
work = Path(__file__).resolve().parent
folder = work / 'results/skywalker-paging' / (label + '-campaign-raw')


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


capture = json.loads((folder / 'capture.json').read_text())
for name, pin in capture['files'].items():
    path = folder / name
    assert path.resolve().is_relative_to(folder.resolve())
    assert path.stat().st_size == pin['bytes'] and sha(path) == pin['sha256']
assessment = json.loads((folder / 'assessment.json').read_text())
replay = assess_rows(folder / 'outputs/native-invocation-campaign.jsonl')
for name in ('completed_cases', 'completed_evaluations', 'edgeless_cases', 'rewind_cases',
             'seed_rows_sha256', 'M2_complete', 'performance_claim'):
    assert assessment[name] == replay[name]
passed = assessment['status'] == 'FINITE_NATIVE_CAMPAIGN_PASS'
assert not passed or (replay['status'] == 'PASS' and assessment['junit_pass']
                      and assessment['command_returncode'] == 0)
status_path = work.parent / 'outputs/SkyWalker-status.json'
before = status_path.read_bytes()
status = json.loads(before)
protected_names = ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint',
                   'source_tree', 'milestones', 'latest_validation_binary', 'latest_source_revision')
protected = {name: deepcopy(status[name]) for name in protected_names}
entry = status['post_checkpoint_prototypes'].setdefault('native_request_order_campaign', {
    'attempts': [], 'qualification': 'M2_HOLD', 'performance_claim': False,
    'scope': 'Native ParallelEvaluator graph/request orders, bounded fsync test ledger and gated reference readiness',
    'limits': ['No physical paging claim from the gated reference',
               'No whole-heap or memory plateau qualification',
               'No Bazel provider closure or M2 completion claim'],
})
assert not any(attempt['snapshot'] == label for attempt in entry['attempts'])
entry['attempts'].append({
    **assessment, 'capture': '../work/results/skywalker-paging/' + folder.name + '/capture.json',
    'capture_sha256': sha(folder / 'capture.json'),
    'registration_sha256': sha(folder / 'registration.json'),
    'raw_report_sha256': sha(folder / 'outputs/native-invocation-campaign.jsonl'),
    'source_commit': None,
})
recovery_path = folder.parent / (label + '-campaign-capture-recovery.json')
if recovery_path.exists():
    recovery = json.loads(recovery_path.read_text())
    assert recovery['status'] == 'INCOMPLETE_CAPTURE_PRESERVED'
    assert recovery['native_campaign_rerun'] is False
    assert recovery['original_directory'] == folder.name
    preserved = folder.parent / recovery['preserved_directory']
    assert preserved.resolve().parent == folder.parent.resolve() and not preserved.is_symlink()
    pins = recovery['files_sha256']
    assert set(pins) == {'capture-helper.py', 'command.json', 'native-command.log',
                         'overlay-verification.json', 'registration.json', 'snapshot.json'}
    assert {p.name for p in preserved.iterdir()} == set(pins)
    for name, digest in pins.items():
        assert not (preserved / name).is_symlink()
        assert sha(preserved / name) == sha(folder / name) == digest
    entry['attempts'][-1]['capture_recovery'] = {
        'receipt': '../work/results/skywalker-paging/' + recovery_path.name,
        'receipt_sha256': sha(recovery_path), 'native_campaign_rerun': False,
        'scope': 'Incomplete collector output preserved; same single native invocation replayed after its JUnit capture was supplied.',
    }
entry['latest_attempt_snapshot'] = label
junit_recovery_path = folder.parent / (label + '-campaign-junit-recovery.json')
if junit_recovery_path.exists():
    recovery = json.loads(junit_recovery_path.read_text())
    assert recovery['status'] == 'INCOMPLETE_JUNIT_CAPTURE_PRESERVED'
    assert recovery['native_campaign_rerun'] is False
    preserved = folder.parent / recovery['preserved_directory']
    assert preserved.resolve().parent == folder.parent.resolve() and not preserved.is_symlink()
    assert set(recovery['files_sha256']) == {'summary.json'}
    assert {p.relative_to(preserved).as_posix() for p in preserved.rglob('*') if p.is_file()} == {'summary.json'}
    assert sha(preserved / 'summary.json') == recovery['files_sha256']['summary.json']
    old_summary = json.loads((preserved / 'summary.json').read_text())
    assert old_summary['targets'] == [{'target': 'skyframe/InvocationDependencyCampaignTest',
                                       'files': {}, 'status': 'NO_TEST_XML'}]
    assert sha(folder.parent / (label + '-campaign/summary.json')) == recovery['corrected_summary_sha256']
    entry['attempts'][-1]['junit_capture_recovery'] = {
        'receipt': '../work/results/skywalker-paging/' + junit_recovery_path.name,
        'receipt_sha256': sha(junit_recovery_path), 'native_campaign_rerun': False,
        'scope': 'Empty old-output capture preserved; corrected capture uses the same passing native invocation.',
    }
entry['status'] = assessment['status']
if not passed:
    entry['latest_failure'] = {
        'snapshot': label, 'completed_seed_prefix': assessment['completed_cases'],
        'test_log': '../work/results/skywalker-paging/' + folder.name + '/test.log',
        'note': 'Exact native failure preserved; repair requires a new frozen registration. Fixed seed counts and timeouts remain unchanged.',
    }
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=status_path.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert status_path.read_bytes() == before
os.replace(temporary, status_path)
print(json.dumps({'snapshot': label, 'status': entry['status'], 'qualification': 'M2_HOLD'}))
