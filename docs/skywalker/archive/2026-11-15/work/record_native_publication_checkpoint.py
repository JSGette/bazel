"""Record the tested native publication checkpoint without advancing milestone or binary claims."""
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
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
             ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
commit, provenance = proof.validate_snapshot(args.snapshot)
runs, ids, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(targets) == 103 and len(skips) == 8
assert {
    'skyframe/InvocationDependencyTest', 'skyframe/SkyframeTests',
    'lib/skyframe/IncrementalArtifactConflictFinderTest',
    'lib/skyframe/ActionLookupValuesTraversalTest',
    'lib/buildtool/SkyWalkerNativeFilegroupPublishingIntegrationTest',
    'lib/skywalker/NativeConfiguredTargetPublisherTest',
    'lib/skywalker/SkyWalkerActionValuePagerTest',
    'lib/skywalker/NativeRunfilesValueCodecTest',
} <= targets
log = proof.EVIDENCE / (args.snapshot + '-all-native.log')
text = log.read_text()
assert 'Build completed successfully' in text and '103 tests pass' in text
checkpoint = {
    'snapshot': args.snapshot, 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'FULL_NATIVE_REGRESSION_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(ids), 'native_passed_cases': len(ids-skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'implemented': [
        'Off-by-default native filegroup publication reserves a finite ticket before the rule factory, durably writes the result, and hands the exact original value to its initial owned publication. Unsupported admitted payloads fail without an ordinary-value fallback.',
        'Scoped conflict and metrics consumers acquire ownership and release action-free filegroup payloads without retaining decoded aliases. Scoped action-bearing values remain explicitly unsupported at these consumers.',
        'State-machine lookups retire completed callbacks once across asynchronous payload waits and interruptions; unresolved entries compact in linear time.',
        'Invocation completion retirement supports actual nonincremental nodes, including cursor eviction, cached/uncached sibling progress and error propagation.',
        'Action payload format v3 admits exact ConstantMetadataArtifact and native resolved-symlink metadata with a provably local regular delegate. Native tests preserve owner/shareability, paths, proxies and malformed-input rejection.',
        'A separate disabled runfiles serializer preserves finite native fields and within-record DAG/symlink identities under declared bounds. It has no production pager hookup.'
    ],
    'limits': [
        'The native filegroup publisher creates an isolated evaluator/store for each command; cross-command retained graph reuse is not implemented by this path.',
        'Declared publication/codec bounds do not account for all native factory allocations, graph descriptors, interners, final result collections or escaped aliases.',
        'The runfiles serializer is a serialization prerequisite only. Real runfiles inner-closure coverage, cross-page identity and original-payload reclamation remain unproven.',
        'Actual cgo/runfiles replay has not yet demonstrated removal of the five previously observed action-payload rejections on this source.',
        'The packaged executable and prior f862/289f7ffe real-workload validation evidence retain their original provenance. No binary promotion, performance improvement or M0-M3 completion follows from this suite.',
        'Production disk graph activation, broad native semantic closure, synchronous indirect-input recovery reads and the remaining M3 cohort/cost matrix remain open.'
    ],
    'performance_claim': False,
}
status['post_checkpoint_prototypes']['native_publication_and_action_payloads'] = checkpoint
status['latest_source_revision'] = commit['revision']
status['overall_status'] = (
    'INCOMPLETE: finite native filegroup publication and expanded action payloads pass full native regression; '
    'runfiles ownership, graph closure and M0-M3 qualification remain open')
status['source_state'] = (
    f"Source {commit['revision']} is immutable {args.snapshot}: {len(ids-skips)} native cases passed, "
    f"{len(skips)} skipped across {len(targets)} targets. Native publisher remains optional and "
    'runfiles codec remains disabled. Packaged executable and prior workload/timing provenance are unchanged.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids-skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
failures = [
    'Native publication snapshots 165/166 exposed fixture BUILD/API compile errors; 167 exposed repeated state-machine callbacks and borrowed conflict reads; 168 reproduced all six callback regressions before 169 fixed them. All failing logs/XML remain preserved.',
    'Snapshot 170 exposed borrowed analysis-metrics reads. 171 lacked a direct BUILD dependency; 172 then passed the original eight publisher scenarios but its added nonincremental scenario exposed invocation edge-retirement assumptions. 176 exposed an interface compile error; 177 fixed that and its 41 invocation cases passed.',
    'Disabled runfiles prerequisite 175 exposed 17 shadowed helper calls; 177 production compiled but the test had a generic-inference compile error. These logs remain preserved, with no stale XML attributed to failed builds.',
    'Runfiles prerequisite 178 passed 11 of 12 cases; its remaining assertion incorrectly equated the artifact shareability policy with its generating action policy. 179 preserves both native policies explicitly without changing production semantics.'
]
for failure in failures:
    if failure not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(failure)
warm = proof.WORK / 'results/skywalker-m3-normalizer-warm/f862b1ba-v1/six-case-materialization-observations.json'
warm_record = json.loads(warm.read_text())
assert warm_record['all_registered_cases_pass'] and len(warm_record['cases']) == 6
status['post_checkpoint_prototypes']['warm_normalizer_materialization_f862_v1'] = {
    'status': 'SIX_REGISTERED_TOPLEVEL_MATERIALIZATION_CASES_PASS',
    'record': proof.link(warm), 'record_sha256': proof.digest(warm),
    'validation_candidate': warm_record['validation_candidate'],
    'scope': warm_record['scope'], 'qualification': 'M3_HOLD', 'performance_claim': False,
    'not_proven': warm_record['not_proven'],
}
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'native_passed': len(ids-skips),
    'native_skipped': len(skips), 'targets': len(targets), 'milestones_complete': False}))
