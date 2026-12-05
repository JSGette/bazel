"""Record an independently replayed v5 study without promoting broader milestone claims."""
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

folder = proof.WORK / 'results/skywalker-m0/v5-193-study-1'
capture = proof.read_json(folder / 'capture.json')
for name, digest in capture['files_sha256'].items():
    assert proof.digest(proof.child(folder, name)) == digest
registered = proof.read_json(folder / 'registration.json')
runs_path = folder / 'runs.json'
rows = proof.read_json(runs_path)
assessment_path = folder / 'reassessment.json'
assessment = proof.read_json(assessment_path)
raw_proof = assessment['reassessment_provenance']
canonical_digest = hashlib.sha256(json.dumps(registered, sort_keys=True,
    separators=(',', ':')).encode()).hexdigest()
assert raw_proof['raw_native_evidence_rechecked']
assert raw_proof['original_runs_sha256'] == proof.digest(runs_path)
assert assessment['registration_sha256'] == canonical_digest
assert raw_proof['original_registration_sha256'] == canonical_digest
assert capture['registration_sha256'] == proof.digest(folder / 'registration.json')
assert registered['schema'] == 'skywalker-m0-native-instrumentation-v5'
assert len(rows) == 52 and all(row['returncode'] == 0 and not row['oracle_errors'] for row in rows)
assert all(not row['preflight_only'] for row in rows)
assert sum(row['stage'] == 'pilot' for row in rows) == 12
assert sum(row['stage'] == 'confirmation' for row in rows) == 40
assert assessment['native_endpoint_gate'] == 'PASS'
assert not assessment['M0_complete'] and not assessment['common_path_overhead_qualified']
assert not assessment['performance_advantage_claim']
binary_path = proof.EVIDENCE / 'paging193-binary.json'
binary = proof.read_json(binary_path)
assert registered['config']['pins']['binary']['sha256'] == binary['binary_sha256']
assert registered['config']['pins']['binary']['path'] == binary['binary']
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
entry = {
    'status': assessment['status'], 'scope': assessment['scope'],
    'source_revision': binary['revision'], 'binary_sha256': binary['binary_sha256'],
    'native_binary': proof.link(binary_path), 'native_binary_record_sha256': proof.digest(binary_path),
    'assessment': proof.link(assessment_path), 'assessment_sha256': proof.digest(assessment_path),
    'capture': proof.link(folder / 'capture.json'),
    'capture_sha256': proof.digest(folder / 'capture.json'),
    'registration_sha256': proof.digest(folder / 'registration.json'),
    'invocations': 52, 'pilot_blocks': 6, 'confirmation_blocks': 20,
    'comparisons': assessment.get('comparisons', []),
    'native_endpoint_gate': assessment['native_endpoint_gate'],
    'instrumentation_comparison_gate': assessment.get('instrumentation_comparison_gate'),
    'common_path_overhead_qualified': False, 'performance_advantage_claim': False,
    'qualification': 'M0_M3_HOLD', 'sample_extension': 'Forbidden',
    'preflight': proof.link(proof.WORK / 'results/skywalker-m0/v5-193-preflight-2/reassessment.json'),
    'limits': assessment['remaining_native_endpoint_gates'] + [
        'Only the registered four-action native trace/cgroup observer path is assessed; no whole-workload speedup follows.',
        'The identical coordinator, clone3 placement and payload self-report scaffold remains unqualified against uninstrumented execution.',
        'The first diagnostic preflight executed successfully but its raw replay exposed a strict trailing-LF comparison bug; that evidence remains preserved.',
        'New harness sources are frozen paging195 and copied into immutable tools193b; this record does not claim they were part of native binary193.',
        'Source, packaged executable, production graph closure and all other M0-M3 gates retain their independent provenance.',
    ],
}
status['post_checkpoint_prototypes']['native_instrumentation_v5_193'] = entry
status['latest_evidence']['native_instrumentation_v5'] = entry['assessment']
failure = ('V5 preflight1 on binary193 passed native execution but raw replay rejected the native '
           '/proc cgroup trailing LF. Frozen tools193b use exact one-LF validation with a captured '
           'regression. Fresh preflight2 and its independent raw replay pass; both diagnostic runs '
           'are excluded from the fixed 52-invocation study.')
if failure not in status['prior_failures_preserved']:
    status['prior_failures_preserved'].append(failure)
assert all(status[name] == value for name, value in protected.items()
           if name not in ('post_checkpoint_prototypes', 'latest_evidence', 'prior_failures_preserved'))
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'invocations': 52,
                  'comparisons': entry['comparisons'], 'qualification': 'M0_M3_HOLD'}))
