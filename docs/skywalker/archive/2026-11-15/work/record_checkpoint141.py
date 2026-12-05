"""Record complete finite configuration snapshots and the full native regression proof."""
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
commit, provenance = proof.validate_snapshot('paging141')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(ids) == 5112 and len(skips) == 8 and len(targets) == 94
status['post_checkpoint_prototypes']['materialized_configuration_and_full_native141'] = {
    'snapshot': 'paging141', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'implemented': [
        'Exact BuildConfigurationValue restores 18 materialized fields and both nullable lazy event caches without re-deriving state from options or reinterning fragments.',
        'Recorded BuildOptionDetails and all five native Starlark build-setting types share one finite admitted memo with current options, cached defaults, scope metadata and custom execution defaults.',
        'Strict options v7 preserves finite raw collection mutability, shared versus equal-distinct occurrences, boxed values and exposed mapping paths through an operation-local resource cleared on success and failure.',
        'All 94 native targets pass: 5104 unique cases passed and eight skipped. The new snapshot suites contribute 34 cases, including actual native configurations and fresh readers after original values collect.'
    ],
    'limits': [
        'Warm explicit PlatformMappingKey interning that substitutes a distinct decoded path fails closed. DEFAULT has its exact native path constant; cold explicit keys have a preservation test.',
        'Fixed-size array-list views and converter-produced unmodifiable maps preserve exposed wrapper behavior and occurrences; independently escaped hidden backing arrays/delegates are unsupported.',
        'Structural reservations are declared budgets, not measured total heap. Cross-page canonical ownership, native mutable publication, full semantic recovery and graph coverage remain open.',
        'Production disk factories remain disabled. No executable promotion, speedup or M0-M3 milestone completion is claimed.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: complete finite native configuration snapshots pass all94-target regression; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging141: 5104 native cases passed, eight skipped across 94 targets. The separate35 Python protocol cases retain their114 provenance and were not rerun. Packaged executable and native95 timing-study provenance are unchanged. Native mutable ownership, broader graph coverage, all-owned memory and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
for failure in [
    'paging138 RawOptionValueStateTest generated boxed-option setters triggered BoxedPrimitiveEquality. The139 target scopes a suppression to this intentional identity fixture, without changing production processors.',
    'paging139 RawOptionValueStateTest had unspecified converters for boxed option types and its8 cases failed setup; a BCV fixture also omitted ImmutableSet import. The140 fixture fixes preserve production schema checks; raw failure XML is retained.',
    'paging140 actual configuration/detail cases revealed native TestConfiguration Collections.singletonList values outside the finite raw list kinds. The141 codec adds singleton/empty kinds with cardinality checks and an alias/mutability regression; all full-suite cases pass.'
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
