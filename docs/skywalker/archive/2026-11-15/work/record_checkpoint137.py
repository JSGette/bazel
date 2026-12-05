"""Record the bounded mutable-generation authority and exact native validation."""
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
commit, provenance = proof.validate_snapshot('paging137')
runs, ids, skips = [], set(), set()
for label in commit['validation']:
    run, cases, skipped, _ = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
assert len(ids) == 195 and not skips
status['post_checkpoint_prototypes']['bounded_mutable_generation_authority137'] = {
    'snapshot': 'paging137', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': 195, 'native_passed_cases': 195, 'native_skipped_cases': 0,
    'implemented': [
        'One store authority owns at most 32 exact mutable generations, with separately admitted scope/escape tokens, 32 pending regular observers and reserved drain/close capacity.',
        'Monotone clears apply to one canonical resident and durable metadata. Failures remain reportable across retry; stale generations cannot mutate replacements.',
        'Pin and authority retirement run on the I/O executor. Ownership counts persist through actual byte refunds; successful close certifies zero retained credits.',
        'Seven native targets pass 195 cases, including 26 registry cases with 128/512/2048 scoped turnover without GC, blocked decode/store/refund paths, canceled observers, rejection/retry and sticky failure reporting.'
    ],
    'limits': [
        'Raw native wrappers used beyond a scope must retain and explicitly close an Escape token. Dropping ownership does not receive GC-based credit refunds.',
        'Byte charges are declared structural budgets, not measured total JVM heap. Store tombstones still grow on disk.',
        'This is a standalone prerequisite. Native configured-target clear observers, materialized publication handoff and production graph/pager factories are not enabled.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: bounded mutable-generation authority passes native validation; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging137: 195 scoped native cases passed. The last full suite at135 passed 5044 cases with eight skipped across 89 targets. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=195,
    latest_incremental_source_executed_cases=195, latest_incremental_source_skipped_cases=0)
failure = 'paging136 registry test Fixture.close shadowed the outer close(registry, executor) helper and failed compilation. The137 test qualifies that helper; all seven selected native targets pass.'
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
print(json.dumps({'revision': commit['revision'], 'scoped_passed': 195, 'milestones_complete': False}))
