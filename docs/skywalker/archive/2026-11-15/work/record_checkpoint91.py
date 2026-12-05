"""Record scoped incremental evidence; retain earlier full-suite and packaged gates."""
from copy import deepcopy
import json
import os
import tempfile
from pathlib import Path
import update_invocation_status as proof

commit, provenance = proof.validate_snapshot('paging91')
runs, identities, skips = [], set(), set()
for label in commit['validation']:
    run, ids, skipped, _ = proof.validate_run(label, commit)
    runs.append(run)
    identities.update(ids)
    skips.update(skipped)
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected_names = ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')
protected = {key: deepcopy(status[key]) for key in protected_names}
status['post_checkpoint_prototypes']['restart_versions_and_evaluator_discard'] = {
    'snapshot': 'paging91', 'source_revision': commit['revision'],
    'source_committed': True, 'status': 'SCOPED_INCREMENTAL_VALIDATION_PASS',
    'provenance': provenance, 'runs': runs,
    'validation_scope': 'Changed components and native regressions across immutable checkpoints87-91; earlier full44-target checkpoint86 remains separately recorded.',
    'unique_cases': len(identities), 'executed_cases': len(identities - skips),
    'skipped_cases': len(skips), 'performance_claim': False,
    'implemented': [
        'Disk schema7 persists checked monotonic evaluation versions before admission and raises the floor atomically with native DONE publication, including pruned last-evaluated versions. Clean reopen skips unused reservations without scanning or decoding graph payloads.',
        'Version-reservation failure releases the evaluator admission gate before consuming diffs or computing; malformed metadata and overflow fail closed. Reservation rollback failure preserves the primary error and never enables autocommit on an unresolved transaction.',
        'Evaluator discard retains failed/late lease ownership, permanently fences new evaluation after discard intent, and postpones pool/state/pager replacement until cleanup succeeds. Both real pager configuration paths retry a pending reset.',
        'Typed base Starlark semantics preserve exact stored option entries, native option types, empty values and builtin cache identity; runtime subclasses and unsupported mutable/callback values are rejected.',
        'Repository-directory keys/values preserve non-visible repository diagnostics and native NotComparable semantics. Real external File/PackageLookup/Traversal/Artifact consumers restore cold values and respond to same-root repository refetch/content/membership invalidation.',
    ],
    'limits': [
        'Repository observations are supplied by the integration fixture; repository fetching and the complete Bzlmod/Starlark/Go closure remain unsupported.',
        'Clean graph reopen and version continuity do not imply source validation, cross-runtime owner adoption, or semantic crash recovery.',
        'Production disk graph selection and AutoCloseable graph backend ownership are still under implementation.',
        'Encoded/structural limits do not prove total growing-state memory admission; M0 through M3 remain incomplete.',
        'Native timing work is uncommitted/unbuilt and is not included in this checkpoint. Packaged executable remains a6fbcd6e.',
    ],
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: clean-reopen version continuity, evaluator discard and native repository observations validated; M0-M3 remain partial'
status['source_state'] = (
    'Source ' + commit['revision'] + ' is immutable paging91. Scoped changed-component/native regression evidence spans paging87-91; full44-target paging86 evidence remains recorded separately. '
    'Production closure, total memory admission, recovery and real-workload gates remain open. Packaged a6fbcd6e and registered v3 coarse overhead PASS are unchanged.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals']['latest_incremental_source_unique_cases'] = len(identities)
status['validation_totals']['latest_incremental_source_executed_cases'] = len(identities - skips)
status['validation_totals']['latest_incremental_source_skipped_cases'] = len(skips)
status['next_required_implementation'] = [
    'Complete owned disk-backend teardown and production graph selection, then native identity/value closure for the pinned Go/Datadog workloads.',
    'Implement cross-runtime ownership adoption, input validation and semantic crash recovery beyond clean-reopen version continuity.',
    'Remove growing final event/result, native package/listing, active-dependency and continuation ownership while preserving semantics.',
    'Prove all growing-state byte admission and required pressure, scaling and crash gates.',
    'Validate exact native timing identities/endpoints, package a new binary, and qualify fresh registered instrumentation overhead.',
    'Run pinned Go/cgo, normalizer and freshly registered wide Datadog cohorts with complete identity and storage evidence.',
]
failure = 'paging88 preserved one failed late-cleanup test assertion and one missing strict Version dependency. The already-delivered cleanup failure is not replayed after a successful retry; paging89 passes all five requested native targets.'
if failure not in status['prior_failures_preserved']:
    status['prior_failures_preserved'].append(failure)
assert all(status[key] == protected[key] for key in protected_names)
assert status['milestones']['M0']['instrumentation_study_v3']['status'] == 'PASS'
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'unique_cases': len(identities),
                  'executed': len(identities-skips), 'skipped': len(skips), 'milestones_complete': False}))
