"""Record verified source storage progress without upgrading milestone or executable claims."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

snapshot = 'paging57'
commit, provenance = proof.validate_snapshot(snapshot)
focused, focused_ids, focused_skips, _ = proof.validate_run('paging57-full-focused', commit)
regression, regression_ids, regression_skips, _ = proof.validate_run('paging57-regression', commit)
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected_names = ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree')
protected = {key: deepcopy(status[key]) for key in protected_names}
unique = len(focused_ids | regression_ids)
skipped = len(focused_skips | regression_skips)
entry = {
    'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SOURCE_COMPONENT_AND_NATIVE_REGRESSION_PASS; M0-M3 incomplete',
    'production_disk_graph_factory_wired': False,
    'focused_run': focused, 'regression_run': regression,
    'unique_cases_across_both_runs': unique, 'unique_skipped_case_identities': skipped,
    'unique_executed_case_identities': unique - skipped,
    'provenance': provenance,
    'implemented': [
        'Invocation-only ranked groups and per-key membership remove completed members without rescanning/copying retained semantic prefixes; ordinary nodes keep their original representation.',
        'Mutation-proof, weak generation-fenced temporary dependency views avoid repeated disk graph snapshots; growing-prefix operation-count tests and native invalidation pass.',
        'SQLite format2 exact persistent action page owners bind runtime epoch, node incarnation, value generation, native action identity and payload/certificate digests independently of live handles.',
        'Bounded asynchronous retain/restore/release, conditional registration detach, late readers, shutdown races, publication cutpoints and 1024-page/W2 lifetime tests pass.',
        'Native action key binding includes non-null configuration checksum, execution platform and rule transition, without retaining a BuildOptions lookup cache.',
        'Native filesystem codec preserves state metadata, directory observations and all six FileValue resolution wrappers; actual native File/DirectoryListing functions restore cold rows and invalidate changed files and symlinks.',
    ],
    'limits': [
        'Graph external-payload publication/deletion integration is still in development; no production disk graph factory is enabled.',
        'Structural operation counts are not measured wall-clock linearity or whole-heap bounds. Hash collisions affect lookup complexity.',
        'Encoded record and pending-operation bounds do not measure decoded Java objects, all active graph state, SQLite memory, observers or final result collections.',
        'Filesystem codec does not yet cover full package/configured-target/provider/error/event closure or crash recovery.',
        'Native regressions are source proof; packaged executable remains a6fbcd6e and M0-M3 acceptance gates remain incomplete.',
    ],
    'retry_schedule': {
        'forced_repetitions': 20, 'failures': 0,
        'log': '../work/results/skywalker-paging/paging57-retry20-native.log',
        'raw_capture': '../work/results/skywalker-paging/paging57-retry20/summary.json',
        'raw_capture_note': 'Contains twenty run_N_of_20 XMLs plus the prior same-snapshot 36-case standalone XML. Raw56 is not56 new repetitions.',
    },
    'performance_claim': False,
}
status['post_checkpoint_prototypes']['graph_payload_ownership_and_scalable_retirement'] = entry
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: scalable retirement, persistent action owners and native filesystem graph codec validated; M0-M3 remain partial'
status['source_state'] = ('Source ' + commit['revision'] + ' is validated in immutable paging57. '
    'Production disk graph integration and integrated memory/recovery/compatibility/measurement gates remain open. '
    'Packaged a6fbcd6e executable is unchanged; no performance claim.')
status['validation_totals'].update({
    'latest_source_focused_cases': focused['cases'], 'latest_source_broad_cases': regression['cases'],
    'latest_source_unique_junit_cases': unique, 'latest_source_unique_executed_cases': unique - skipped,
    'latest_source_focused_skipped_cases': focused['skipped_cases'],
    'latest_source_broad_skipped_cases': regression['skipped_cases'],
})
status['latest_evidence'].update({'latest_source_focused': focused['summary'],
    'latest_source_regression': regression['summary'], 'latest_source_commit': provenance['commit']})
status['next_required_implementation'] = [
    'Integrate persistent payload owners with graph row publication, cold reads, replacement and deletion; preserve native consumer identity and lifetime.',
    'Complete native graph codecs and recovery/invalidation proof, then select the disk backend through the production factory.',
    'Account for all growing state and pass 8/32/128MiB pressure, 1x/4x/16x memory, crash and oversized-working-set gates.',
    'Complete the registered instrumentation overhead and remaining M0 attribution/timing qualifications.',
    'Run all pinned Go/cgo, normalizer and freshly registered wider Datadog cohorts with complete identity/observation and storage evidence.',
]
status['next_slice_details'] = {'first_slice': 'Graph external-payload integration',
    'second_slice': 'Native identity closure and integrated memory gates',
    'parallel_measurement': 'Preregistered instrumentation qualification',
    'remaining_gates': status['next_required_implementation'],
    'all_milestones_partial': True, 'performance_claim': False}
for line in (
    'paging54 ActionPager test compilation failed on an Artifact-only static type; raw log preserved, no new pass asserted for skipped targets.',
    'paging55 NativeMetadata test compilation failed on a moved FILE_STATE constant; raw log preserved, no stale XML treated as new test evidence.',
    'paging56 broader SkyframeTests caught nondeterministic retry-test signal release; failing XML preserved in paging56-regression. Fixed by observing the actual pending signal check; full suite plus20 forced repetitions pass.',
):
    if line not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(line)
assert all(status[key] == protected[key] for key in protected_names)
assert proof.STATUS.read_bytes() == before
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n',
                                 dir=proof.STATUS.parent, prefix='.SkyWalker-status-',
                                 suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'focused': focused['cases'],
    'broad': regression['cases'], 'unique': unique, 'executed': unique - skipped,
    'skipped': skipped, 'milestones_complete': False}))
