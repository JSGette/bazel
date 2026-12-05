"""Refresh stale milestone evidence notes while keeping every acceptance gate open."""
from copy import deepcopy
import json
import os
import tempfile
import update_invocation_status as proof

before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
prototypes = status['post_checkpoint_prototypes']
cgo = prototypes['finite_runfiles_cgo_capability']
reuse = prototypes['normalizer_resident_restart_reuse']
graph = prototypes['command_owned_disk_graph_activation']
assert cgo['status'] == 'FINITE_RUNFILES_CGO_CAPABILITY_PASS'
assert reuse['status'] == 'FINITE_REUSE_MATRIX_PASS' and reuse['passed_cases'] == reuse['required_cases'] == 12
assert graph['status'] == 'FINITE_COMMAND_DISK_GRAPH_NATIVE_PASS' and graph['native_targets'] == 114
for field in ('assessment', 'capture'):
    path = (proof.STATUS.parent / cgo[field]).resolve()
    assert proof.digest(path) == cgo[field + '_sha256']
assert cgo['pager_snapshot']['unsupportedValues'] == 0
status['milestones']['M1']['missing'] = [
    'Reclaimable, disk-authoritative native state and bounded active ownership. The opt-in command '
    'backend is selected and tested, but its opaque registry retains strong native pins until command end.'
    if item == 'Production disk-authoritative native graph metadata and bounded active-node registry'
    else item for item in status['milestones']['M1']['missing']]
status['milestones']['M3']['missing'] = [
    '100% persisted native identity/observation coverage for the declared closure. The paging204 '
    'two-test cgo capability run has zero rejected action values; wider runfiles/provider shapes remain open.'
    if item.startswith('100% native persistent identity/observation coverage; latest forced Go run')
    else 'Complete asynchronous restoration coverage across the declared native corpus. Historical '
         'action-only inventory observations remain scoped to their original binaries and workloads.'
    if item.startswith('52 cold compatibility-path observations remain') else item
    for item in status['milestones']['M3']['missing']]
note = ('Paging204 binary passes all twelve resident-no-op/restart action-cache reuse capability cells '
        'across three arms and minimal/toplevel output modes, with exact output and daemon evidence. '
        'Source/shared edits, newcomer attachment, full output closure and performance remain separate gates.')
if note not in status['milestones']['M3']['passed']:
    status['milestones']['M3']['passed'].append(note)
assert all(status[name] == value for name, value in protected.items() if name != 'milestones')
assert {name: row['status'] for name, row in status['milestones'].items()} == {
    name: row['status'] for name, row in protected['milestones'].items()}
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': 'CURRENT_EVIDENCE_NOTES_REFRESHED', 'milestone_statuses_changed': False}))
