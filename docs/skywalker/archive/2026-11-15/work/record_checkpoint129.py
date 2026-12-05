"""Record durable clear-state storage and shared configuration codec validation."""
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
    ('paging126', 'durable_mutable_generation_state126', 222,
     ['Schema v4 atomically binds mutable payload bytes, candidate marker, exact reserved generation identity and monotone NONE/PACKAGES/ALL metadata.',
      'Ambiguous publication retries preserve intervening clears. Exact retirement preserves pins/owners; durable tombstones prevent delayed operations from rebinding identical replacement bytes.',
      '41 store cases include seven real process-halt cutpoints, malformed/missing metadata, admission, old-schema rejection and ordinary API bypass guards; seven surrounding graph/pager targets also pass.'],
     ['This is storage metadata only; no native clear observer, canonical replica registry or production configured-target pager is enabled.',
      'Tombstones grow on disk. Reopening stored metadata does not validate graph inputs or establish semantic crash recovery.']),
    ('paging129', 'shared_configuration_fields129', 170,
     ['Strict options v3 preserves finite generated FragmentOptions occurrences and shared PathFragments in the enclosing memo; normalization is validated without replacing shared decoded options.',
      'Explicit schema-bound collection mode preserves audited immutable Test maps and String lists, while mutable option collection copies remain distinct. Native target/exec/trimmed options pass in both modes.',
      'Exact materialized Shell, Coverage, Test and Proto fragments preserve options and cached collection sharing, including native fields that differ from subsequently changed options. Native behavior, GC, malformed data, limits and existing filegroup/scalar codecs pass.'],
     ['Eight native fragment families now have tested opt-in materialized codecs, but a full BuildConfigurationValue is not constructed; Platform, Android, Cpp, Java and Apple remain outside this committed slice.',
      'Other option scalar/container identity uses audited native value semantics. Native interners, all JVM heap accounting, cross-page ownership and broad graph coverage remain open.']),
]
for snapshot, key, expected, implemented, limits in specs:
    commit, provenance = proof.validate_snapshot(snapshot)
    runs, ids, skips = [], set(), set()
    for label in commit['validation']:
        run, cases, skipped, _ = proof.validate_run(label, commit)
        runs.append(run)
        ids.update(cases)
        skips.update(skipped)
    assert len(ids) == expected and not skips
    status['post_checkpoint_prototypes'][key] = {
        'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
        'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
        'native_unique_cases': len(ids), 'native_passed_cases': len(ids), 'native_skipped_cases': 0,
        'implemented': implemented, 'limits': limits, 'performance_claim': False,
    }
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: durable clear-state storage and shared native configuration fields pass scoped validation; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging129: 170 scoped native cases passed. The preceding store126 slice passed 222 cases; the last full native suite at124 passed 4047 cases with seven skipped across 73 targets. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids), latest_incremental_source_skipped_cases=0)
for failure in [
    'paging127 proto test helper referenced OptionDefinitions on the wrong native class;128 uses OptionDefinition.getOptionDefinitions. One BuildOptions regression target passed before the compile failure; the other targets were not claimed as run.',
    'paging128 unbounded Shell/Coverage decode test reached its test-only array helper first and raised a missing-admission NPE. The129 fixture decodes a directly encoded native Shell root, proving production refusal while preserving all array-based bounds checks.',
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
print(json.dumps({'revision': commit['revision'], 'scoped_passed': len(ids), 'milestones_complete': False}))
