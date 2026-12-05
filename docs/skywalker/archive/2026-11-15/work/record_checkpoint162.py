"""Record completed-result continuations after committed full native verification."""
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
commit, provenance = proof.validate_snapshot('paging162')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
prior, _ = proof.validate_snapshot('paging157')
prior_ids = set()
for label in prior['validation']:
    _, cases, _, _ = proof.validate_run(label, prior)
    prior_ids.update(cases)
assert prior_ids <= ids and len(ids) >= len(prior_ids) + 84
assert len(skips) == 8 and len(targets) == 97
status['post_checkpoint_prototypes']['completed_result_continuations162'] = {
    'snapshot': 'paging162', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FULL_NATIVE_REGRESSION_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'implemented': [
        'A successfully computed cold reference waits in one generation-owned continuation instead of rerunning its SkyFunction producer.',
        'Finished environments preserve semantic dependency registration, events and version state; typed result acquisition uses the existing read scope without reopening compute.',
        'Ordinary and prepared reference commits both validate the rewind epoch and DONE dependencies. A stale completed result resets for semantic recomputation without publishing stale events.',
        'Graph preparation returning the exact original reference reuses its owned lease, including scoped mutable references that reject borrowed acquisition.',
        'Readiness cancellation preserves physical cleanup ownership and sticky callback failures; old-generation wakes cannot signal a replacement owner.',
        'Eight new test methods yield 84 parameterized cases; 12 existing warm/cold observer cases now require one producer call. Missing/corrupt/cancelled backing, interruption, real same-version rewind, compute-state eviction and wake races are covered.'
    ],
    'limits': [
        'Continuation ownership is finite per active generation, not a proof of admission for all native heap allocations.',
        'Initial configured-target producer admission and durable publication, production graph activation, cross-page aliases and bounded final result collections remain open.',
        'The f862b1ba real-test validation binary predates this source change; its workload evidence remains tied to that exact binary.',
        'Fresh cgo/runfiles capability passed; wide v3 failures are preserved and a corrected v4 registration is separate. No M0-M3 qualification or executable promotion follows from this native suite.'
    ], 'performance_claim': False}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: cold completed results resume without producer reevaluation; full native regression passes; M0-M3 remain partial'
status['source_state'] = (
    f"Source {commit['revision']} is immutable paging162: {len(ids-skips)} native cases passed, "
    f"{len(skips)} skipped across {len(targets)} targets. Packaged executable, f862b1ba real-workload "
    'binary and native95 timing-study provenance remain unchanged. Native producer admission, '
    'cross-page identity, bounded final results, broader graph closure and M3 cohorts remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
failure = ('paging161 compiled and passed five native integration targets; its new cancellation test failed in six parameterizations because it expected a direct cause instead of the existing nested cleanup aggregate. The failed XML/log are preserved.162 changes only the assertion to verify exact root-cause identity; production cleanup is unchanged.')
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
