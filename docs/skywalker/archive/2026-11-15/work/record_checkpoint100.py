"""Verify and record bounded codec admission and consumer read scopes without gate promotion."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

commit, provenance = proof.validate_snapshot('paging100')
runs, identities, skips = [], set(), set()
for label in commit['validation']:
    run, ids, skipped, _ = proof.validate_run(label, commit)
    runs.append(run)
    identities.update(ids)
    skips.update(skipped)
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
             ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
status['post_checkpoint_prototypes']['bounded_codec_and_consumer_scopes'] = {
    'snapshot': 'paging100', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_VALIDATION_PASS', 'provenance': provenance, 'runs': runs,
    'unique_cases': len(identities), 'executed_cases': len(identities-skips), 'skipped_cases': len(skips),
    'validation_scope': '333 serialization cases on98,29 typed-reference/native paging cases on99,1830 Skyframe cases on100;10 focused serialization cases are also present in the333 suite.',
    'implemented': [
        'Opt-in local codec admission bounds objects, memo entries, depth, collection cardinality and declared allocation before admitted codec work. Bounded contexts reject fresh forks and malformed memo references.',
        'Independent consumer read-scope API owns hydration before a decoded lease exists, survives native dependency restarts, and retains late/failed cleanup through evaluator retirement.',
        'Configured-target aliases and tree projections forward read-scope ownership; tree lease closure retains its exact retry delegate on failure.',
        'After worker quiescence, normal evaluator exit awaits aggregate scope cleanup with one deadline; interruption and cleanup failures preserve backend work and primary failures.',
    ],
    'limits': [
        'Disk reference descriptors and legacy synchronous/Walkable consumers do not adopt scopes in this snapshot.',
        'Only audited codec bodies can enforce their internal allocation reservations; this is not whole-JVM heap accounting.',
        'Full graph coverage, all growing-state admission, restart recovery and pinned M3 workload gates remain open.',
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: bounded codec admission and evaluator read scopes validated; M0-M3 remain partial'
status['source_state'] = ('Source ' + commit['revision'] + ' is immutable paging100 with scoped native proof; full52-target95 validation and M0v4 instrumentation study remain separate. Production graph coverage, memory admission, recovery and workload gates remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities-skips), latest_incremental_source_skipped_cases=len(skips))
failure = 'paging99 scope regression fixture timed out because native DONE-root progress and result delivery create independent readers. The100 fixture accounts for both while keeping one cleanup pending to prove the aggregate fence; production source is unchanged and the1830-case suite passes.'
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
print(json.dumps({'revision': commit['revision'], 'cases': len(identities), 'skipped': len(skips), 'milestones_complete': False}))
