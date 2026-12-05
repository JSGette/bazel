"""Record a verified native-publication checkpoint without upgrading milestone gates."""
import argparse
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('snapshot')
args = parser.parse_args()
commit, provenance = proof.validate_snapshot(args.snapshot)
focused, ids, skips, _ = proof.validate_run(args.snapshot + '-focused', commit)
regression, other_ids, other_skips, _ = proof.validate_run(args.snapshot + '-regression', commit)
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected_names = ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree')
protected = {key: deepcopy(status[key]) for key in protected_names}
unique, skipped = len(ids | other_ids), len(skips | other_skips)
status['post_checkpoint_prototypes']['automatic_publication_and_cold_native_identity'] = {
    'snapshot': args.snapshot,
    'source_revision': commit['revision'],
    'source_committed': True,
    'status': 'SOURCE_COMPONENT_AND_NATIVE_REGRESSION_PASS; M0-M3 incomplete',
    'production_disk_graph_factory_wired': False,
    'focused_run': focused,
    'regression_run': regression,
    'provenance': provenance,
    'unique_cases': unique,
    'executed_cases': unique - skipped,
    'skipped_cases': skipped,
    'implemented': [
        'Native evaluator suspends successful reference publication until graph ownership is durable, then resumes commit without repeating computation merely to await storage.',
        'Generation-scoped preparation cleanup, interruption and infrastructure failure preserve native dependency, error, event and typed progress behavior.',
        'A mutation gate excludes rewinds from prepared publication while allowing concurrent rewinds and concurrent publications; event/progress callbacks execute after token release.',
        'Disk schema6 separates checked node headers, payloads and direct/group/reverse adjacency. Canonical lookup identity remains separate from full node/edge diagnostic representatives.',
        'DONE reverse point mutations transfer zero payload bytes and bounded adjacency rows at fanouts 64/256/1024/4096. Immutable escaped adjacency views use at most 32 rows per page, retain MVCC history, and preserve diagnostic aliases.',
        'Initial dirty-view admission failure preserves DONE; late invalidation-view failure prevents a partially propagated graph from certifying clean shutdown.',
        'A persistent evaluator retirement registry attempts sibling releases, retains failed resources across invocations and blocks new evaluation admission until cleanup succeeds. Lease/publication callbacks run outside owner monitors.',
        'Action/package paging share an 8MiB encoded-buffer ledger for the executor lifetime. Upfront publication reservations include staged copies; borrowed store leases retain global credit until release and never require additional global credit while input buffers are held.',
        'SQLite discovery catalog replaces resident frontier, visited sets and detached event rows with 32-row/64KiB pages. Native scale cases at 64/1024/4096/16384 targets and directories, window2, use 32-row peaks and at most1658 encoded page bytes; the native listing peak remains input-sized and final observer results remain eager.',
        'Source-directory traversal keys preserve diagnostic representatives independently of identity. Bounded per-value STABLE_ORDER DAG records preserve mixed child order, shared branches and distinct-equal leaf occurrences; actual native main-repository traversal survives cold GC/reuse and content/membership invalidation.',
        'Final result owners retain failed leases across command attempts, release successful siblings, defer retirement while a loader is using pinned values, and block replacement until lease and store cleanup complete.',
        'Configured-target, configuration and action keys reconstruct full native/Starlark options after original keys/options are collected, without a live checksum map.',
        'Source artifact owner aliases preserve one native identity and exact diagnostics; file/directory observations and missing-source diagnostics reconstruct without filesystem reads.',
        'Native source missing-to-present and package-boundary addition/deletion invalidation pass over cold disk rows.',
        'An upstream empty ImmutableList memoization defect is corrected and covered by the complete native serialization suite.',
        'Store schema3 binds persistent graph namespaces, exposes bounded exact owner pages, and reserves durable sequence ranges; malformed numeric owner rows fail before coercion or silent omission.',
        'Forked-process owner-transaction cut tests preserve committed owners and expose targeted orphan cleanup; this is bookkeeping proof, not semantic graph recovery.',
    ],
    'limits': [
        'Production evaluator graph selection remains unwired; the executable still uses the existing in-memory graph.',
        'Package/provider/configuration values, Starlark/module/repository closure, external-repository traversal, and exception/event envelopes remain incomplete.',
        'Encoded buffers and operation/slot caps are not total dynamic Java/native byte admission; native queues, active state and escaping aliases remain unqualified.',
        'Owner namespaces and sequence APIs do not yet enable cross-daemon adoption or unclean semantic graph recovery.',
        'Dirty active-node reconstruction still materializes admitted dependency lists. Native final event/result collections and one package/directory listing remain eager; catalog page bounds do not cover them.',
        'Evaluator replacement/discard still needs persistent failure ownership integrated with production graph lifecycle; final-result cleanup is qualified for the supported serialized command setup.',
        'Traversal DAG aliases are preserved within each value only. Repeated physical branches under one parent and other noncanonical/owned/pending shapes are explicitly unsupported; no full native nested-set or cross-value closure claim.',
        'Packaged executable remains a6fbcd6e; no integrated M1-M3 completion or performance advantage claim.',
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = (
    'INCOMPLETE: native publication, normalized edges, disk discovery and shared buffer admission validated; M0-M3 remain partial')
status['source_state'] = (
    'Source ' + commit['revision'] + ' validated in immutable ' + args.snapshot + '. '
    'Production closure, total memory admission, recovery and real-workload gates remain open. '
    'Packaged a6fbcd6e unchanged. Registered local coarse instrumentation v3 passed its scoped gate.')
status['validation_totals'].update({
    'latest_source_focused_cases': focused['cases'],
    'latest_source_broad_cases': regression['cases'],
    'latest_source_unique_junit_cases': unique,
    'latest_source_unique_executed_cases': unique - skipped,
    'latest_source_focused_skipped_cases': focused['skipped_cases'],
    'latest_source_broad_skipped_cases': regression['skipped_cases'],
})
status['latest_evidence'].update({
    'latest_source_focused': focused['summary'],
    'latest_source_regression': regression['summary'],
    'latest_source_commit': provenance['commit'],
})
status['next_required_implementation'] = [
    'Complete native identity/value closure, production graph lifecycle, persisted sequence adoption and semantic rollback recovery.',
    'Preserve failed evaluator retirement ownership across graph replacement boundaries and prevent premature graph/pager/store shutdown.',
    'Remove unbounded final result/event, native listing/package, active dependency and continuation ownership while retaining native semantics.',
    'Prove all growing-state byte admission, 8/32/128MiB pressure, 1x/4x/16x memory and all crash gates.',
    'Qualify remaining M0 native lifecycle timing and process/cache attribution endpoints.',
    'Run pinned Go/cgo, normalizer and freshly registered wider Datadog cohorts with complete identity and storage evidence.',
]
status['next_slice_details'] = {
    'first_slice': 'Typed Starlark/repository observations, native lifecycle timing and production graph lifecycle',
    'remaining_gates': status['next_required_implementation'],
    'all_milestones_partial': True,
    'performance_claim': False,
}
for line in (
    'paging63-65 compile/fixture failures and native cold empty-options memoization failures are preserved; corrected cold identity and serialization regressions pass in this checkpoint.',
    'paging67 artifact failures were weak-reference queue timing and escaped protobuf diagnostic assertions; original logs and XML retained.',
    'paging68-69 new publication-test compilation failures are preserved; no skipped or stale XML was reported as passing.',
    'paging70 exposed a real exclusive-rewind deadlock in twoParentsRewindSameDep_markedDirtyOnce; jcmd dump retained, owned stalled test terminated, and failed XML preserved. Custom same-kind mutation concurrency and callback release are now tested.',
    'paging71 directory invalidation assertion assumed false where native timestamp-only directory metadata returns true; correction preserves native behavior and original failing evidence.',
    'paging73 key fixture attempted a native-invalid final/null configuration; fixture corrected and decoder now rejects the malformed combination with a checked storage error.',
    'paging77 failed to compile one new capacity fixture using getKey through NodeEntry; corrected declared type, and paging78 passed all four requested targets. No stale XML counted as passing for the failed compilation.',
    'paging79 preserved nine failed fixture cases after stronger upfront staging reservations: native publication and oversized-package fixtures had obsolete minimum buffer sizes. Updated exact working-set allowances and paging80 passed all three affected targets.',
    'paging81 preserved an overstrict cleanup assertion: commit and teardown independently retried and failed the same injected close. The proof now requires exactly two failed attempts and their two suppressed errors, followed by exactly one successful admission retry.',
):
    if line not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(line)
assert all(status[key] == protected[key] for key in protected_names)
assert status['milestones']['M0']['instrumentation_study_v3']['status'] == 'PASS'
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'unique': unique,
                  'executed': unique - skipped, 'skipped': skipped,
                  'milestones_complete': False}))
