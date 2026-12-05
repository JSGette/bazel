"""Record independently verified restoration and compatibility-consumer checkpoints."""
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
totals, skipped_totals = set(), set()
latest_runs = []
for snapshot, key, implemented, limits in [
    ('paging104', 'restored_read_ownership', [
        'Bounded independent read-pin registry admits owner records, encoded identities, readiness uses and issued leases before use; exact failed delegates remain available for retry after caller wrapper loss.',
        'Serialized restore acquisition protects old readers from durable owner deletion/replacement. Resource callbacks run outside registry monitors on one owned dispatcher.',
        'Explicit/weak retirement and graph-close fences preserve late/failed cleanup; native shutdown uses the existing retryable cleanup-pending status. Thirteen registry race/failure cases and115 disk/native integration cases pass.',
    ], [
        'Cold descriptors still use compatibility lifetimes in this snapshot; deterministic ordinary-read release is not yet integrated.',
        'Declared structural credits do not prove total heap accounting, restart recovery or full graph coverage.',
    ]),
    ('paging105', 'compatibility_consumer_read_scopes', [
        'Synchronous graph reads use one independent scope through hydration, close the decoded lease and wait up to30seconds for successful pin retirement.',
        'Walkable graph leases retain their exact decoded lease and scope, start nonblocking retirement on close, and preserve interruption/primary errors when cleanup also fails.',
        'Seven new consumer regressions plus the1837-case Skyframe suite and native action/configured-target paging pass.',
    ], [
        'Registry-backed descriptor integration and dropped-wrapper ownership tests remain separate; fake consumer scopes do not establish those properties.',
        'All growing-state admission and full M0-M3 gates remain incomplete.',
    ]),
]:
    commit, provenance = proof.validate_snapshot(snapshot)
    runs, identities, skips = [], set(), set()
    for label in commit['validation']:
        run, ids, skipped, _ = proof.validate_run(label, commit)
        runs.append(run)
        identities.update(ids)
        skips.update(skipped)
    totals.update(identities)
    skipped_totals.update(skips)
    latest_runs.extend(runs)
    status['post_checkpoint_prototypes'][key] = {
        'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
        'status': 'SCOPED_NATIVE_VALIDATION_PASS', 'provenance': provenance, 'runs': runs,
        'unique_cases': len(identities), 'executed_cases': len(identities-skips), 'skipped_cases': len(skips),
        'implemented': implemented, 'limits': limits, 'performance_claim': False,
    }
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: restored read ownership and scoped compatibility consumers validated; M0-M3 remain partial'
status['source_state'] = ('Source ' + commit['revision'] + ' is immutable paging105 with scoped native proof; full52-target95 validation and M0v4 instrumentation evidence remain separate. Disk descriptor/read-scope integration, graph coverage, memory admission, recovery and workload gates remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in latest_runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(totals),
    latest_incremental_source_executed_cases=len(totals-skipped_totals), latest_incremental_source_skipped_cases=len(skipped_totals))
for failure in [
    'paging101 and102 ran zero tests: ErrorProne rejected a redundant self-assignment, then an unchecked test acquisition future. Narrow corrections are frozen in102/103; original failed logs remain preserved.',
    'paging103 passed119 cases and failed six of eight publication cases at teardown because a new cleanup-pending message did not match the existing close retry contract. The104 production branch uses the existing pending status and an owned-reader test asserts it; all128cases pass without relaxing cleanup assertions.',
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
print(json.dumps({'revision': commit['revision'], 'cases': len(totals), 'skipped': len(skipped_totals), 'milestones_complete': False}))
