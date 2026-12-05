"""Record a focused traversal/lifecycle checkpoint with separate prior workload provenance."""
from copy import deepcopy
import json
import os
import sys
import tempfile
import update_invocation_status as proof

snapshot, = sys.argv[1:]
commit, provenance = proof.validate_snapshot(snapshot)
runs, cases, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, identities, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    cases.update(identities)
    skips.update(skipped)
    targets.update(names)
assert targets == {'skyframe/DiskBackedProcessableGraphTest', 'skyframe/SkyframeTests',
    'lib/skywalker/NativeRunfilesIdentityAdapterTest', 'lib/skywalker/NativeRunfilesMappingIdentityTest',
    'lib/skywalker/NativeRunfilesMetadataIdentityTest', 'lib/skywalker/SkyWalkerRunfilesValuePagerTest',
    'lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest'}
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in ('revision', 'source_tree',
    'deliverable_artifacts', 'latest_tested_checkpoint', 'latest_validation_binary', 'milestones')}
entry = {'status': 'FOCUSED_NATIVE_PASS', 'snapshot': snapshot,
    'source_revision': commit['revision'], 'source_committed': True, 'provenance': provenance,
    'native_runs': runs, 'native_unique_cases': len(cases), 'native_passed_cases': len(cases - skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'implemented': [
        'Explicit DFS frames preserve preorder partition identities and detect gray cycles; postorder reconstruction validates lower objects before tree/rich publication.',
        'Per-operation scalar counters bound examined edges, paths and reconstruction work. Existing shape limits, four concurrent attempts and 65 reconstruction passes remain unchanged.',
        'Terminal disk-graph discard fences further access and retires installed plus unpublished external owners without a reusable clean certificate.',
        'Ordinary clean close/reopen is preserved. Issued readers, failed cleanup and failed physical close retain the same owner and reservations until retry succeeds.',
    ],
    'limits': [
        'This is focused native validation; the full 111-target suite and unchanged 10000-seed campaign belong to parent paging204.',
        'Fresh two-test/seven-output cgo capability and zero action-value rejection belong to the separately pinned paging204 binary.',
        'No larger runfiles shapes, whole-heap bound, disk-backed production selection, memory plateau or M0-M3 completion is claimed.',
    ], 'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False}
status['post_checkpoint_prototypes']['iterative_runfiles_and_terminal_discard'] = entry
status['latest_source_revision'] = commit['revision']
status['source_state'] = (f"Source {commit['revision']} is immutable {snapshot}: "
    f"{len(cases-skips)} native cases passed and {len(skips)} skipped across seven affected targets. "
    'The full 111-target regression and 10000-seed campaign belong to paging204; its separate validation '
    'binary passes the real cgo/runfiles two-test/seven-output oracle with zero rejected action values. '
    'Production graph activation, larger closure, reuse cohorts and M0-M3 qualification remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(cases),
    latest_incremental_source_executed_cases=len(cases-skips), latest_incremental_source_skipped_cases=len(skips))
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'snapshot': snapshot, 'revision': commit['revision'], 'passed': len(cases-skips),
                  'skipped': len(skips), 'targets': len(targets), 'qualification': 'M0_M3_INCOMPLETE'}))
