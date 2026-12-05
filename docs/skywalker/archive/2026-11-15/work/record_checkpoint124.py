"""Record full native validation after filegroup, BuildDriver and scalar fragment changes."""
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
filegroup, filegroup_provenance = proof.validate_snapshot('paging120')
filegroup_runs, filegroup_ids = [], set()
for label in filegroup['validation']:
    run, cases, skipped, _ = proof.validate_run(label, filegroup)
    assert not skipped
    filegroup_runs.append(run)
    filegroup_ids.update(cases)
assert len(filegroup_ids) == 202
status['post_checkpoint_prototypes']['native_filegroup_envelope120'] = {
    'snapshot': 'paging120', 'source_revision': filegroup['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': filegroup_provenance,
    'native_runs': filegroup_runs, 'native_unique_cases': 202, 'native_skipped_cases': 0,
    'implemented': [
        'A finite runtime-bound filegroup envelope preserves complete supported native target/provider fields, nullable package metadata, artifacts and NestedSet arrays in one local memo.',
        'Runfiles cached DAG sharing, native empty provider constants and the canonical empty SupportedEnvironmentsProvider survive exact restoration. Nonempty environment constraints and unsupported provider/action shapes reject explicitly.',
        'Typed NestedSet leaf summaries validate provider element types without flattening or rescanning the shared DAG.',
    ],
    'limits': [
        'This opt-in codec does not enable production configured-target paging. Caller payload authentication and source quiescence remain required.',
        'Mutable clear state, cross-page ownership, actions and broad native/Starlark providers remain integration gates; declared reservations are not total JVM heap accounting.',
    ], 'performance_claim': False,
}
commit, provenance = proof.validate_snapshot('paging124')
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    assert run['evidence_kind'] == 'bazel_junit'
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(targets) == 73 and len(skips) == 7 and len(ids) > 3535
status['post_checkpoint_prototypes']['native_driver_lifetimes_and_fragments124'] = {
    'snapshot': 'paging124', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FULL_DECLARED_NATIVE_SUITE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_targets': len(targets), 'native_unique_cases': len(ids),
    'native_passed_cases': len(ids-skips), 'native_skipped_cases': len(skips),
    'native_command_log': '../work/results/skywalker-paging/paging124-all-native.log',
    'implemented': [
        'Completed configured-target BuildDriver values capture the exact retained dependency reference and canonical key; worker completion events read the key without hydration.',
        'Coordinator result and exclusive-test reads own deterministic read scopes. Borrowed getters remain compatible and reject retained reads explicitly.',
        'A native trimmed-alias fixture collects the original configured-target value wrapper while the completed BuildDriver remains alive, then restores without native reevaluation.',
        'Four exact materialized native fragment codecs preserve fieldless StrictActionEnv/ConfigFeatureFlag, scalar BazelAndroid, and all seven Objc fields, including the raw entitlement flag hidden by OPT behavior.',
    ],
    'limits': [
        'BuildResultListener and eager native result sets still retain configured targets/provider closures. The native wrapper GC proof is not release of the complete provider graph.',
        'The four-fragment codec is an opt-in prerequisite, not a complete BuildConfigurationValue codec; the other fragment families and shared options ownership remain open.',
        'Production disk factories remain disabled. Full graph codec coverage, durable mutable clear state, bounded progress/result catalogs, all-owned memory and recovery remain open.',
        'The original M0 endpoint/accounting holds and M3 wide Go/Datadog/cache-mode gates are unchanged. Packaged executable and native95 observer study provenance are unchanged.',
    ], 'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: expanded 73-target native suite passes for filegroup storage, completed-target lifetimes and initial fragment codecs; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging124: {len(ids-skips)} native cases passed, {len(skips)} skipped across {len(targets)} targets. The separate 35 Python protocol cases remain recorded at paging114; they were not rerun here. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
for failure in [
    'paging118 ran zero tests because the envelope read(byte[]) method shadowed its imported typed read helper. The119 source fix qualifies every helper call.',
    'paging119 rejected real native filegroups containing the previously omitted canonical empty environment provider. The120 v2 schema preserves exactly that provider, tests its absence and rejects populated constraints; all eight native envelope tests pass.',
    'paging121 BuildDriver unit initialization used an invalid final/exec-platform key with null configuration. The122 fixture supplies a native configuration key without reducing the key coverage.',
    'paging122 exclusive-result GC proof retained Mockito-created values through mocking framework bookkeeping. The124 fixture uses lightweight proxy values and preserves both original-value and original-target collection assertions; the separate native configured-target GC fixture also passes.',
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
