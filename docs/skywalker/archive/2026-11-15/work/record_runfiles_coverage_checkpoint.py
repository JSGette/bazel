"""Record focused validation of bounded page metadata; preserve prior full-suite evidence."""
import argparse
from copy import deepcopy
import json
import record_configured_target_census_checkpoint as census
import record_runfiles_profile_checkpoint as prior
import update_invocation_status as proof

BASE_REVISION = 'd5210ada236e533d64cd337386049df9a7eacc6c'
ENTRY = 'runfiles_page_coverage'
TARGETS = census.TARGETS | {
    'lib/skywalker/NativeRunfilesIdentityAdapterTest',
    'lib/skywalker/SkyWalkerRunfilesValuePagerTest',
    'lib/skywalker/SkyWalkerActionValuePagerTest',
    'lib/buildtool/SkyWalkerRunfilesProfileIntegrationTest',
    'lib/skywalker/RunfilesAdmissionProfileTest',
}
REQUIRED = {
    ('com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapterTest', name)
    for name in ('pageCoverageIsMetadataOnlyAndTracksDistinctRestoreAndRetirement',
                 'widePhysicalRecordRestores1928InputsAndDeepAliasesAfterOriginalGc')
} | {('com.google.devtools.build.lib.skywalker.SkyWalkerRunfilesValuePagerTest',
      'wideSqliteRestores1928NativeInputsAfterProducerAndOriginalClosureGc')}


def build_entry(snapshot):
    commit, provenance = proof.validate_snapshot(snapshot)
    proof.require(commit['parent'] == BASE_REVISION, 'Checkpoint parent differs')
    runs, cases, skips, targets = [], set(), set(), set()
    for label in commit['validation']:
        run, identities, skipped, names = proof.validate_run(label, commit)
        proof.require(run['evidence_kind'] == 'bazel_junit', 'Native JUnit required')
        runs.append(run)
        cases.update(identities)
        skips.update(skipped)
        targets.update(names)
    proof.require(targets == TARGETS, 'Exact seven focused/prerequisite targets required')
    proof.require(REQUIRED <= cases - skips, 'Coverage, weak-GC and physical SQLite cases must execute')
    census.validate_required(cases, skips)
    logs = []
    for suffix, count in [('focused', 4), ('prerequisites', 3)]:
        path = proof.EVIDENCE / f'{snapshot}-{suffix}.log'
        text = path.read_text(encoding='utf-8')
        proof.require('Build completed successfully' in text and f'{count} tests pass' in text,
                      'Focused native run did not pass')
        logs.append({'path': proof.link(path), 'sha256': proof.digest(path)})
    return {
        'status': 'BOUNDED_RUNFILES_PAGE_COVERAGE_FOCUSED_NATIVE_PASS',
        'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
        'provenance': provenance, 'native_runs': runs, 'native_logs': logs,
        'native_targets': len(targets), 'native_unique_cases': len(cases),
        'native_passed_cases': len(cases - skips), 'native_skipped_cases': len(skips),
        'full_suite_rerun': False, 'prior_full_suite_source': BASE_REVISION,
        'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
        'whole_heap_qualified': False,
        'implemented': [
            'Reports existing admitted page ID, exact scalar owner binding, candidate digest, encoded size and first-restored bit.',
            'At most the fixed profile page cap is copied; no native values, graph scan, hydration, collection or I/O.',
            'Tests prove immutable snapshots, exact retirement, distinct restoration and original-object collection while metadata stays live.'
        ],
        'limits': [
            'Diagnostics do not cause or prove restoration of unconsumed wide pages.',
            'Focused validation covers seven targets; prior full 121-target and campaign evidence remains bound to its original revision.',
            'Provider/action persistence closure and all previously incomplete M0-M3 gates remain incomplete.'
        ],
    }


def amended(status, entry):
    proof.require(status['latest_source_revision'] in (BASE_REVISION, entry['source_revision']),
                  'Another source checkpoint was recorded')
    proof.require(status['post_checkpoint_prototypes']['configured_target_census']['source_revision']
                  == BASE_REVISION, 'Prior full-suite baseline differs')
    result = deepcopy(status)
    existing = result['post_checkpoint_prototypes'].get(ENTRY)
    proof.require(existing is None or existing == entry, 'Existing coverage checkpoint differs')
    result['post_checkpoint_prototypes'][ENTRY] = entry
    result['latest_source_revision'] = entry['source_revision']
    result['source_state'] = (
        f"Source {entry['source_revision']} is immutable {entry['snapshot']}: "
        f"{entry['native_passed_cases']} cases passed, {entry['native_skipped_cases']} skipped "
        'across seven focused/prerequisite targets. Bounded page metadata identifies cold-restore '
        'coverage gaps without retaining native values. Full-suite/campaign evidence remains at '
        f'{BASE_REVISION}; M0-M3 remain incomplete.')
    result['latest_evidence']['latest_source_commit'] = entry['provenance']['commit']
    result['latest_evidence']['latest_source_incremental_runs'] = [r['summary'] for r in entry['native_runs']]
    result['validation_totals'].update(
        latest_incremental_source_unique_cases=entry['native_unique_cases'],
        latest_incremental_source_executed_cases=entry['native_passed_cases'],
        latest_incremental_source_skipped_cases=entry['native_skipped_cases'])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot')
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    entry = build_entry(args.snapshot)
    before = proof.STATUS.read_bytes()
    after = amended(json.loads(before), entry)
    if args.record:
        prior.write_status(before, after)
    print(json.dumps({'snapshot': args.snapshot, 'revision': entry['source_revision'],
                     'passed': entry['native_passed_cases'], 'skipped': entry['native_skipped_cases'],
                     'targets': entry['native_targets'], 'full_suite_rerun': False,
                     'recorded': args.record, 'qualification': 'M0_M3_INCOMPLETE'}))


if __name__ == '__main__':
    main()
