"""Record bounded rejection diagnostics without promoting milestone claims."""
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
commit, provenance = proof.validate_snapshot('paging164')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(ids) == 53 and not skips and len(targets) == 4
binary_path = proof.EVIDENCE / 'paging164-binary.json'
binary = json.loads(binary_path.read_text())
assert binary['revision'] == commit['revision'] and binary['snapshot'] == 'paging164'
status['post_checkpoint_prototypes']['bounded_action_rejection_diagnostics164'] = {
    'snapshot': 'paging164', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FOCUSED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids),
    'native_skipped_cases': 0, 'native_targets': len(targets),
    'implemented': [
        'Unsupported action payloads report bounded class-only diagnostics only with SkyWalker, action paging, and trace enabled.',
        'At most 64 records plus one omission summary; each record has at most eight metadata class samples and 4096 escaped characters.',
        'No graph lookup, hydration, payload formatting, or retained native graph objects. Emission is outside the pager monitor; execution teardown clears ownership.',
        'Six helper cases and real unresolved-symlink integration cover enabled, disabled, and paging-disabled behavior.'
    ],
    'limits': [
        'Diagnostics do not expand supported payload formats or remove synchronous compatibility reads.',
        'This is a focused four-target run. The previous full native suite is paging162 with 5236 passed and eight skipped across 97 targets.',
        'The new validation binary has not yet run the real workload cohorts. Earlier cgo and wide evidence remains tied to f862b1ba.',
        'Native producer admission, cross-page identity, bounded final results, broader native graph closure and M3 cohorts remain open.'
    ], 'performance_claim': False}
status['latest_source_revision'] = commit['revision']
status['latest_validation_binary'] = {
    **binary, 'evidence': proof.link(binary_path), 'evidence_sha256': proof.digest(binary_path)}
status['overall_status'] = 'INCOMPLETE: bounded action diagnostics pass focused native tests; wide finalization retry and native publisher integration in progress; M0-M3 remain partial'
status['source_state'] = (
    f"Source {commit['revision']} is immutable paging164: 53 native cases passed across four targets. "
    'The latest full suite remains paging162 (5236 passed, eight skipped, 97 targets). '
    'The new validation binary is separate from the packaged executable and prior workload/timing provenance. '
    'Native producer admission, graph closure, bounded final results and M3 cohorts remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids), latest_incremental_source_skipped_cases=0)
failure = ('paging163 fixture failures are preserved: one helper mock stubbed the wrong configuration accessor, and two integration fixtures created a directory where a regular genrule output was required. Paging164 fixes those fixtures, uses real unresolved-symlink actions, and passes all four focused targets; production diagnostics are unchanged.')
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
print(json.dumps({'revision': commit['revision'], 'native_passed': len(ids),
    'targets': len(targets), 'milestones_complete': False}))
