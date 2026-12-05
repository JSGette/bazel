"""Record the completed, scoped v3 overhead qualification without upgrading M0."""
from pathlib import Path
import json
import os
import tempfile
import update_invocation_status as proof

directory = proof.WORK / 'results/skywalker-m0/v3'
capture = proof.read_json(directory / 'capture.json')
for name, expected in capture['files_sha256'].items():
    assert proof.digest(proof.child(directory, name)) == expected
assessment = proof.read_json(directory / 'assessment.json')
registration = proof.read_json(directory / 'registration.json')
assert capture['invocations'] == capture['successful_invocations'] == 52
assert assessment['status'] == assessment['instrumentation_comparison_gate'] == 'PASS'
assert assessment['M0_complete'] is False
assert len(assessment['comparisons']) == 2
assert all(row['high'] <= 1.05 and row['status'] == 'PASS' for row in assessment['comparisons'])
assert registration['config']['observer_mode'] == 'cgroup-placement'
before = proof.STATUS.read_bytes()
status = json.loads(before)
m0 = status['milestones']['M0']
m0['status'] = 'PARTIAL; registered local coarse observer overhead PASS; remaining attribution/timing HOLD'
m0['instrumentation_study_v3'] = {
    'capture': proof.link(directory / 'capture.json'),
    'assessment': proof.link(directory / 'assessment.json'),
    'registration': proof.link(directory / 'registration.json'),
    'registration_file_sha256': proof.digest(directory / 'registration.json'),
    'registration_protocol_digest': assessment['registration_sha256'],
    'invocations': 52, 'successful_invocations': 52, 'pilot_blocks': 6, 'confirmation_blocks': 20,
    'status': 'PASS', 'comparisons': assessment['comparisons'],
    'familywise_procedure': assessment['familywise_procedure'],
    'observer_mode': 'cgroup-placement', 'observer_interval_seconds': 0.25,
    'observed_logs': ['execution.json'], 'scope': assessment['scope'],
    'performance_advantage_claim': False, 'M0_complete': False,
    'excluded_claims': [
        'Diagnostic PSS/BEP path is not qualified by this reduced-cost path.',
        'Native action-demand/cache-resolution/dispatch endpoints, shared-page attribution and other executor modes remain unqualified.',
        'Packaged a6fbcd6e binary was the fixed harness control; this is not a new SkyWalker candidate performance comparison.',
    ],
}
passed = 'Registered v3 local instrumentation overhead gate passes52/52 invocations: upper simultaneous wall1.0169403 and charged CPU1.0488204, with observer/launcher CPU included.'
if passed not in m0['passed']:
    m0['passed'].append(passed)
m0['missing'] = [
    'Native action-demand, cache-resolution, dispatch and execution timing endpoint qualification.',
    'General persistent-worker/remote/fallback executor attribution and controlled shared-page/cache comparisons.',
    'Any diagnostic PSS/BEP measurement path needs its own qualification; v2 remains HOLD.',
]
m0['qualification_scope'] = ('Registered local linux-sandbox coarse cgroup observer/retention/execution-log overhead only. '
    'No total-control-memory or candidate-economic claim; M0 remains partial.')
status['latest_evidence']['instrumentation_v3'] = proof.link(directory / 'assessment.json')
status['next_required_implementation'] = [
    line.replace('Qualify the lower-cost instrumentation path and remaining M0 attribution/timing endpoints.',
                 'Complete remaining M0 native timing, executor and memory-attribution qualification; coarse local observer overhead has passed.')
    for line in status['next_required_implementation']
]
status['next_slice_details']['parallel_measurement'] = 'Coarse local observer PASS; native timing/executor/memory attribution remains open'
status['next_slice_details']['remaining_gates'] = status['next_required_implementation']
status['source_state'] = status['source_state'].replace(
    'Instrumentation v2 completed all52 runs; overhead HOLD.',
    'Instrumentation v2 remains HOLD; fresh v3 completed52/52 with scoped coarse overhead PASS. M0 remains partial.')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'instrumentation_v3': 'PASS', 'invocations': 52, 'M0_complete': False}))
