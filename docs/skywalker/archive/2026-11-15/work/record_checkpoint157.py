"""Record exact mutable read ownership and its full native regression proof."""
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
commit, provenance = proof.validate_snapshot('paging157')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(ids) == 5153 and len(skips) == 8 and len(targets) == 97
status['post_checkpoint_prototypes']['mutable_value_read_scopes157'] = {
    'snapshot': 'paging157', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'implemented': [
        'Pure descriptors open separately admitted Skyframe read scopes over an exact shared mutable generation. Issued leases preserve canonical wrappers until the final consumer releases them.',
        'The bridge rejects borrowed and legacy synchronous raw-value reads. Cancellation and interruption preserve shared hydration and retain unfinished cleanup ownership.',
        'Ordinary external-restoration fences now include abandoned restore/readiness work while excluding live consumers and in-flight lease handoffs. Teardown still waits for every lease.',
        'Six bridge cases cover canonical sharing, blocked decode, interruption, mutation repair, 32-reader explicit turnover and original-wrapper handoff. Two additional native cases prove provider ownership and cold restoration after durable clearing.',
        'All 97 native targets pass: 5145 unique cases passed and eight skipped. The full156 run executed 71 targets; final157 changes reran the two dependent targets and reused 95 valid action-cache results.'
    ],
    'limits': [
        'A read-scope close retires its logical registry pin. The separately owned registry fence still covers physical store-pin release, shared payload debt and sticky I/O failures.',
        'Production graph/pager factories remain disabled. Initial producer admission, cross-page alias ownership and reads racing final cell retirement remain integration work.',
        'Budgets cover declared structural ownership, not measured all-owned heap. Final result collections still grow with target count.',
        'No executable promotion, speedup, broad graph closure or M0-M3 qualification follows from these tests.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: exact mutable read scopes pass full 97-target regression; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging157: 5145 native cases passed, eight skipped across 97 targets. Packaged executable and native95 timing-study provenance remain unchanged. Native producer admission, retirement races, cross-page identity, bounded final results, broader graph closure and M3 benchmarks remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
for failure in [
    'paging153 required an explicit local for the internally owned acquisition future; paging154 referenced a package-private store test counter from another package. Both compile-failure logs are preserved.',
    'paging155 exposed an ordinary cleanup fence omitting an interrupted read while its backend readiness callback remained active. The failed six-case evidence is preserved;156 adds the missing owned-work fence and157 rejects unsafe raw synchronous mutable reads.'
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
