"""Record command-owned ordinary action paging after immutable full native proof."""
from copy import deepcopy
import json
import os
import sys
import tempfile
import xml.etree.ElementTree as ET
import update_invocation_status as proof


FAILED_LOG_SHA = '4debbe44b286f3433c47e6bc2e5ed26a473e86ad2d3d175142d7530d850219f6'
FAILED_SUMMARY_SHA = 'f9cddf50ba8f084e6b2b059f50e243cfe12573ff5e10cb161b99832168bcb822'
STORE_SUMMARY_SHA = '0aa16669a3e6d1b24497b7a3a92e38d9a89bfaaeaeabe085039ffddd0f52e793'
FAILED_TARGETS = {
    'lib/skywalker/CommandDiskGraphSessionTest': (6, 0, 0),
    'lib/skywalker/CommandDiskActionPagingSessionTest': (6, 1, 1),
    'lib/buildtool/SkyWalkerActionPagingIntegrationTest': (16, 0, 0),
    'lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest': (3, 0, 0),
    'lib/buildtool/SkyWalkerCommandDiskGraphIntegrationTest': (10, 0, 0),
    'lib/buildtool/SkyWalkerCommandDiskActionPagingIntegrationTest': (3, 2, 4),
    'lib/buildtool/SkyWalkerPackagePagingIntegrationTest': (18, 0, 0),
    'lib/buildtool/SkyWalkerNativeFilegroupPublishingIntegrationTest': (9, 0, 0),
}
STORE_TARGETS = {'lib/skywalker/SqliteCompletionStoreTest': (44, 0, 0)}
RETIREMENT_LOG_SHA = '2e36912040cfad6ed8bf37b0cde575041dd7e89c039772e251b1c47083e28a61'
RETIREMENT_SUMMARY_SHA = 'b418798daefc924420e93254d732245978538707455d786247b3fdda8c2fc63a'
RETIREMENT_REGRESSION_SHA = '866a8f883aee3aad6fe5aa931a946bd906af740053dec42855766b1958a90110'
RETIREMENT_TARGETS = {
    'skyframe/DiskBackedProcessableGraphTest': (103, 0, 0),
    'lib/skyframe/SkyWalkerRunfilesShapeSurveyTest': (30, 0, 0),
    'lib/skywalker/CommandDiskActionPagingSessionTest': (6, 0, 0),
    'skyframe/SkyValueReferenceTest': (300, 0, 0),
    'lib/buildtool/SkyWalkerCommandDiskActionPagingIntegrationTest': (3, 2, 2),
}
RETIREMENT_REGRESSION_TARGETS = {
    'lib/skywalker/SqliteCompletionStoreTest': (44, 0, 0),
    'skyframe/SkyframeTests': (1984, 0, 0),
}
RETIREMENT_FAILURES = {
    ('com.google.devtools.build.lib.buildtool.SkyWalkerCommandDiskActionPagingIntegrationTest',
     'lateNativeConsumerHydratesPersistedDescriptorWithoutProducerReplay'): 1,
    ('com.google.devtools.build.lib.buildtool.SkyWalkerCommandDiskActionPagingIntegrationTest',
     'evaluatorResetKeepsJointOwnerAliveThroughFinalCommandObservers'): 1,
}
FAILED_IDENTITIES = {
    ('com.google.devtools.build.lib.skywalker.CommandDiskActionPagingSessionTest',
     'payloadIsReclaimableAndLateSqlReadWorksWhileOriginalHandleRemainsOwned'): 1,
    ('com.google.devtools.build.lib.buildtool.SkyWalkerCommandDiskActionPagingIntegrationTest',
     'lateNativeConsumerHydratesPersistedDescriptorWithoutProducerReplay'): 2,
    ('com.google.devtools.build.lib.buildtool.SkyWalkerCommandDiskActionPagingIntegrationTest',
     'evaluatorResetKeepsJointOwnerAliveThroughFinalCommandObservers'): 2,
}
REQUIRED_METHODS = {
    'com.google.devtools.build.lib.skywalker.CommandDiskActionPagingSessionTest': (
        'payloadIsReclaimableAndLateSqlReadWorksWhileOriginalHandleRemainsOwned',
        'releasedEvaluatorPreservesFinalObserverPagerAndOriginalHandleCanCollect',
        'repeatedPhysicalCloseFailureKeepsExactPagerAndCapacityUntilRetry',
        'actionCapacityCannotBeSilentlyAddedToUndersizedCommandBudget',
        'lateModeAndBudgetChangesCannotReplaceTheAdmittedPager',
        'retirementDoesNotHoldSessionMonitorAcrossReentrantIoBudgetCallbacks'),
    'com.google.devtools.build.lib.buildtool.SkyWalkerCommandDiskActionPagingIntegrationTest': (
        'lateNativeConsumerHydratesPersistedDescriptorWithoutProducerReplay',
        'evaluatorResetKeepsJointOwnerAliveThroughFinalCommandObservers',
        'jointBudgetRejectsBeforeOpeningGraphOrPager'),
    'com.google.devtools.build.lib.skywalker.SqliteCompletionStoreTest': (
        'failedPhysicalCloseKeepsOwnerAndRetriesSameConnection',
        'failedInitializationRetainsExactRetryableConnectionAndOwnerLock',
        'concurrentCloseDoesNotReportSuccessBeforePhysicalRetirement'),
    'com.google.devtools.build.skyframe.DiskBackedProcessableGraphTest': (
        'terminalDiscardFenceSpansChainedAsynchronousOwnerReleases',
        'chainedReleaseFailureSettlesOriginalFenceAndRetryStartsNewEpoch',
        'independentReleaseWaveGetsFreshPendingFence',
        'freshSqlDescriptorsReuseOnePendingConsumerScopeAndKeepOtherConsumersIndependent',
        'nativeMissingDependencyRestartsReuseSqlScopeWithoutProducerReplay',
        'sqlReadIdentityIsPureAndSeparatesAuthorityAndDeletedIncarnations',
        'descriptorMutationCannotChangeAnIssuedCertificateOrAdmitMalformedSql'),
    'com.google.devtools.build.lib.skyframe.SkyWalkerRunfilesShapeSurveyTest': (
        'tooSmallRootIsExplicitlyUnadmittedWithoutAllocation',
        'recordReporterFailureReleasesBorrowedWorkspaceAndFinishRefundsParent',
        'summaryReporterFailureStillRefundsOutsideMonitorWithReentrantListener',
        'cancellationDefersWholeReservationUntilActiveObservationsClear',
        'executorReplacementAndDisableRetireOnlyThePreviousReservation',
        'earlierExecutorCleanupFailureStillRetiresSurveyAndPreservesPrimaryError',
        'rewindResetFailureRemainsPrimaryWhenExecutionCleanupAlsoFails',
        'sameRewindResetAndExecutionCleanupFailureIsNotSelfSuppressed',
        'executionCleanupFailurePropagatesWhenRewindResetSucceeds'),
}
REQUIRED_EXECUTED = {(classname, method) for classname, methods in REQUIRED_METHODS.items() for method in methods}
REQUIRED_EXECUTED.update({
    ('com.google.devtools.build.skyframe.SkyValueReferenceTest',
     method + '[' + mode + ',skipBatchPrefetch=' + skip + ']')
    for method in ('exactScopedIdentityReusesPendingAndResidentPinsAcrossReplacementWrappers',
                   'scopedIdentityReleaseRemovesIndexAndDifferentBindingsStayIndependent',
                   'mixedDefaultScopedReferencesDoNotTriggerIdentityScans')
    for mode in ('GET_VALUE', 'GET_OR_THROW', 'QUERY_DEP') for skip in ('false', 'true')})


def validate_required_execution(cases, skipped):
    missing = REQUIRED_EXECUTED - (cases - skipped)
    proof.require(not missing, 'Required checkpoint assertions did not execute successfully: ' + repr(sorted(missing)))


def validate_preserved_capture(directory, expected_sha, expected_targets, expected_failures, expected_skips=0):
    """Replay retained JUnit, including failures and declared skips; never promote that attempt."""
    summary_path = directory / 'summary.json'
    proof.require(proof.digest(summary_path) == expected_sha, 'Preserved summary changed')
    summary = proof.read_json(summary_path)
    proof.require(summary['snapshot'] == directory.name and summary['output_base'] == proof.VALIDATION_STATE + '/output-base',
                  'Preserved capture identity differs')
    rows = summary['targets']
    proof.require(len(rows) == len(expected_targets) and {row['target'] for row in rows} == set(expected_targets),
                  'Preserved target set differs')
    failures = {}
    skipped = 0
    for row in rows:
        target = proof.child(directory, row['target'])
        proof.require({path.relative_to(target).as_posix() for path in target.rglob('*') if path.is_file()}
                      == set(row['files']), 'Preserved file membership differs')
        xmls = []
        for relative, digest in row['files'].items():
            captured = proof.child(target, relative)
            proof.require(proof.digest(captured) == digest, 'Preserved capture member changed')
            if captured.name == 'test.xml':
                xmls.append(captured)
        proof.require(bool(xmls), 'Preserved target has no JUnit')
        testcases, failed_cases, elements, identities = 0, 0, 0, set()
        for xml in xmls:
            root = ET.parse(xml).getroot()
            skipped += len(list(root.iter('skipped')))
            elements += len(list(root.iter('failure'))) + len(list(root.iter('error')))
            for case in root.iter('testcase'):
                identity = (case.get('classname'), case.get('name'))
                proof.require(all(identity) and identity not in identities, 'Missing/duplicate preserved JUnit identity')
                identities.add(identity)
                testcases += 1
                count = len(list(case.iter('failure'))) + len(list(case.iter('error')))
                if count:
                    failed_cases += 1
                    proof.require(identity not in failures, 'Duplicate preserved failure identity')
                    failures[identity] = count
        actual = (testcases, failed_cases, elements)
        proof.require(actual == expected_targets[row['target']]
                      == (row['testcases'], row['failed_testcases'], row['failure_elements'])
                      and row['status'] == ('FAIL' if failed_cases else 'PASS'), 'Preserved JUnit counts/status differ')
    proof.require(failures == expected_failures, 'Preserved failed assertions differ')
    proof.require(skipped == expected_skips, 'Preserved skipped assertion count differs')

def main():
    proof.require(__debug__, 'Ordinary Python required')
    snapshot, = sys.argv[1:]
    commit, provenance = proof.validate_snapshot(snapshot)
    runs, cases, skips, targets = [], set(), set(), set()
    for label in commit['validation']:
        run, identities, skipped, names = proof.validate_run(label, commit)
        runs.append(run)
        cases.update(identities)
        skips.update(skipped)
        targets.update(names)
    assert len(targets) == 117
    assert {'lib/skywalker/CommandDiskActionPagingSessionTest',
            'lib/buildtool/SkyWalkerCommandDiskActionPagingIntegrationTest',
            'lib/skywalker/SqliteCompletionStoreTest',
            'lib/skywalker/CommandDiskGraphSessionTest',
            'lib/buildtool/SkyWalkerCommandDiskGraphIntegrationTest',
            'lib/buildtool/SkyWalkerActionPagingIntegrationTest',
            'lib/buildtool/SkyWalkerPackagePagingIntegrationTest',
            'lib/buildtool/SkyWalkerNativeFilegroupPublishingIntegrationTest',
            'lib/skyframe/SkyWalkerRunfilesShapeSurveyTest',
            'skyframe/SkyValueReferenceTest', 'skyframe/DiskBackedProcessableGraphTest',
            'skyframe/SkyframeTests'} <= targets
    log = proof.EVIDENCE / (snapshot + '-all-native.log')
    assert 'Build completed successfully' in log.read_text() and '117 tests pass' in log.read_text()
    validate_required_execution(cases, skips)
    failed_log = proof.EVIDENCE / 'paging214-focused-native.log'
    failed_summary = proof.EVIDENCE / 'paging214-focused-failed/summary.json'
    store_summary = proof.EVIDENCE / 'paging214-store-focused/summary.json'
    assert proof.digest(failed_log) == FAILED_LOG_SHA and '2 tests FAILED' in failed_log.read_text()
    validate_preserved_capture(failed_summary.parent, FAILED_SUMMARY_SHA, FAILED_TARGETS, FAILED_IDENTITIES)
    validate_preserved_capture(store_summary.parent, STORE_SUMMARY_SHA, STORE_TARGETS, {})
    retirement_log = proof.EVIDENCE / 'paging215-focused-native.log'
    retirement_summary = proof.EVIDENCE / 'paging215-focused-failed/summary.json'
    retirement_regression = proof.EVIDENCE / 'paging215-focused-regression/summary.json'
    proof.require(proof.digest(retirement_log) == RETIREMENT_LOG_SHA, 'Preserved retirement log changed')
    validate_preserved_capture(retirement_summary.parent, RETIREMENT_SUMMARY_SHA,
                              RETIREMENT_TARGETS, RETIREMENT_FAILURES)
    validate_preserved_capture(retirement_regression.parent, RETIREMENT_REGRESSION_SHA,
                              RETIREMENT_REGRESSION_TARGETS, {}, expected_skips=6)
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    protected = {name: deepcopy(status[name]) for name in (
        'revision', 'source_tree', 'deliverable_artifacts', 'latest_tested_checkpoint',
        'latest_validation_binary', 'milestones')}
    entry = {
        'status': 'COMMAND_DISK_GRAPH_ORDINARY_ACTION_PAGING_NATIVE_PASS',
        'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
        'provenance': provenance, 'native_runs': runs, 'native_unique_cases': len(cases),
        'native_passed_cases': len(cases - skips), 'native_skipped_cases': len(skips),
        'native_targets': len(targets), 'required_executed_cases': len(REQUIRED_EXECUTED),
        'native_log': proof.link(log),
        'native_log_sha256': proof.digest(log),
        'preserved_failed_attempt': {
            'snapshot': 'paging214', 'log': proof.link(failed_log),
            'log_sha256': proof.digest(failed_log), 'summary': proof.link(failed_summary),
            'summary_sha256': proof.digest(failed_summary),
            'store_summary': proof.link(store_summary), 'store_summary_sha256': proof.digest(store_summary),
            'causes': [
                'The direct zero-target fixture waited for a new eviction transition even when asynchronous pressure had already made its value nonresident.',
                'Fresh SQL wrappers for the same stored generation created separate evaluator read scopes on repeated partial reevaluations, exhausting the unchanged external ownership cap.',
            ],
        },
        'preserved_retirement_failure': {
            'snapshot': 'paging215', 'log': proof.link(retirement_log),
            'log_sha256': proof.digest(retirement_log), 'summary': proof.link(retirement_summary),
            'summary_sha256': proof.digest(retirement_summary),
            'regression_summary': proof.link(retirement_regression),
            'regression_summary_sha256': proof.digest(retirement_regression),
            'observation': 'Both native late-consumer scenarios executed their actions but timed out on the external graph retirement fence. The other six targets passed; the aggregate Skyframe suite retained six declared skips.',
            'cause': 'A serial asynchronous owner-release handoff replaced a still-pending idle signal, abandoning the coordinator future already issued to command retirement.',
        },
        'implemented': [
            'The opt-in command disk graph admits its ordinary action pager, SQLite pending capacity and graph/opaque registry within one declared root before sync.',
            'Exact session ownership retains the pager across evaluator release and final observers. Native genrule fixtures require actual original payload collection, SQL descriptor restoration, late asynchronous reads and no producer replay.',
            'Session retirement claims one owner under its monitor, then waits for external cleanup, drains I/O, closes stores and refunds outside that monitor. A direct budget listener can reenter session accessors on the actual I/O thread.',
            'Serial asynchronous graph-owner releases keep the same pending completion signal until the whole drain settles. Failed drains settle the original signal; explicit retry and later independent release waves start new epochs.',
            'Completion-store admission closes before retirement; JDBC close failures retain the exact connection and ownership lock until successful retry. Real SQLite tests cover failures before and after physical close, failed initialization and concurrent close.',
            'Checked failed-open owners retain initialization and cleanup evidence. Command and legacy executor owners attach each resource before later initialization; partial construction and cleanup remain retryable.',
            'Descriptor-backed reads reuse one exact evaluator-local scope per consumer and stored generation, with graph authority and full immutable descriptor binding. Ordinary reference-identity lookup remains constant-time; independent consumers retain independent release ownership.',
            'The opt-in runfiles survey pre-admits four existing 8MiB workspaces as one 32MiB reservation from the same root. It reports initial admission failure explicitly and refunds only after active observations clear, including cancellation, replacement and reporting failures.',
        ],
        'limits': [
            'Only ordinary action values are integrated. Rich runfiles, package and native filegroup pagers remain rejected with the command disk graph.',
            'Graph keys and metadata still use a bounded strong opaque registry through command completion; this is not transitive graph serialization, cross-command semantic reuse or whole-heap reclamation.',
            'Declared reservations and structural caps do not measure transitive Java/JDBC/native memory or establish a memory plateau.',
            'The native late-consumer fixture explicitly evicts payloads under the default resident target; it does not establish a zero-target policy for every workload.',
            'Real JDBC failures are injected at the completion-store boundary. Legacy executor failed-open attachment is source-reviewed and covered by ordinary integration paths, without separate executor-level injected failure cases.',
            'Native result/cancellation/closure proofs are finite. The wider workloads, provider identity closure, resource-pressure matrix, cost accounting and remaining M0-M3 qualification gates remain open.',
            'The previous wide census remains incomplete at 22 of 23 observations due to one shared-workspace admission failure. The native survey reservation fix needs a fresh real-workload census; no paging admission limits were raised.',
            'Workload evidence remains attached to each recorded executable; previous binary results do not automatically qualify this source.',
        ],
        'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
    }
    status['post_checkpoint_prototypes']['command_disk_graph_action_paging'] = entry
    status['latest_source_revision'] = commit['revision']
    status['overall_status'] = ('INCOMPLETE: ordinary action paging and the command disk graph pass native integration and regression. '
        'Opaque graph ownership, full provider/runfiles closure, memory pressure and M0-M3 qualification remain open.')
    status['source_state'] = (f"Source {commit['revision']} is immutable {snapshot}: "
        f"{len(cases - skips)} native cases passed and {len(skips)} skipped across {len(targets)} targets. "
        'Ordinary action values can be restored through the command disk graph with joint declared admission and retryable ownership. '
        'Keys/metadata remain opaque; full graph persistence and native heap bounds remain unproved.')
    status['latest_evidence']['latest_source_commit'] = provenance['commit']
    status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
    status['validation_totals'].update(latest_incremental_source_unique_cases=len(cases),
        latest_incremental_source_executed_cases=len(cases - skips),
        latest_incremental_source_skipped_cases=len(skips), latest_full_native_targets=len(targets))
    assert all(status[name] == value for name, value in protected.items())
    with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
            prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
        temporary = proof.Path(stream.name)
        json.dump(status, stream, indent=2)
        stream.write('\n')
    assert proof.STATUS.read_bytes() == before
    os.replace(temporary, proof.STATUS)
    print(json.dumps({'snapshot': snapshot, 'revision': commit['revision'],
        'passed': len(cases - skips), 'skipped': len(skips), 'targets': len(targets),
        'qualification': 'M0_M3_INCOMPLETE'}))


if __name__ == '__main__':
    main()
