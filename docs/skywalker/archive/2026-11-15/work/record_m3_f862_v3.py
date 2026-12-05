"""Record fresh capability evidence without promoting any milestone or packaged binary."""
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

work = Path(__file__).resolve().parent
evidence = work / 'results/skywalker-m3-tests/f862b1ba-v3-capture'
capture = json.loads((evidence / 'capture.json').read_text())
assert sha(evidence / 'assessment.json') == capture['assessment_sha256']
assert all(sha(evidence / name) == row['sha256'] for name, row in capture['files'].items())
assessment = json.loads((evidence / 'assessment.json').read_text())
equality_path = evidence / 'output-equality/assessment.json'
equality = json.loads(equality_path.read_text())
assert equality['status'] == 'EXACT_BINARY_AND_GENERATED_HEADER_EQUALITY_PASS'
assert equality['source_assessment_sha256'] == sha(evidence / 'assessment.json')
assert all(sha(evidence / 'output-equality' / name) == row['sha256']
           for name, row in equality['retained_upstream_artifacts'].items())
binary_path = work / 'results/skywalker-paging/paging160-binary.json'
binary = json.loads(binary_path.read_text())
assert assessment['candidate_revision'] == binary['revision']
assert assessment['status'] == 'THREE_ARM_CAPABILITY_PASS'
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
    ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
status['latest_validation_binary'] = {
    **binary, 'provenance': '../work/results/skywalker-paging/paging160-binary.json',
    'provenance_sha256': sha(binary_path), 'promoted_to_packaged_deliverable': False}
status['post_checkpoint_prototypes']['real_cgo_runfiles_f862_v3'] = {
    'source_revision': binary['revision'], 'status': assessment['status'],
    'assessment': '../work/results/skywalker-m3-tests/f862b1ba-v3-capture/assessment.json',
    'assessment_sha256': sha(evidence / 'assessment.json'),
    'capture': '../work/results/skywalker-m3-tests/f862b1ba-v3-capture/capture.json',
    'capture_sha256': sha(evidence / 'capture.json'),
    'supplementary_output_equality': '../work/results/skywalker-m3-tests/f862b1ba-v3-capture/output-equality/assessment.json',
    'supplementary_output_equality_sha256': sha(equality_path),
    'captured_files': len(capture['files']), 'arms': list(assessment['arms']),
    'passed': [
        'Fresh isolated output, repository, repository-content and disk caches on the home filesystem for each arm.',
        'Upstream, candidate ordinary and candidate action-paging-zero pass the two uncached named Go tests with matching actual spawn mnemonic counts.',
        'Each arm has exactly one producer for each of three generated cgo headers and one local spawn per named test.',
        'Candidate native request traces show exactly one admission/completion per test target and target window one.',
        'Action paging records 31 publications, 83 deserializations, 114 evictions and no pager failures; encoded resident target and ending bytes are zero.',
        'Sources and binaries remain unchanged; each owned Bazel server shuts down successfully.',
        'All four linked binaries and three generated headers match byte for byte across the three arms; representative artifacts are retained.'
    ],
    'limits': [
        'Seven unsupported action-payload registrations remain explicit: one nonordinary derived artifact, two rich-data/discovered-module values, four nonlocal/nonregular metadata values.',
        'Fifty synchronous cold reads remain; the test does not qualify full asynchronous operation.',
        'These capability runs have scheduling flags but no hard dedicated cgroup or qualified performance measurement.',
        *[gap for gap in assessment['remaining'] if gap != 'Exact cross-arm output identity where deterministic']
    ], 'qualification': 'M3_HOLD', 'performance_claim': False}
status['overall_status'] = 'INCOMPLETE: fresh three-arm cgo/runfiles capability checks pass; M0-M3 remain partial'
status['source_state'] = (
    'Source f862b1ba is immutable paging160: 64 scoped native cases passed across five targets; '
    'last full suite at157 passed 5145 cases with eight skipped across 97 targets. A fresh validation '
    'binary passes real cgo/runfiles tests against upstream and with forced action paging. '
    'Packaged executable and native95 timing-study provenance remain unchanged. Production producer '
    'integration, cross-page identity, bounded final results, complete graph closure and M3 cohorts remain open.')
status['latest_evidence']['fresh_real_test_capability'] = status['post_checkpoint_prototypes']['real_cgo_runfiles_f862_v3']['assessment']
wide_evidence = work / 'results/skywalker-m3-wide-three/f862b1ba-v3/failure-capture'
if wide_evidence.exists():
    wide_capture = json.loads((wide_evidence / 'capture.json').read_text())
    assert sha(wide_evidence / 'assessment.json') == wide_capture['assessment_sha256']
    assert all(sha(wide_evidence / name) == row['sha256'] for name, row in wide_capture['files'].items())
    status['post_checkpoint_prototypes']['wide_f862_v3'] = {
        'source_revision': binary['revision'], 'status': 'FAILED_CAPABILITY_RUNS_PRESERVED',
        'assessment': '../work/results/skywalker-m3-wide-three/f862b1ba-v3/failure-capture/assessment.json',
        'assessment_sha256': sha(wide_evidence / 'assessment.json'),
        'capture_sha256': sha(wide_evidence / 'capture.json'),
        'candidate': 'External exec-config C++ helper failed linking runtime symbols; registration omitted the pinned Linux --host_linkopt=-lstdc++ flag.',
        'upstream': 'Repository fetch TLS handshake timeout before linking; differential diagnosis remains inconclusive.',
        'paging_arm': 'NOT_RUN after identifying the configuration omission',
        'next': 'Separately registered v4 applies the same missing flag to every arm; source and toolchain bytes remain unchanged.',
        'qualification': 'M3_HOLD', 'performance_claim': False}
    status['latest_evidence']['fresh_wide_capability'] = status['post_checkpoint_prototypes']['wide_f862_v3']['assessment']
    status['overall_status'] = 'INCOMPLETE: fresh cgo/runfiles capability passes; wide configuration and network failures preserved; M0-M3 remain partial'
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': assessment['status'], 'milestones_complete': False}))
