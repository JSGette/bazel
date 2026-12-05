"""Record the committed bounded recovery slice without advancing M0-M3 or binary claims."""
import argparse
from copy import deepcopy
import json
import os
import tempfile
import update_invocation_status as proof

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('snapshot')
args = parser.parse_args()
commit, provenance = proof.validate_snapshot(args.snapshot)
runs, identities, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    identities.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(targets) == 105
assert {
    'skyframe/InvocationDependencyTest', 'skyframe/SkyframeTests',
    'lib/skyframe/ActionExecutionStateTest',
    'lib/skyframe/ActionExecutionRecoveryIntegrationTest',
    'lib/skyframe/rewinding/RewindingTest',
    'lib/skyframe/SkyWalkerRequestStoreTest',
    'lib/buildtool/SkyWalkerBuildIntegrationTest',
    'lib/skywalker/NativeRunfilesValueCodecTest',
} <= targets
assert 'lib/skywalker/NativeRunfilesIdentityObserverTest' not in targets
log = proof.EVIDENCE / (args.snapshot + '-all-native.log')
text = log.read_text()
assert 'Build completed successfully' in text and '105 tests pass' in text
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected_names = ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint',
                   'source_tree', 'milestones', 'latest_validation_binary')
protected = {name: deepcopy(status[name]) for name in protected_names}
entry = {
    'snapshot': args.snapshot, 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FULL_NATIVE_REGRESSION_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(identities), 'native_passed_cases': len(identities - skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'implemented': [
        'Native indirect action-input reads yield on physically cold payloads without changing the graph entry/version or recomputing the producer.',
        'An execution-loss attempt owns its original exception and execution context across a suspended recovery read and temporary discovery-state eviction. Terminal failures release the attempt and wake aliases.',
        'Invocation controllers can grant immutable finite rewind capabilities. Every explicit rewind graph is checked before mutation, including disconnected nodes. Protected automatic restarts abort through checked diagnostics.',
        'SkyWalker admits action-input recovery only for action execution, derived-artifact and artifact-nested-set keys; workspace-status and completion dependencies remain protected. Action listeners are rejected before discovery.',
        'The disabled runfiles codec supports exact local resolved-symlink metadata with bounded framing and no filesystem lookup for supported native values.',
    ],
    'limits': [
        'Discovery-phase lost-input recovery, target/test/aspect completion recovery and extra-action recovery remain outside this finite slice.',
        'Five separately captured manual runfiles identity tests still fail at their explicit identity gates. They are not counted as passing validation.',
        'Runfiles serialization remains disconnected from action paging; native cross-page aliases and whole-object reclamation are unresolved.',
        'Production disk graph activation, all growing native state admission, cross-command semantic reuse, complete native closure and remaining benchmark cohorts are open.',
        'This source result does not promote the packaged executable or transfer older workload/timing results to this revision.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['bounded_async_action_recovery'] = entry
status['latest_source_revision'] = commit['revision']
status['overall_status'] = (
    'INCOMPLETE: bounded asynchronous action-input recovery passes native regression; '
    'native graph/identity closure and M0-M3 qualification remain open')
status['source_state'] = (
    f"Source {commit['revision']} is immutable {args.snapshot}: {len(identities-skips)} native "
    f"cases passed and {len(skips)} skipped across {len(targets)} targets. "
    'Five additional manual runfiles identity counterexamples remain failing and separate. '
    'Validation and packaged binaries retain their existing provenance.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(
    latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities-skips),
    latest_incremental_source_skipped_cases=len(skips), latest_full_native_targets=len(targets))
failures = [
    'Recovery fixture paging183 failed analysis because run_shell does not accept unused_inputs_list. Paging184 used a generated executable with actions.run; physical cold reads and failed-read cleanup then passed, while successful rewind hit the invocation-controller prohibition.',
    'Paging185 manual runfiles observers reached five identity counterexamples: producer/tree aliases, overlapping providers, surviving child arrays and compact-log sharing. All five remain recorded as FAIL and excluded from the passing validation union.',
    'Paging186 bounded action-input recovery passed all three native recovery cases plus 49 invocation and nine request-store cases. The action-listener rejection assertion expected AbruptExitException but the harness returned OptionsParsingException directly; paging187 fixes only that assertion and its direct BUILD dependency.',
]
for failure in failures:
    if failure not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(failure)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'native_passed': len(identities-skips),
    'native_skipped': len(skips), 'targets': len(targets), 'milestones_complete': False}))
