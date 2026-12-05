"""Record the native identity counterexamples without treating expected failures as passes."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import xml.etree.ElementTree as ET
import update_invocation_status as proof


record_path = proof.EVIDENCE / 'paging185-runfiles-identity-progress.json'
assert not record_path.exists()
manifest = proof.WORK / 'build-snapshots/paging185/candidate-snapshot.json'
verification = proof.EVIDENCE / 'paging185-overlay-verification.json'
checked = proof.read_json(verification)
assert checked['snapshot'] == 'paging185' and not checked['failures']
assert checked['manifest_sha256'] == proof.digest(manifest)
folder = proof.EVIDENCE / 'paging185-observer'
summary_path = folder / 'summary.json'
summary = proof.read_json(summary_path)
assert summary['snapshot'] == folder.name and len(summary['targets']) == 1
target, = summary['targets']
assert target['target'] == 'lib/skywalker/NativeRunfilesIdentityObserverTest'
assert target['status'] == 'FAIL'
assert target['testcases'] == target['failed_testcases'] == target['failure_elements'] == 5
directory = proof.child(folder, target['target'])
for relative, digest in target['files'].items():
    assert proof.digest(proof.child(directory, relative)) == digest
cases = list(ET.parse(directory / 'test.xml').iter('testcase'))
assert len(cases) == len({case.get('name') for case in cases}) == 5
failures = []
for case in cases:
    failure, = case.findall('failure')
    assert not case.findall('error') and not case.findall('skipped')
    assert failure.get('message', '').startswith('IDENTITY GATE:')
    failures.append({'case': case.get('name'), 'diagnostic': failure.get('message')})
record = {
    'status': 'NATIVE_RUNFILES_IDENTITY_GAPS_CONFIRMED',
    'frozen_source': 'paging185', 'source_committed': False,
    'manifest': proof.link(manifest), 'manifest_sha256': proof.digest(manifest),
    'mirror_verification': proof.link(verification),
    'summary': proof.link(summary_path), 'summary_sha256': proof.digest(summary_path),
    'passed': 0, 'failed': 5, 'skipped': 0, 'failures': failures,
    'findings': [
        'All five tests reached their named identity assertion after setup and semantic preconditions.',
        'A decoded page duplicates a tree still held by a native producer or overlapping provider.',
        'Weak ownership of only the envelope or tree cannot preserve surviving native tree or child-array aliases.',
        'Independently decoded pages lose shared-child compact-log reuse, while reconstructed spawn semantics remain equal.',
    ],
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': [
        'These are failing diagnostic tests, excluded from the passing validation target union.',
        'Runfiles codec remains disconnected from action paging.',
        'No claim that repeated compact-log entries violate its schema or change spawn semantics.',
        'No whole-tree reclamation, cross-page identity closure, source commit or packaged promotion.',
    ],
}
with record_path.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['post_checkpoint_prototypes']['runfiles_identity_probe185'] = {
    'status': record['status'], 'record': proof.link(record_path),
    'record_sha256': proof.digest(record_path), 'source_committed': False,
    'frozen_source': 'paging185', 'qualification': 'M3_HOLD', 'performance_claim': False,
}
assert all(status[name] == value for name, value in protected.items()
           if name != 'post_checkpoint_prototypes')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': record['status'], 'record': str(record_path)}))
