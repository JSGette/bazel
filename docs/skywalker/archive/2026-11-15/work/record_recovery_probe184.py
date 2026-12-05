"""Preserve the integrated rewind counterexample and passing scoped native evidence."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import xml.etree.ElementTree as ET
import update_invocation_status as proof

record_path = proof.EVIDENCE / 'paging184-recovery-progress.json'
assert not record_path.exists()
manifest = proof.WORK / 'build-snapshots/paging184/candidate-snapshot.json'
verification = proof.EVIDENCE / 'paging184-overlay-verification.json'
checked = proof.read_json(verification)
assert checked['snapshot'] == 'paging184' and not checked['failures']
assert checked['manifest_sha256'] == proof.digest(manifest)
runs = []
for label, expected in (
    ('paging183-focused', (44, 0, 0)),
    ('paging183-failure', (0, 3, 0)),
    ('paging184-recovery', (2, 1, 0)),
    ('paging184-upstream-rewinding', (416, 0, 24)),
):
    folder = proof.EVIDENCE / label
    summary_path = folder / 'summary.json'
    summary = proof.read_json(summary_path)
    assert summary['snapshot'] == label
    cases, seen = [], set()
    for target in summary['targets']:
        directory = proof.child(folder, target['target'])
        for relative, digest in target['files'].items():
            artifact = proof.child(directory, relative)
            assert proof.digest(artifact) == digest
            if artifact.name == 'test.xml':
                for case in ET.parse(artifact).iter('testcase'):
                    identity = (case.get('classname'), case.get('name'))
                    assert all(identity) and identity not in seen
                    seen.add(identity)
                    cases.append(case)
    failed = sum(bool(list(case.iter('failure')) or list(case.iter('error'))) for case in cases)
    skipped = sum(bool(list(case.iter('skipped'))) for case in cases)
    passed = len(cases) - failed - skipped
    assert (passed, failed, skipped) == expected
    runs.append({'label': label, 'summary': proof.link(summary_path),
        'summary_sha256': proof.digest(summary_path), 'passed': passed, 'failed': failed,
        'skipped': skipped, 'scope': 'Counts apply only to this frozen native run.'})
record = {
    'status': 'INTEGRATED_REWIND_GAP_CONFIRMED', 'source_committed': False,
    'frozen_source': 'paging184', 'manifest': proof.link(manifest),
    'manifest_sha256': proof.digest(manifest), 'mirror_verification': proof.link(verification),
    'parent_committed_revision': 'fff4f8234a97e07553202673d48d8f63c8bd4344',
    'runs': runs,
    'findings': [
        'Frozen183: 15 action-state, 15 standalone runfiles codec and 14 action-paging cases pass.',
        'Frozen183 new recovery fixture failed analysis because run_shell lacks unused_inputs_list.',
        'Frozen184 uses supported run plus a generated executable; actual cold indirect hydration and failed-read cleanup pass.',
        'Successful execution-loss recovery reaches the existing invocation-controller Reset/rewind prohibition and fails explicitly.',
        'All 18 upstream RewindingTest shards pass: 416 passed and 24 skipped, with SkyWalker controller behavior excluded.',
    ],
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': ['No integrated rewind support claim', 'Runfiles codec remains disconnected from paging',
               'Cross-page runfiles identity is unresolved', 'No source commit or packaged promotion'],
}
with record_path.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['post_checkpoint_prototypes']['async_input_recovery_probe184'] = {
    'status': record['status'], 'record': proof.link(record_path),
    'record_sha256': proof.digest(record_path), 'source_committed': False,
    'frozen_source': 'paging184', 'qualification': 'M3_HOLD', 'performance_claim': False}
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
