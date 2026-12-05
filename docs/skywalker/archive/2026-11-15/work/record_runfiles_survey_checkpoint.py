"""Record native bounded survey validation without widening milestone claims."""
from copy import deepcopy
import json
import os
import sys
import tempfile
import update_invocation_status as proof

snapshot, = sys.argv[1:]
commit, provenance = proof.validate_snapshot(snapshot)
runs, cases, skipped, targets = [], set(), set(), set()
for label in commit['validation']:
    run, identities, skips, names = proof.validate_run(label, commit)
    runs.append(run)
    cases.update(identities)
    skipped.update(skips)
    targets.update(names)
assert len(targets) == 115
assert {'lib/skyframe/SkyWalkerRunfilesShapeSurveyTest',
        'lib/skyframe/SkyWalkerActionPayloadDiagnosticsTest',
        'lib/buildtool/SkyWalkerActionPagingIntegrationTest',
        'lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest',
        'lib/buildtool/SkyWalkerCommandDiskGraphIntegrationTest',
        'lib/buildtool/SkyWalkerRequestRetirementIntegrationTest',
        'lib/skyframe/SkyWalkerEvaluatorRetirementIntegrationTest'} <= targets
log = proof.EVIDENCE / (snapshot + '-all-native.log')
assert 'Build completed successfully' in log.read_text() and '115 tests pass' in log.read_text()
failed = proof.EVIDENCE / 'paging209-focused-native.log'
assert 'DoNotMock' in failed.read_text() and 'FAILED TO BUILD' in failed.read_text()
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'source_tree', 'deliverable_artifacts', 'latest_tested_checkpoint',
    'latest_validation_binary', 'milestones')}
entry = {
    'status': 'BOUNDED_RUNFILES_SHAPE_SURVEY_NATIVE_PASS',
    'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
    'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(cases), 'native_passed_cases': len(cases - skipped),
    'native_skipped_cases': len(skipped), 'native_targets': len(targets),
    'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'prior_failed_attempts': [{
        'log': proof.link(failed), 'sha256': proof.digest(failed),
        'cause': 'The survey test mocked a DoNotMock future interface; replaced by an explicit throwing sentinel. Zero tests ran in the failed compile attempt.'}],
    'capture_corrections': [{
        'summary': proof.link(proof.EVIDENCE / (label + '/summary.json')),
        'summary_sha256': proof.digest(proof.EVIDENCE / (label + '/summary.json')),
        'cause': 'Root collector omitted the dedicated validation-state environment and found no XML in the old output base. A separately named v2 capture reads the actual passing run; no tests were rerun for this collection correction.'}
        for label in ('paging210-full-focused', 'paging210-full-regression')],
    'implemented': [
        'A separate default-off v3 survey observes original resident runfiles values before optional paging decisions; existing v2 unsupported accounting remains intact.',
        'An iterative identity-aware traversal records bounded entry, topology, path and outer-metadata-class summaries without flattening nested sets, constructing mappings or following stored futures.',
        'Explicit quotas, shared workspace reservations and summary reconciliation expose every truncation or skipped observation; no survey queue retains native values.',
        'Native cases cover wide 2000-file shapes, depth58, deeper shared aliases, cycles, opaque suppliers and stored futures, budget and concurrency pressure, cancellation, cleanup and command integration.',
    ],
    'limits': [
        'Native validation proves the survey protocol and bounded structural work; the real wide workload census has not yet run on this binary.',
        'Metadata interiors, artifact owners, options, roots and identity across separate survey records remain outside this census.',
        'The survey does not expand finite runfiles pager admission, prove complete serialization coverage, reclaim producer-owned trees or establish transitive heap bounds.',
        'The actual cgo, reuse and evaluator-campaign results remain bound to their separately recorded paging204 binary.',
        'Source/shared edits, newcomers, full wider closure and the M0-M3 qualification gates remain open.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['bounded_runfiles_shape_survey'] = entry
status['latest_source_revision'] = commit['revision']
status['overall_status'] = ('INCOMPLETE: bounded runfiles census instrumentation passes native regression; '
    'finite command disk graph, cgo/runfiles and twelve reuse cases have scoped evidence. '
    'Wide closure, edit/newcomer cohorts, transitive memory and M0-M3 qualification remain open.')
status['source_state'] = (f"Source {commit['revision']} is immutable {snapshot}: "
    f"{len(cases - skipped)} native cases passed and {len(skipped)} skipped across {len(targets)} targets. "
    'The default-off runfiles shape survey is ready for real wide-workload measurement. '
    'Survey validation does not establish wider paging, heap reclamation or M3 completion.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(cases),
    latest_incremental_source_executed_cases=len(cases - skipped),
    latest_incremental_source_skipped_cases=len(skipped), latest_full_native_targets=len(targets))
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'snapshot': snapshot, 'revision': commit['revision'],
    'passed': len(cases - skipped), 'skipped': len(skipped), 'targets': len(targets),
    'qualification': 'M0_M3_INCOMPLETE'}))
