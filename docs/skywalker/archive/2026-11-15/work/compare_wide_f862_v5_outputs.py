"""Compare retained wide executables after all registered arms complete."""
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

base = Path(__file__).resolve().parent / 'results/skywalker-m3-wide-three/f862b1ba-v5'
destination = base / 'three-arm-output-equality.json'
assert not destination.exists()
bundle_sha = 'eae2ae09ab074c150c426f3a7383286a6d833301fc7bd44ab5aa06be7e17e396'
expected_targets = {'//cmd/cluster-agent:cluster-agent', '//cmd/process-agent:process-agent',
                    '//cmd/trace-agent:trace-agent'}
expected_version = {'commit': 'dev', 'go': 'go1.26.10', 'serialization': 'v5.0.215',
                    'version': '7.86.0-localbuild'}


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


rows = {}
for arm in ('upstream', 'candidate', 'candidate_action_paging_zero'):
    folder = base / (arm + '-capture')
    capture_path = folder / 'capture.json'
    capture = proof.read_json(capture_path)
    assessment_path = folder / 'assessment.json'
    assert sha(assessment_path) == capture['assessment_sha256']
    assessment = proof.read_json(assessment_path)
    assert assessment['status'] == 'REGISTERED_CAPABILITY_PASS' and assessment['returncode'] == 0
    assert assessment['arm'] == arm and assessment['bundle_sha256'] == bundle_sha
    assert set(assessment['executables']) == expected_targets
    oracle = assessment['output_oracle']
    assert oracle['status'] == 'PASS' and oracle['all_executables_unchanged']
    assert oracle['expected_fields'] == expected_version
    assert oracle['producer']['uncached_compile_spawns'] > 0
    artifacts = {}
    for target, artifact in assessment['executables'].items():
        retained = proof.child(folder, artifact['file'])
        assert retained.stat().st_size == artifact['bytes'] and sha(retained) == artifact['sha256']
        assert capture['files'][artifact['file']]['sha256'] == artifact['sha256']
        assert capture['files'][artifact['file']]['bytes'] == artifact['bytes']
        producer = oracle['producer']['targets'][target]
        assert producer['uncached_link_producers'] == 1
        assert producer['output_digest']['hash'] == artifact['sha256']
        assert int(producer['output_digest']['sizeBytes']) == artifact['bytes']
        behavior = oracle['targets'][target]
        assert behavior['status'] == 'PASS' and behavior['returncode'] == 0
        assert behavior['parsed_version'] == expected_version
        assert behavior['binary_sha256'] == artifact['sha256'] and behavior['binary_unchanged']
        artifacts[target] = {'sha256': artifact['sha256'], 'bytes': artifact['bytes']}
    rows[arm] = {'artifacts': artifacts, 'capture': proof.link(capture_path),
                 'capture_sha256': sha(capture_path), 'assessment_sha256': sha(assessment_path)}
all_equal = all(row['artifacts'] == rows['upstream']['artifacts'] for row in rows.values())
record = {'status': 'THREE_ARM_EXACT_OUTPUTS_PASS' if all_equal else 'OUTPUT_MISMATCH',
    'all_equal': all_equal, 'arms': rows, 'bundle_sha256': bundle_sha,
    'validation_revision': 'f862b1ba782f48a734f89d849104ee4006335ae5',
    'version_fields': expected_version, 'recorder_sha256': sha(__file__),
    'scope': 'Three retained executables and their registered version behavior; one cold build per arm.',
    'performance_claim': False, 'qualification': 'M3_HOLD',
    'not_proven': ['Daemon or network functionality', 'Full semantic identity coverage',
        'Current source validation', 'M0-M3 completion', 'CPU, memory or storage economics']}
with destination.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['post_checkpoint_prototypes']['wide_f862_v5_output_equality'] = {
    'status': record['status'], 'record': proof.link(destination), 'record_sha256': sha(destination),
    'qualification': 'M3_HOLD', 'performance_claim': False, 'scope': record['scope']}
assert all(status[name] == value for name, value in protected.items()
           if name != 'post_checkpoint_prototypes')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': record['status'], 'record': str(destination)}))
raise SystemExit(0 if all_equal else 1)
