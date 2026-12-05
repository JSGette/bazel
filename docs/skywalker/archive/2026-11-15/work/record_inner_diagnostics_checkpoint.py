"""Record focused inner-runfiles diagnostics evidence without changing milestone gates."""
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
runs, identities, skipped, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skips, names = proof.validate_run(label, commit)
    runs.append(run)
    identities.update(cases)
    skipped.update(skips)
    targets.update(names)
assert len(identities) == 58 and not skipped
assert targets == {
    'lib/skyframe/SkyWalkerActionPayloadDiagnosticsTest',
    'lib/buildtool/SkyWalkerActionPagingIntegrationTest',
    'lib/skywalker/NativeActionPublicationIntegrationTest',
    'lib/buildtool/SkyWalkerBuildIntegrationTest',
}
binary_path = proof.EVIDENCE / (args.snapshot + '-binary.json')
binary = proof.read_json(binary_path)
assert binary['revision'] == commit['revision'] and binary['snapshot'] == args.snapshot
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
entry = {
    'snapshot': args.snapshot, 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FOCUSED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(identities), 'native_passed_cases': len(identities),
    'native_skipped_cases': 0, 'native_targets': len(targets),
    'implemented': [
        'Optional runfiles inner diagnostics report exact parallel-array counts and native class/owner samples.',
        'NestedSet descriptors inspect only immediate shape; stored futures are never queried, awaited or flattened.',
        'The existing 64-record, 4096-escaped-character and shared eight-sample limits remain enforced.',
        'Eleven helper tests and three integration targets pass; diagnostics retain only bounded encoded text.',
    ],
    'limits': [
        'Diagnostics observe unsupported payloads; they do not activate the separate runfiles codec.',
        'The latest full native suite remains paging179: 5309 passed and eight skipped across 103 targets.',
        'Fresh workload evidence must name this validation binary separately from older cohorts.',
        'Native graph closure, cross-page identity, all growing state admission, async recovery and remaining M3 cohorts are open.',
    ],
    'performance_claim': False,
}
status['post_checkpoint_prototypes']['bounded_inner_action_diagnostics'] = entry
status['latest_source_revision'] = commit['revision']
status['latest_validation_binary'] = {
    **binary, 'evidence': proof.link(binary_path), 'evidence_sha256': proof.digest(binary_path)}
status['overall_status'] = 'INCOMPLETE: inner runfiles diagnostics pass focused native tests; M0-M3 remain partial'
status['source_state'] = (
    f"Source {commit['revision']} is immutable {args.snapshot}: 58 native cases passed across four targets. "
    'The latest full suite remains paging179 (5309 passed, eight skipped, 103 targets). '
    'The validation binary is separate from the packaged executable. Native graph closure, bounded '
    'growing state, recovery and remaining M3 cohorts are still open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities), latest_incremental_source_skipped_cases=0)
failure = ('paging180 failed to compile its diagnostics test because Error Prone forbids mocking '
    'ListenableFuture. The subsequent test-only fix uses an explicit implementation whose methods '
    'throw if inspected; no tests from the failed compile are counted as executed.')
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
print(json.dumps({'revision': commit['revision'], 'native_passed': len(identities),
    'targets': len(targets), 'milestones_complete': False}))
