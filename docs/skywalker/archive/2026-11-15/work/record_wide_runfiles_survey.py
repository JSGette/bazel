"""Record a sealed wide census attempt, preserving incompleteness and exact output evidence."""
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile
import capture_wide_diagnostics_v1 as capture
import update_invocation_status as proof


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


name, = sys.argv[1:]
assert sys.platform == 'linux', 'Linux path semantics required for exact command replay'
assert '/' not in name and '\\' not in name and '..' not in name
evidence = proof.WORK / 'results/skywalker-m3-wide-three' / name
frozen = evidence / 'frozen'
folder = evidence / 'candidate_action_paging_zero-capture'
bundle = proof.read_json(frozen / 'bundle-sha256.json')
for relative, digest in bundle['files'].items():
    assert sha(proof.child(frozen, relative)) == digest
for helper in ('capture_wide_diagnostics_v1.py', 'prepare_wide_diagnostics_v1.py',
               'parse_action_payload_diagnostics_v2.py', 'parse_runfiles_shape_survey_v3.py'):
    assert sha(proof.WORK / helper) == bundle['files'][helper]
index = proof.read_json(folder / 'capture.json')
assessment_path = folder / 'assessment.json'
assert sha(assessment_path) == index['assessment_sha256']
for relative, pin in index['files'].items():
    path = proof.child(folder, relative)
    assert path.stat().st_size == pin['bytes'] and sha(path) == pin['sha256']
assessment = proof.read_json(assessment_path)
registration = proof.read_json(frozen / 'registration.json')
prepared = proof.read_json(frozen / 'candidate_action_paging_zero-prepared.json')
assert capture.validate_mode(registration, proof.read_json(frozen / 'protocol-registration.json'),
                             prepared, proof.read_json(frozen / 'provenance/v5-prepared.json'))
assert assessment['bundle_sha256'] == sha(frozen / 'bundle-sha256.json')
assert assessment['performance_claim'] is False and assessment['qualification'] == 'M3_HOLD'
assert assessment['registered_status'] == 'REGISTERED_CAPABILITY_PASS' and assessment['returncode'] == 0
snapshot = assessment['activation']['parsed_action_payload_snapshot']
replay = capture.diagnostic_evidence((folder / 'run/console.log').read_text(), snapshot, True)
assert replay['diagnostics'] == assessment['diagnostics']
assert replay['runfiles_shape_survey'] == assessment['runfiles_shape_survey']
survey = replay['runfiles_shape_survey']
upstream = proof.read_json(frozen / 'provenance/v5-upstream-assessment.json')['executables']
executables = assessment['executables']
assert set(executables) == set(upstream) and len(executables) == 3
assert all((row['sha256'], row['bytes']) == (upstream[label]['sha256'], upstream[label]['bytes'])
           for label, row in executables.items())
for row in executables.values():
    path = proof.child(folder, row['file'])
    assert path.stat().st_size == row['bytes'] and sha(path) == row['sha256']
complete = assessment['status'] == capture.SURVEY_PASS
binding = None
if complete:
    capture.require_complete_survey(replay)
    binding_path = evidence / 'survey-v3-run-binding.json'
    binding = proof.read_json(binding_path)
    assert binding['status'] == 'SURVEY_V3_RAW_BINDING_PASS'
    assert binding['capture_sha256'] == sha(folder / 'capture.json')
    assert binding['assessment_sha256'] == sha(assessment_path)
else:
    assert assessment['status'] == 'DIAGNOSTIC_OR_CAPABILITY_FAILED'
    assert survey['status'] != 'COMPLETE_SCOPED_CENSUS'
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
entry = {
    'status': 'COMPLETE_SCOPED_RUNFILES_CENSUS_PASS' if complete else 'RUNFILES_CENSUS_INCOMPLETE',
    'source_revision': registration['source_revision'], 'source_snapshot': registration['source_snapshot'],
    'bundle_sha256': sha(frozen / 'bundle-sha256.json'),
    'assessment': proof.link(assessment_path), 'assessment_sha256': sha(assessment_path),
    'capture': proof.link(folder / 'capture.json'), 'capture_sha256': sha(folder / 'capture.json'),
    'exact_three_upstream_output_bytes': True, 'executables': executables,
    'diagnostics': replay['diagnostics'], 'runfiles_shape_survey': survey,
    'pager_snapshot': snapshot, 'capture_error': assessment.get('error'),
    'raw_binding': binding,
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': [
        'One fresh capability/census observation, not a paired performance comparison.',
        'All truncated, opaque or skipped observations remain failures of the registered complete-census gate.',
        'The census covers typed resident structure, outer metadata classes/paths and exact native resolved-symlink delegate edges. Other metadata interiors, owners, roots and full provider closure remain outside it.',
        'Finite runfiles paging is disabled for this census. Structural counts do not prove larger pager admission, cross-page identity or heap reclamation.',
        'A failed complete-census attempt has no passing supplementary full raw-binding assertion.',
        'M0-M3 memory, lifetime, cost and broader compatibility gates remain open.',
    ],
}
status['post_checkpoint_prototypes'].setdefault('wide_runfiles_shape_survey_attempts', {})[name] = entry
status['latest_evidence']['wide_runfiles_shape_survey'] = entry['assessment']
assert all(status[key] == value for key, value in protected.items()
           if key not in ('post_checkpoint_prototypes', 'latest_evidence'))
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'summary': survey['summary'],
    'exact_three_outputs': True, 'qualification': 'M3_HOLD'}))
