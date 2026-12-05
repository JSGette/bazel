"""Publish full native source proof without promoting packaged or milestone gates."""
from copy import deepcopy
import json
import os
import tempfile
from pathlib import Path
import update_invocation_status as proof

commit, provenance = proof.validate_snapshot('paging95')
focused, ids, skips, focused_targets = proof.validate_run('paging95-focused', commit)
regression, other_ids, other_skips, regression_targets = proof.validate_run('paging95-regression', commit)
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected_names = ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')
protected = {key: deepcopy(status[key]) for key in protected_names}
unique, skipped = len(ids | other_ids), len(skips | other_skips)
assert len(focused_targets | regression_targets) == 52
status['post_checkpoint_prototypes']['native_timing_and_owned_backend'] = {
    'snapshot': 'paging95', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FULL_NATIVE_SOURCE_VALIDATION_PASS; instrumentation overhead and M0-M3 remain open',
    'provenance': provenance, 'focused_run': focused, 'regression_run': regression,
    'unique_targets': 52, 'executed_targets': 46, 'verified_cached_targets': 6,
    'unique_cases': unique, 'executed_cases': unique - skipped, 'skipped_cases': skipped,
    'implemented': [
        'Optional native timing records root/dependency demand before DONE lookup, computation attempts, exact requested-key cache decisions, selected shared-action owner, strategy/cache/dispatch and linux-sandbox helper launch.',
        'Fixed64x16KiB slots plus16KiB writer buffer retain encoded primitive identity fields, never action/key objects. Overflow, unsupported identity, malformed text, writer/drain/close failure or incomplete output invalidates evidence; final path publishes only after successful drain and close.',
        'Ten recorder, four native-command, three generic-demand and two shared/aliased-cache regressions validate observation semantics. Trace-off avoids added clocks and identity encoding; context lookup/callback overhead is not yet qualified.',
        'Production evaluator constructor can explicitly own an edge-preserving backend without a temporary heap graph or interner pool. Resource ownership survives testing views, terminal pool cleanup, failed close and interrupted close.',
        'Disk graph metadata retirement is distinct from confirmed physical JDBC close. Old-owner retries perform only physical closure after the metadata terminal step; tests reopen another owner before retry and reject premature clean certification.',
        'Native graph decorators forward persistent version reservations. Nine owned-backend tests cover clean reopen/invalidation, exact owner cleanup and asynchronous external publication retirement.',
    ],
    'limits': [
        'Bazel command factories still select the heap graph; the explicit owned constructor is an integration seam, not CLI disk selection.',
        'A newly identified restored-reference pin cleanup gap remains in the experimental disk backend: failed read-pin release is not yet retained by a bounded retry owner. Its repair is in progress.',
        'Native timing is functionally tested, but packaged linux-sandbox correlation and fresh registered v4 overhead qualification are still required.',
        'JVM nanoTime and external payload monotonic timestamps remain separate clock domains. Helper launch is not payload start; cross-clock timing is unqualified.',
        'Repository fetching/full Go provider and action closure, all growing-state admission, cross-runtime ownership and crash recovery remain open.',
        'Packaged a6fbcd6e artifacts and v3 scoped coarse observer gate remain unchanged; a new95 binary is building separately.',
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE:52 native targets pass with exact action timing and explicit backend ownership; M0-M3 remain partial'
status['source_state'] = (
    'Source ' + commit['revision'] + ' is immutable paging95, validated by52 native targets with '
    + str(unique-skipped) + ' unique executed cases and ' + str(skipped) + ' skips. '
    'Production closure, restored-reference cleanup, total memory admission, recovery and workload gates remain open. Packaged a6fbcd6e and v3 coarse overhead PASS are unchanged.')
status['validation_totals'].update({
    'latest_source_focused_cases': focused['cases'], 'latest_source_broad_cases': regression['cases'],
    'latest_source_unique_junit_cases': unique, 'latest_source_unique_executed_cases': unique-skipped,
    'latest_source_focused_skipped_cases': focused['skipped_cases'],
    'latest_source_broad_skipped_cases': regression['skipped_cases'],
})
status['latest_evidence'].update({
    'latest_source_focused': focused['summary'], 'latest_source_regression': regression['summary'],
    'latest_source_commit': provenance['commit'],
})
status['next_required_implementation'] = [
    'Own and retry restored graph read-pin cleanup with bounded admission before production disk graph selection.',
    'Implement configured-target alias forwarding, strict local provider/action serialization and complete pinned Go/Datadog graph coverage.',
    'Validate packaged native timing and fresh v4 overhead; qualify exact payload endpoints and clock alignment separately.',
    'Prove total growing-state byte admission, pressure/scaling, cross-runtime adoption and semantic crash recovery.',
    'Run required pinned workload/cache/edit/materialization cohorts with complete cost and storage evidence.',
]
for failure in [
    'paging93 failed compilation because a new test directly called a ForOverride pool accessor. No tests executed or stale XML counted; the fixture now uses its package-visible native pool field.',
    'paging94 preserved two native invalidator rejections: test keys for externally mutable inputs were incorrectly declared hermetic. Correct nonhermetic fixture keys pass9/9 in paging95; native invalidator behavior was preserved.',
]:
    if failure not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(failure)
assert all(status[key] == protected[key] for key in protected_names)
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'unique_cases': unique,
                  'executed': unique-skipped, 'skipped': skipped, 'milestones_complete': False}))
