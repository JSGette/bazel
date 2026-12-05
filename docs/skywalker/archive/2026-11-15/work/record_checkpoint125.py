"""Record the target-summary retention fix without changing milestone or binary provenance."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

commit, provenance = proof.validate_snapshot('paging125')
runs, ids, skips = [], set(), set()
for label in commit['validation']:
    run, cases, skipped, _ = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
assert len(ids) == 852 and len(skips) == 1
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
             ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
status['post_checkpoint_prototypes']['detached_target_summary_identity125'] = {
    'snapshot': 'paging125', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': 852, 'native_passed_cases': 851, 'native_skipped_cases': 1,
    'implemented': [
        'Target-summary aggregation retains original labels and detached configuration event IDs instead of configured targets and providers.',
        'Four native retention tests collect filegroup, alias and source targets/providers while their publisher remains alive, then verify exact completion/test status, event ordering and duplicate handling.',
        'The existing target-taking factory remains compatible; runtime, build-summary and build-result regressions pass.',
    ],
    'limits': [
        'Per-target maps remain O(N), and other eager native result/test consumers still retain providers. This is one removed retention owner, not bounded final-result storage.',
        'Full native124 validation remains 4047 passed and seven skipped across 73 targets. This checkpoint adds a focused runtime validation; no executable is promoted.',
        'All M0-M3 holds, production disk-factory limitations, memory/recovery gaps and workload gates remain unchanged.',
    ], 'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: native124 full suite passes; subsequent target-summary payload release passes scoped runtime validation; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging125: 851 scoped native cases passed, one skipped. The preceding full paging124 suite passed 4047 cases with seven skipped across 73 targets. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=852,
    latest_incremental_source_executed_cases=851, latest_incremental_source_skipped_cases=1)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'native_passed': 851,
                  'native_skipped': 1, 'milestones_complete': False}))
