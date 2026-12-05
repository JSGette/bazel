"""Record full native114 validation and separate Python proof without milestone promotion."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

commit, provenance = proof.validate_snapshot('paging114')
runs, ids, skips, targets, python_runs = [], set(), set(), set(), []
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    if run['evidence_kind'] == 'python_unittest':
        python_runs.append(run)
    else:
        runs.append(run)
        ids.update(cases)
        skips.update(skipped)
        targets.update(names)
assert (len(targets), len(ids), len(skips)) == (64, 3535, 7)
assert sum(run['cases'] for run in python_runs) == 35
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
             ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
status['post_checkpoint_prototypes']['native_graph_codecs_and_read_scopes114'] = {
    'snapshot': 'paging114', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FULL_DECLARED_NATIVE_SUITE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_targets': 64, 'executed_targets': 58, 'cached_targets': 6,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips), 'native_skipped_cases': len(skips),
    'python_protocol_runs': python_runs, 'python_protocol_cases': 35,
    'native_command_log': '../work/results/skywalker-paging/paging114-all-native.log',
    'native_validation_elapsed_seconds': 348.594,
    'implemented': [
        'Cold disk descriptors carry no reader owner. Exact per-consumer scopes serialize independent pin acquisition before durable deletion/replacement and retire without GC; stale descriptor reads fail explicitly.',
        'Native1024-read cohort keeps at most two live scopes;128 evaluator DONE-root rereads do not recompute. Dropped failed lease wrappers retain exact cleanup ownership; successful retry cannot erase an unreported asynchronous cleanup failure.',
        'Strict runtime-bound full BuildOptions v2 codec uses finite native field schemas and typed Starlark values. Identity-sensitive forced test-sharding objects use the same local memo across configurations, preserving native OptionsDiff shared-versus-distinct semantics.',
        'Explicit analysis object codecs preserve within-operation artifact/NestedSet/backing-array sharing, native metadata and full configured keys; malformed bottom-up backreferences cannot evade actual DAG depth/arity admission.',
        'V4 timing/protocol sources and35 pure protocol tests are committed. The separate52-invocation native95-binary observer qualification remains unchanged.',
    ],
    'limits': [
        'Production factories still do not select the experimental disk graph; scope admission still performs synchronous SQLite metadata validation.',
        'Declared codec/registry reservations are not total JVM/control-state memory accounting. Native interners, progress ledgers, retained BuildDriver/results, and cross-page object identity remain open.',
        'The strict object codec layer is not yet a complete configured-target/provider/action envelope; mutable clear-state, exact full BuildConfigurationValue/fragments, and broad graph families remain open.',
        'Restart adoption/recovery, larger memory/fault cohorts, complete M0 endpoint/accounting qualification, and pinned Go/cgo/Datadog M3 workload gates remain open.',
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE:64-target native suite passes for deterministic disk read scopes and typed analysis codecs; M0-M3 remain partial'
status['source_state'] = ('Source ' + commit['revision'] + ' is immutable paging114:3528 native cases passed,7 skipped;35 separate Python protocol cases passed. Packaged executable and native95 timing-study provenance are unchanged. Full production graph coverage, all-owned memory, recovery and M3 workload gates remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=64, latest_separate_python_protocol_cases=35)
for failure in [
    'paging106 native options tests rejected an unimplemented real TestShardingStrategy schema. Typed native variants and behavior/malformed-record tests were added; no schema cohort was narrowed.',
    'paging108 ran zero tests because a fixture option needed HIDDEN metadata and its class list needed an explicit FragmentOptions generic type;110 test-only correction preserved production source.',
    'paging110 rejected a test string that violated Bazel internal Latin-1 string representation. The111 fixture uses native Unicode/internal conversion and proves exact non-ASCII round-trip without changing native checksums.',
    'Read-only review of the initial strict options implementation found observable forced-strategy alias loss across distinct configurations. The114 v2 local memo codec preserves native OptionsDiff and identity relationships; v1 is rejected explicitly.',
    'paging112 ran zero tests due to missing direct LabelValidator/PackageGroupContents BUILD dependencies. The113 dependency-only correction passed12 DAG and69 NestedSet cases; full114 validation includes both.',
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
print(json.dumps({'revision': commit['revision'], 'native_passed': len(ids-skips), 'native_skipped': len(skips),
                  'python_cases': 35, 'milestones_complete': False}))
