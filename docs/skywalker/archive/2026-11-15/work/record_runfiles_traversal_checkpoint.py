"""Record native traversal and typed resolved-wrapper fixes after full regression."""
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
assert {'lib/skywalker/NativeRunfilesIdentityAdapterTest',
        'lib/skywalker/NativeRunfilesValueCodecTest',
        'lib/skyframe/SkyWalkerRunfilesShapeSurveyTest',
        'lib/skyframe/FileArtifactValueTest',
        'lib/buildtool/SkyWalkerActionPagingIntegrationTest',
        'lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest',
        'lib/skywalker/NativeRunfilesMappingIdentityTest'} <= targets
log = proof.EVIDENCE / (snapshot + '-all-native.log')
focused = proof.EVIDENCE / 'paging212-focused-native.log'
race_focused = proof.EVIDENCE / (snapshot + '-focused-native.log')
failed = proof.EVIDENCE / 'paging212-all-native.log'
assert 'Build completed successfully' in log.read_text() and '115 tests pass' in log.read_text()
assert '7 tests pass' in focused.read_text()
assert '2 tests pass' in race_focused.read_text()
assert '113 tests pass and 2 fail' in failed.read_text()
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'source_tree', 'deliverable_artifacts', 'latest_tested_checkpoint',
    'latest_validation_binary', 'milestones')}
entry = {
    'status': 'BOUNDED_RUNFILES_TRAVERSAL_AND_RESOLVED_CENSUS_NATIVE_PASS',
    'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
    'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(cases), 'native_passed_cases': len(cases - skipped),
    'native_skipped_cases': len(skipped), 'native_targets': len(targets),
    'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'focused_native_log': proof.link(focused), 'focused_native_log_sha256': proof.digest(focused),
    'race_fix_focused_native_log': proof.link(race_focused),
    'race_fix_focused_native_log_sha256': proof.digest(race_focused),
    'preserved_failed_regression': {
        'snapshot': 'paging212', 'log': proof.link(failed), 'log_sha256': proof.digest(failed),
        'captured_runs': [
            {'summary': proof.link(proof.EVIDENCE / name / 'summary.json'),
             'summary_sha256': proof.digest(proof.EVIDENCE / name / 'summary.json')}
            for name in ('paging212-full-focused-failed', 'paging212-full-regression-failed')],
        'cause': 'The stale-node reference test could observe an earlier COMMIT before the pending read was installed, then its cleanup masked the setup assertion. The standalone and aggregate targets both exposed this same fixture race.',
        'fix': 'Wait for COMMIT completion with the exact evaluator owner\'s pending read installed; preserve any setup failure as primary during reader cleanup. Production evaluator identity checks are unchanged.',
    },
    'implemented': [
        'Canonical slot publication transfers staged reservations by index and refunds the remaining entries in one linear pass outside the authority monitor.',
        'Identity traversal computes bottom-up subtree heights so a later deeper alias cannot evade the unchanged depth32 admission bound.',
        'Runfiles expansion uses a precharged fixed explicit stack and identity-aware gray/black state; actual suffix heights apply at every alias under the unchanged depth64, slot4096 and path-work bounds.',
        'A final native accessor exposes only the existing resolved-symlink delegate field, without calling its getters. The survey charges and classifies that edge; unknown delegates remain opaque.',
        'New native tests cover exact depth boundaries, deep shared aliases, cycles, partial reservation failure/refund, restoration identity, resolved-wrapper flattening and throwing foreign delegates.',
        'The concurrent stale-node fixture synchronizes on actual pending-read installation, preserving its original stale-node rejection assertions and exposing setup failures without cleanup masking.',
    ],
    'limits': [
        'The first real wide survey remains preserved as incomplete: all23 records had opaque resolved-wrapper boundaries, with zero skipped records and three exact upstream executable matches.',
        'A fresh complete wide census has not yet been obtained for this source. No finite paging cap or wider profile was increased in this checkpoint.',
        'Generic memoized native serialization retains its separately admitted recursion; only the structural runfiles expansion walk changed to explicit frames.',
        'The declared allocation/workspace accounting is not a transitive native-heap or whole-process memory measurement.',
        'Producer-owned runfiles trees, full provider identity closure, opaque graph pins, remaining workload cohorts and M0-M3 qualification remain open.',
        'Workload results remain bound to their explicitly recorded binaries and do not transfer automatically to this source checkpoint.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['runfiles_traversal_and_resolved_census'] = entry
status['latest_source_revision'] = commit['revision']
status['overall_status'] = ('INCOMPLETE: native traversal and resolved-wrapper census fixes pass full regression. '
    'The previous wide build matches all three upstream executables but its census is incomplete; '
    'full closure, transitive memory and M0-M3 qualification remain open.')
status['source_state'] = (f"Source {commit['revision']} is immutable {snapshot}: "
    f"{len(cases - skipped)} native cases passed and {len(skipped)} skipped across {len(targets)} targets. "
    'Actual DAG depth and linear reservation cleanup are validated. The bounded survey now follows '
    'exact native resolved-wrapper delegate edges; a new wide census and larger paging proof remain pending.')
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
