"""Record asynchronous late-read admission through exact cell retirement."""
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
commit, provenance = proof.validate_snapshot('paging158')
run, ids, skips, targets = proof.validate_run('paging158-focused', commit)
assert len(ids) == 111 and not skips and len(targets) == 9
status['post_checkpoint_prototypes']['mutable_retirement_admission158'] = {
    'snapshot': 'paging158', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': [run],
    'native_unique_cases': 111, 'native_passed_cases': 111, 'native_skipped_cases': 0,
    'native_targets': 9,
    'implemented': [
        'A typed transient retirement refusal exposes an exact-generation notification, distinct from semantic validity and other admission failures.',
        'At most 32 charged retirement observers coexist with at most 32 payload-readiness observers; cancellation keeps credit until source detachment and failures remain visible after physical retry.',
        'Each admitted read uses one retry state machine and a serialized continuation trampoline, avoiding a growing chain of retry futures or worker waits.',
        'Nine native targets pass 111 cases. New checks cover 32 simultaneous late readers sharing one newly restored canonical value, canceled readiness, close while admission is pending, 128 sequential reads without global drains/forced GC, bounded observers, and progress independent of unrelated hydration.'
    ],
    'limits': [
        'The notification does not reserve capacity or conceal other admission failures. General admission-pressure scheduling remains separate.',
        'Production graph/pager factories, initial producer admission, cross-page identity and bounded final result storage remain open.',
        'Declared structural budgets are not measured all-owned heap. Complete graph closure and M0-M3 workload qualification remain incomplete.',
        'Last full suite at157 passed 5145 cases with eight skipped across 97 targets. Packaged executable and M0 timing-study provenance remain unchanged.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: mutable late-read admission passes scoped native tests; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging158: 111 scoped native cases passed across nine targets. Last full suite at157 passed 5145 cases with eight skipped across 97 targets. Packaged executable and native95 timing-study provenance remain unchanged. Production producer integration, cross-page identity, bounded final results, complete graph closure and M3 benchmarks remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary']]
status['validation_totals'].update(latest_incremental_source_unique_cases=111,
    latest_incremental_source_executed_cases=111, latest_incremental_source_skipped_cases=0)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'scoped_passed': 111, 'milestones_complete': False}))
