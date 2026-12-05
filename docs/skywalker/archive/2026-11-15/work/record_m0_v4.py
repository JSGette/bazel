"""Record the fixed scoped native overhead result, preserving all broader milestone holds."""
from copy import deepcopy
from pathlib import Path
import hashlib
import json
import os
import tempfile
import update_invocation_status as proof

root = proof.WORK / 'results/skywalker-m0'
capture = json.loads((root / 'v4/capture.json').read_text())
for relative, digest in capture['files_sha256'].items():
    assert hashlib.sha256((root / 'v4' / relative).read_bytes()).hexdigest() == digest
original = json.loads((root / 'v4/assessment.json').read_text())
corrected_path = root / 'v4-assessment-scope-corrected.json'
corrected = json.loads(corrected_path.read_text())
assert capture['successful_invocations'] == capture['invocations'] == 52
assert corrected['comparisons'] == original['comparisons']
assert corrected['status'] == original['status'] == 'PASS'
assert corrected['common_path_overhead_qualified'] is False
assert corrected['M0_complete'] is False
assert all(row['high'] <= 1.05 for row in corrected['comparisons'])
source = proof.WORK / 'skywalker/scripts/skywalker/qualify_native_instrumentation_v4.py'
assert proof.digest(source) == corrected['reassessment_provenance']['source_sha256']
bundle = root / 'v4-reassessment'
bundle.mkdir(exist_ok=False)
files = {}
for path in (root / 'v4/frozen-tools').iterdir():
    data = source.read_bytes() if path.name == source.name else path.read_bytes()
    (bundle / path.name).write_bytes(data)
    files[path.name] = hashlib.sha256(data).hexdigest()
(bundle / 'assessment.json').write_bytes(corrected_path.read_bytes())
files['assessment.json'] = proof.digest(corrected_path)
(bundle / 'manifest.json').write_text(json.dumps({
    'scope_only_correction': True, 'frozen_originals_unchanged': True, 'files': files,
    'original_capture_sha256': proof.digest(root / 'v4/capture.json'),
}, indent=2) + '\n')
before = proof.STATUS.read_bytes()
status = json.loads(before)
preserved = deepcopy(status['milestones'])
status['milestones']['M0']['instrumentation_study_v4'] = {
    'status': 'PASS', 'scope': corrected['scope'],
    'source_revision': '6d64041a5845b819070a4a3ec1de8ba6ef5562be',
    'binary_sha256': '4d330e8765b11fe1d7de084150e91206e1eeb2e96194d582713c32cfb0faca5d',
    'invocations': 52, 'successful_invocations': 52, 'pilot_blocks': 6, 'confirmation_blocks': 20,
    'comparisons': corrected['comparisons'], 'familywise_procedure': corrected['familywise_procedure'],
    'registration_digest': corrected['registration_sha256'],
    'registration_file_sha256': capture['registration_sha256'],
    'capture': str(root / 'v4/capture.json'), 'captured_files': capture['copied_files'],
    'assessment': str(bundle / 'assessment.json'), 'source_bundle': str(bundle / 'manifest.json'),
    'original_report_label_correction': 'Original inherited common_path_overhead_qualified label was misleading; corrected report preserves paired estimates/decision and explicitly excludes shared scaffold cost.',
    'common_path_overhead_qualified': False, 'M0_complete': False,
    'remaining_holds': [corrected['common_path_scope'], *corrected['remaining_native_endpoint_gates']],
    'performance_advantage_claim': False,
}
prototype = status['post_checkpoint_prototypes']['native_timing_binary95']
prototype['instrumentation_overhead_qualified'] = True
prototype['qualification_scope'] = corrected['scope']
prototype['qualification_exclusions'] = corrected['remaining_native_endpoint_gates']
status['latest_evidence']['native_timing_overhead_v4'] = str(bundle / 'assessment.json')
assert {key: value for key, value in status['milestones']['M0'].items()
        if key != 'instrumentation_study_v4'} == preserved['M0']
assert all(status['milestones'][key] == value for key, value in preserved.items() if key != 'M0')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'v4_scoped_gate': 'PASS', 'invocations': 52,
                  'upper_bounds': [row['high'] for row in corrected['comparisons']], 'M0_complete': False}))
