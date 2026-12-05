"""Record owned final target/configuration handoff and the full native regression proof."""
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
commit, provenance = proof.validate_snapshot('paging149')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(ids) == 5135 and len(skips) == 8 and len(targets) == 95
status['post_checkpoint_prototypes']['owned_final_result_handoff149'] = {
    'snapshot': 'paging149', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'implemented': [
        'Interruptible reference acquisition transfers the exact decoded lease and independent read scope; WalkableGraph uses the same acquisition implementation.',
        'SkyWalker final configured targets/providers and configuration values retain their leases through final command observers. The driver uses its exact reference rather than looking up a possibly newer generation.',
        'Handoffs execute graph/lease callbacks outside the owner monitor, retain raced acquisitions before rejecting publication, and preserve interruption and retryable cleanup failures.',
        'Native integration proves eviction is refused during BuildComplete and readers are released after command completion. A separate post-command discard check preserves canonical alias classification.',
        'The full 95-target native suite passes 5127 unique cases with eight skipped.'
    ],
    'limits': [
        'Final result collections and their lease list remain eager and grow with target count; this change establishes ownership, not bounded result residency.',
        'Production configured-target pager integration, cross-page provider identity, broader graph closure, all-owned memory accounting and M3 benchmark gates remain open.',
        'Extensions retaining raw aliases beyond command completion remain outside this lifecycle contract.',
        'No new executable promotion, speedup or milestone completion is claimed.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: owned final target/configuration handoff passes full 95-target regression; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging149: 5127 native cases passed, eight skipped across 95 targets. Separate 35 Python protocol cases retain114 provenance and were not rerun. Packaged executable and native95 timing-study provenance remain unchanged. Bounded final results, native producer integration, broader graph closure and M3 benchmark gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
for failure in [
    'paging147 discard fixture attempted eviction during BuildComplete after result ownership was extended through command completion. The148 fixture instead asserts active pinning during that event and exercises restored discard after command retirement.',
    'paging148 post-command discard fixture encountered the intentionally detached event bus. The149 isolated discard check installs its own event bus and restores the prior bus afterward; production lifecycle behavior is unchanged.'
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
