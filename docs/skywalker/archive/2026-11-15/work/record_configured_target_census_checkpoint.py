"""Verify the bounded native configured-target census; recording never promotes milestones."""
import argparse
from copy import deepcopy
import json
import re
import record_executor_admission_checkpoint as admission
import record_runfiles_profile_checkpoint as prior
import update_invocation_status as proof

BASE_REVISION = 'c2dd9018533afc7673678059efd52895e3b69478'
ENTRY = 'configured_target_census'
TARGETS = {'lib/skyframe/SkyWalkerConfiguredTargetCensusTest',
           'lib/buildtool/SkyWalkerConfiguredTargetCensusIntegrationTest'}
REQUIRED = {
    ('com.google.devtools.build.lib.skyframe.SkyWalkerConfiguredTargetCensusTest', name)
    for name in (
        'freshRuleAndEveryCompletionAreSeparateAndOnlyScalarTextSurvives',
        'completionNeverOpensNativeOrForeignLazyValues',
        'admissionFailureCountsObservationsWithoutOpeningValues',
        'fieldAndDistinctSignatureLimitsRemainExplicit',
        'providerLimitReportsExactOmissionsWithoutRenderingPayloads',
        'closeReportsOutsideMonitorAndRefundsEvenWhenReporterFails')
} | {
    ('com.google.devtools.build.lib.buildtool.SkyWalkerConfiguredTargetCensusIntegrationTest', name)
    for name in (
        'freshNativeAndStarlarkProvidersCountWithoutNativePublisher',
        'defaultDoesNotCollectOrEmitRecords',
        'insufficientBudgetFailsBeforeLoading',
        'censusRequiresSkyWalkerBeforeLoading')
}


def validate_required(cases, skips):
    proof.require(REQUIRED <= cases - skips, 'Native census assertions must execute successfully')


def build_entry(snapshot):
    proof.require(re.fullmatch(r'paging[0-9]+', snapshot) is not None, 'Invalid snapshot')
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
    expected = prior.expected_targets() | TARGETS
    proof.require(len(expected) == 121 and targets == expected, 'Exact 121-target union required')
    log = proof.EVIDENCE / (snapshot + '-all-native.log')
    native_log = log.read_text(encoding='utf-8')
    proof.require('Build completed successfully' in native_log
                  and re.search(r'\b121 tests pass\b', native_log), 'Full native run did not pass')
    prior.validate_required_execution(cases, skips)
    admission.validate_required(cases, skips)
    validate_required(cases, skips)
    return {'status': 'BOUNDED_CONFIGURED_TARGET_CENSUS_NATIVE_PASS', 'snapshot': snapshot,
            'source_revision': commit['revision'], 'source_committed': True, 'provenance': provenance,
            'native_runs': runs, 'native_targets': len(targets), 'native_unique_cases': len(cases),
            'native_passed_cases': len(cases - skips), 'native_skipped_cases': len(skips),
            'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
            'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
            'whole_heap_qualified': False,
            'implemented': [
                'Optional census observes fresh private configured-target factory results before '
                'publication, including native-publisher bypasses, and separately classifies all compute completions.',
                'It copies bounded rule/provider key and class-name signatures without evaluating provider '
                'fields or opening lazy completion values. Truncation, omissions and overflow are explicit.',
                'The census reserves 8MiB from the paging root, limits distinct signatures to 1024 and '
                'providers per observation to 128, and releases ownership before propagating reporting errors.',
                'Native tests cover Starlark exported-provider keys, native rules, disabled/default behavior, '
                'option admission, exact provider omissions, hostile payloads, weak collection and command refunds.'],
            'limits': [
                'Counts are compute/factory observations, not unique nodes; reused/delegated values are classified only.',
                'Provider fields and native actions are not serialized by this census.',
                'The declared reservation is not a whole-heap bound or a real-Go provider-coverage result.',
                'M0-M3 remain incomplete, including wide restoration coverage, persisted provider closure '
                'and the independently registered memory/performance gates.']}


def amended(status, entry):
    proof.require(status['latest_source_revision'] in (BASE_REVISION, entry['source_revision']),
                  'Another source checkpoint was recorded')
    proof.require(status['post_checkpoint_prototypes']['action_pager_executor_admission']['source_revision']
                  == BASE_REVISION, 'Prior executor-admission checkpoint differs')
    result = deepcopy(status)
    existing = result['post_checkpoint_prototypes'].get(ENTRY)
    proof.require(existing is None or existing == entry, 'Existing census checkpoint differs')
    result['post_checkpoint_prototypes'][ENTRY] = entry
    result['latest_source_revision'] = entry['source_revision']
    result['source_state'] = (
        f"Source {entry['source_revision']} is immutable {entry['snapshot']}: "
        f"{entry['native_passed_cases']} native cases passed, {entry['native_skipped_cases']} skipped "
        'across 121 targets. The bounded census identifies provider families at fresh native factory '
        'results; real-Go provider closure and M0-M3 qualification remain incomplete.')
    result['latest_evidence']['latest_source_commit'] = entry['provenance']['commit']
    result['latest_evidence']['latest_source_incremental_runs'] = [r['summary'] for r in entry['native_runs']]
    result['validation_totals'].update(latest_incremental_source_unique_cases=entry['native_unique_cases'],
        latest_incremental_source_executed_cases=entry['native_passed_cases'],
        latest_incremental_source_skipped_cases=entry['native_skipped_cases'], latest_full_native_targets=121)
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
                     'recorded': args.record, 'qualification': 'M0_M3_INCOMPLETE'}))


if __name__ == '__main__':
    main()
