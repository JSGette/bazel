"""Record exact-generation native clear hooks and their full regression proof."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
             ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
commit, provenance = proof.validate_snapshot('paging144')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(ids) == 5120 and len(skips) == 8 and len(targets) == 95
status['post_checkpoint_prototypes']['native_mutation_hooks_and_full_native144'] = {
    'snapshot': 'paging144', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'implemented': [
        'A bounded mutable-generation cell is the native clear/read capability. Binding precedes decoded wrapper readability; raw clears coalesce without per-call futures or observers.',
        'Capability-checked physical clearing preserves monotone packages/all state and native action lists. Getter and clear callbacks reject a held native monitor before acquiring the cell.',
        'Seven actual native/SQLite integration cases cover 10000 coalesced clears, failed durable and physical mutation with retry, stale-wrapper rejection, same-generation restoration, lock interleaving and explicit transitive provider Escape debt.',
        'The full95-target suite passes5112 unique cases with eight skipped; the registry suite has27 cases including failed prepublication binding and same-capability retry.'
    ],
    'limits': [
        'Hooks bind fresh private decodes only. Initial producer publication and canonical ownership of original wrappers remain separate work.',
        'Raw inner targets/providers and native consumers require explicit lifetime ownership. The hook alone cannot discover escapes or account for their memory.',
        'Declared structural admission is not measured whole-heap accounting. Production factories remain disabled, and full graph coverage, recovery and M3 workloads are unqualified.',
        'No new executable promotion, speedup or milestone completion is claimed.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: native mutable clear hooks pass full95-target regression; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging144: 5112 native cases passed, eight skipped across95 targets. Separate35 Python protocol cases retain114 provenance and were not rerun. Packaged executable and native95 timing-study provenance remain unchanged. Original publication, complete native lifetime ownership, broader graph closure and M3 benchmark gates are open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
for failure in [
    'paging142 native-mutation fixtures omitted the executor mode that retains transitive packages. The143 fixture enables external repositories as the native transitive-package tests do; all seven previous failures are preserved.',
    'paging143 unbound-action fixture requested fresh analysis after its preparation helper reset evaluator precomputed values. The144 fixture creates source files without resetting analysis; its other six mutation tests already passed and now all seven pass.'
]:
    if failure not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(failure)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'native_passed': len(ids-skips),
    'native_skipped': len(skips), 'targets': len(targets), 'milestones_complete': False}))
