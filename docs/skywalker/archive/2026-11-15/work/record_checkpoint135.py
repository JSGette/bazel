"""Record the full native regression proof after Java fragment closure."""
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
commit, provenance = proof.validate_snapshot('paging135')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(ids) == 5052 and len(skips) == 8 and len(targets) == 89
status['post_checkpoint_prototypes']['materialized_java_and_full_native135'] = {
    'snapshot': 'paging135', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'implemented': [
        'Exact 27-field JavaConfiguration restoration preserves javac DAG ownership, cached JVM/plugin lists, masked fields, signed ints, NamedLabel and Label-only Optional occurrences.',
        'Strict options v6 adds shared immutable Label lists; common DAG v5 admits a finite Java FragmentKey owner with an exact class tag and shared trimmed BuildOptions.',
        'All 13 default native configuration fragment families now have tested opt-in codecs. Full regression run passes all89 targets:5044 unique cases passed, eight skipped.'
    ],
    'limits': [
        'Full BuildConfigurationValue is not yet restored; raw option snapshots, Starlark metadata and cached event state remain subsequent work.',
        'Only local memo closure is qualified. Native interners, cross-page canonical ownership, all-owned memory, semantic recovery and full graph coverage remain open.',
        'Production disk factories remain disabled. No new executable promotion, speedup claim or M3 workload qualification follows from these tests.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: all13 default fragment families and full89-target native regression pass; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging135:5044 native cases passed, eight skipped across89 targets. The separate35 Python protocol cases remain recorded at114 and were not rerun here. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
for failure in [
    'paging133 root staging omitted the reviewed existing native_analysis_object_codecs fragment_factory dependency;134 adds only that direct dependency. The compile failure ran no tests beyond a cached BuildOptionsTest result.',
    'paging134 Java factory-owner fixture mutated a leaf after FragmentFactory had hashed its trimmed BuildOptions key, causing the expected strict checksum mismatch. The135 test removes only that invalid mutation; real native owner/tokenization/alias checks and other valid snapshot-divergence tests remain, and checksum validation is unchanged.',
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
