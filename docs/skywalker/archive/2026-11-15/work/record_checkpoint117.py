"""Record validated native target clearing and environment codecs without promoting gates."""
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
specs = [
    ('paging116', 'native_target_clear_identity116', 103, 1,
     ['Native cache discard identifies top-level targets using the complete returned configured-target key, preserving target data after paging creates a distinct Java instance.',
      'The native fixture evicts and restores a target through trimming aliases while the build event bus remains active; included top-level targets retain their target data and excluded targets clear it.'],
     ['This fixes top-level membership only. It does not persist mutable clear state or prove release of the original target/provider closure.',
      'The 101 regression entries (100 passed, one skipped) ran on production-identical paging115 source; paging116 changes only the event-lifecycle fixture.']),
    ('paging117', 'native_action_environment_codec117', 384, 0,
     ['Explicit typed ActionEnvironment codecs preserve native empty, simple, and compound environment layers and their shared versus distinct local memo identities.',
      'Exact native factories avoid flattening, client-environment reads, and global environment interning; actual layer depth and declared allocation limits reject unsupported or oversized records.'],
     ['This codec is opt-in and remains a prerequisite to full BuildConfigurationValue serialization, whose fragment and cross-field identity closure is still incomplete.',
      'Declared allocation reservations are not total JVM heap accounting or a performance qualification.']),
]
for snapshot, key, expected, expected_skips, implemented, limits in specs:
    commit, provenance = proof.validate_snapshot(snapshot)
    runs, ids, skips = [], set(), set()
    for label in commit['validation']:
        run, cases, skipped, _ = proof.validate_run(label, commit)
        runs.append(run)
        ids.update(cases)
        skips.update(skipped)
    assert len(ids) == expected and len(skips) == expected_skips
    status['post_checkpoint_prototypes'][key] = {
        'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
        'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
        'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
        'native_skipped_cases': len(skips), 'implemented': implemented, 'limits': limits,
        'performance_claim': False,
    }
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: full native114 suite and subsequent target-identity/environment codec regressions pass; M0-M3 remain partial'
status['source_state'] = ('Source ' + commit['revision'] + ' is immutable paging117, with 384 scoped native cases passing. The preceding paging116 target-identity fix has 102 passing cases and one skipped, and the full paging114 suite remains 3528 passed/7 skipped plus 35 separate Python protocol cases. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips))
failure = 'paging115 target-clear fixture attempted cache discard after command teardown and failed because the event bus was detached. The116 fixture performs the same production assertions inside BuildCompleteEvent and passes; the original failure remains captured.'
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
print(json.dumps({'revision': commit['revision'], 'scoped_cases': len(ids), 'milestones_complete': False}))
