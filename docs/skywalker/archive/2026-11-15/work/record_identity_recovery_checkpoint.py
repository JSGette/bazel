"""Record a verified source checkpoint; preserve milestone and executable provenance."""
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
assert len(targets) == 106
assert {'lib/skywalker/NativeRunfilesIdentityAdapterTest',
        'lib/skywalker/SkyWalkerActionValuePagerTest',
        'lib/buildtool/SkyWalkerActionPagingIntegrationTest',
        'lib/skyframe/ActionExecutionRecoveryIntegrationTest',
        'lib/skywalker/SkyWalkerNativeTimingRecorderTest',
        'lib/skywalker/SkyWalkerNativeTimingIntegrationTest',
        'skyframe/SkyframeTests'} <= targets
assert any(name.endswith('.ValuePublicationTest') for name, _ in identities)
assert 'lib/skywalker/NativeRunfilesIdentityObserverTest' not in targets
log = proof.EVIDENCE / (args.snapshot + '-all-native.log')
assert 'Build completed successfully' in log.read_text()
assert '106 tests pass' in log.read_text()
python_log = proof.EVIDENCE / (args.snapshot + '-python-harness.log')
assert 'Ran 62 tests' in python_log.read_text() and '\nOK\n' in python_log.read_text()
assert python_log.read_text().rstrip().endswith('OK')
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
    'python_harness_log': proof.link(python_log),
    'python_harness_log_sha256': proof.digest(python_log), 'python_harness_cases': 62,
    'implemented': [
        'A standalone finite weak identity adapter preserves native runfiles trees, shared arrays and cross-page aliases after collection. The adapter is disconnected from production paging.',
        'Unresolved symlink action outputs use exact native artifact/metadata classes, bounded target text and native digest validation. Native serialization restores them without accessing the filesystem; the schema namespace is version 4.',
        'Discovery-phase lost-input exceptions and physical owners survive temporary discovery-state eviction without retaining an already closed discovery context. Native tests exercise physically cold asynchronous recovery and failed-read cleanup.',
        'Timing protocol version 2 records accepted action results and successfully committed graph values separately; the strict v5 reader joins identities without quadratic scans.',
        'The normalizer warm-cache validator is self-contained in the repository; the bounded streaming wide-log parser remains a separately tested contingency.',
    ],
    'limits': [
        'The adapter requires mapping cache disabled, an existing artifact union and finite page/slot/file limits. Large wide-workload trees and separately retained metadata proxies remain outside its support.',
        'Discovery fixtures explicitly release their generation-owned producer lease before forcing eviction. They do not prove automatic retirement of every production recovery lease.',
        'The manual codec-only observer remains five captured identity counterexamples, excluded from passing regression. Adapter success does not make serialization alone identity preserving.',
        'Timing events describe requested action nodes, including aliases and cache hits, not physical executions or durable storage commits. The new protocol has no transferred A/A qualification.',
        'Production disk graph activation, all growing native state admission, complete native closure, cross-command semantic reuse and remaining benchmark cohorts are open.',
        'Declared structural reservations and post-decode metadata checks do not bound the entire native heap.',
        'Source validation does not promote an executable or transfer earlier workload results to this revision.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['bounded_identity_symlink_discovery'] = entry
status['latest_source_revision'] = commit['revision']
status['overall_status'] = (
    'INCOMPLETE: bounded runfiles identity, symlink paging and discovery recovery pass native '
    'regression; production graph/identity closure and M0-M3 qualification remain open')
status['source_state'] = (
    f"Source {commit['revision']} is immutable {args.snapshot}: {len(identities-skips)} native "
    f"cases passed and {len(skips)} skipped across {len(targets)} targets; 62 Python harness cases passed. "
    'Standalone runfiles identity remains separate from production paging. '
    'Validation and packaged binaries retain their existing provenance.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(
    latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities-skips),
    latest_incremental_source_skipped_cases=len(skips), latest_full_native_targets=len(targets))
for failure in [
    'Paging188 harness initially lacked a repository-local warm validator import. Paging189 makes the validator self-contained; all 62 harness cases pass.',
    'Paging189 discovery recovery fixtures rejected source inputs because allowedFileTypes() meant no allowed files. Paging190 corrected the fixture rule type but real eviction still failed on its own retained producer lease.',
    'Paging190 discovery fixtures exposed a retained generation-owned consumer pin. Paging191 explicitly releases that pin after dropping temporary discovery state, and both physical-eviction recovery tests pass.',
]:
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
                  'native_skipped': len(skips), 'targets': len(targets),
                  'python_harness_cases': 62, 'milestones_complete': False}))
