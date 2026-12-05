"""Record the finite production runfiles hook without promoting milestone completion."""
from copy import deepcopy
import json
import os
from pathlib import Path
import sys
import tempfile

from capture_m2_native_campaign import assess_junit, assess_rows
import update_invocation_status as proof


snapshot, = sys.argv[1:]
commit, provenance = proof.validate_snapshot(snapshot)
runs, identities, skipped, targets = [], set(), set(), set()
campaign_label = snapshot + '-campaign'
for label in commit['validation']:
    run, cases, skips, names = proof.validate_run(label, commit)
    if label == campaign_label:
        campaign_junit = run
        assert names == {'skyframe/InvocationDependencyCampaignTest'} and len(cases) == 1 and not skips
    else:
        runs.append(run)
        identities.update(cases)
        skipped.update(skips)
        targets.update(names)
assert len(targets) == 111
assert {'lib/skywalker/SkyWalkerRunfilesValuePagerTest',
        'lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest',
        'skyframe/SkyValueReferenceTest', 'skyframe/DiskBackedProcessableGraphTest',
        'skyframe/SkyframeTests', 'lib/skyframe/FileArtifactValueTest'} <= targets
raw = proof.EVIDENCE / (snapshot + '-campaign-raw')
capture = proof.read_json(raw / 'capture.json')
for name, pin in capture['files'].items():
    path = proof.child(raw, name)
    assert path.stat().st_size == pin['bytes'] and proof.digest(path) == pin['sha256']
assessment = proof.read_json(raw / 'assessment.json')
replayed = assess_rows(raw / 'outputs/native-invocation-campaign.jsonl')
assert assessment['status'] == 'FINITE_NATIVE_CAMPAIGN_PASS' and replayed['status'] == 'PASS'
assert assess_junit(raw / 'test.xml', proof.read_json(raw / 'command.json'))
assert assessment['command_returncode'] == 0 and assessment['junit_pass']
assert proof.digest(raw / 'snapshot.json') == provenance['manifest_sha256']
for field in ('completed_cases', 'completed_evaluations', 'edgeless_cases', 'rewind_cases', 'seed_rows_sha256'):
    assert assessment[field] == replayed[field]
log = proof.EVIDENCE / (snapshot + '-all-native.log')
assert 'Build completed successfully' in log.read_text() and '111 tests pass' in log.read_text()
failure_summary = proof.EVIDENCE / 'paging199-focused/summary.json'
assert any(row['failed_testcases'] > 0 for row in proof.read_json(failure_summary)['targets'])
attempts = [{'snapshot': 'paging199', 'status': 'NATIVE_INTEGRATION_FAILURE',
             'evidence': proof.link(failure_summary), 'sha256': proof.digest(failure_summary),
             'cause': 'Fresh observer wrappers around the same graph node failed the pending-result pointer identity check.'}]
gate_summary = proof.EVIDENCE / 'paging202-focused/summary.json'
assert any(row['failed_testcases'] > 0 for row in proof.read_json(gate_summary)['targets'])
attempts.append({'snapshot': 'paging202', 'status': 'NATIVE_INTEGRATION_GATE_FAILURE',
                 'evidence': proof.link(gate_summary), 'sha256': proof.digest(gate_summary),
                 'cause': 'Late consumer completed but the fixture did not observe the required asynchronous suspension.'})
for label, cause in [('paging200', 'Fixture called getKey on the NodeEntry interface.'),
                     ('paging201', 'Disk fixture directly invoked a ForOverride wrapper method.')]:
    path = proof.EVIDENCE / (label + '-focused-native.log')
    assert 'FAILED TO BUILD' in path.read_text()
    attempts.append({'snapshot': label, 'status': 'FIXTURE_COMPILE_FAILURE',
                     'log': proof.link(path), 'sha256': proof.digest(path), 'cause': cause})
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree',
    'latest_validation_binary')}
milestone_statuses = {name: row['status'] for name, row in status['milestones'].items()}
entry = {
    'status': 'FINITE_PRODUCTION_NATIVE_PASS', 'snapshot': snapshot,
    'source_revision': commit['revision'], 'source_committed': True, 'provenance': provenance,
    'native_runs': runs, 'native_unique_cases': len(identities),
    'native_passed_cases': len(identities - skipped), 'native_skipped_cases': len(skipped),
    'native_targets': len(targets), 'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'campaign_junit': campaign_junit, 'campaign_raw': proof.link(raw / 'capture.json'),
    'campaign_raw_sha256': proof.digest(raw / 'capture.json'), 'campaign': replayed,
    'prior_failed_attempts': attempts,
    'implemented': [
        'Opt-in finite Runfiles action-value paging uses the shared 192 MiB admission root, bounded identity authority and typed action publication owners.',
        'Initial rich values remain privately pinned until identity admission and durable publication complete; native evaluation suspends without producer reentry.',
        'Restoration preserves live producer tree, metadata proxy, artifacts, nested-set aliases and shared mapping-cache identity within the unchanged finite limits.',
        'Node incarnation identity is explicit and forwarded through decorators; fresh wrappers are accepted while deleted/recreated same-key nodes remain rejected.',
        'Native integration forces envelope and rich-value collection, suspends a late consumer, restores the value and verifies one producer plus reuse by the real Merkle cache.',
        'Runfiles codec v3 restores exact unresolved-symlink artifacts and native metadata without filesystem access, validating typed pairing and the native target digest before publication.',
    ],
    'limits': [
        'Finite profile remains opt-in: at most 16 files, 64 nodes, 256 edges and depth 32 per admitted value, with 16 live pages and 256 weak partitions.',
        'The native producer action retains its runfiles tree; envelope/rich-value reclamation does not establish whole-tree or whole-heap reclamation.',
        'Rich runfiles disk-graph transport is explicitly unsupported pending graph-owned identity leases; production graph factory activation is still open.',
        'Unresolved-input native consumers pass separately; real cgo and wide workload reruns, larger runfiles admission, complete provider closure, cache/edit cohorts and memory plateau remain open.',
        'The rerun order campaign gates readiness without physical disk paging; no performance or milestone completion claim follows.',
        'This checkpoint does not upgrade the separately identified validation or packaged binary.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['finite_runfiles_production_hook'] = entry
campaign_entry = status['post_checkpoint_prototypes']['native_request_order_campaign']
assert campaign_entry['latest_attempt_snapshot'] == snapshot
attempt, = [row for row in campaign_entry['attempts'] if row['snapshot'] == snapshot]
attempt['source_commit'] = commit['revision']
status['latest_source_revision'] = commit['revision']
status['overall_status'] = ('INCOMPLETE: finite production runfiles paging passes native integration, '
                            'full regression and the unchanged evaluator campaign; M0-M3 qualification remains open')
status['source_state'] = (f"Source {commit['revision']} is immutable {snapshot}: "
                         f"{len(identities-skipped)} native cases passed and {len(skipped)} skipped "
                         f"across {len(targets)} targets, plus 10000 native request orders. "
                         'Finite production runfiles paging passes native integration; fresh real-workload '
                         'validation and broader closure remain open. Binary provenance is separate.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [row['summary'] for row in runs] + [campaign_junit['summary']]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities-skipped),
    latest_incremental_source_skipped_cases=len(skipped), latest_full_native_targets=len(targets))
description = ('Opt-in finite production Runfiles action-value paging passes native late-consumer, '
               'physical envelope/rich-value eviction and real Merkle identity/cache integration; '
               'producer-owned tree and larger shapes remain outside the reclamation proof.')
if description not in status['milestones']['M3']['passed']:
    status['milestones']['M3']['passed'].append(description)
assert all(status[name] == value for name, value in protected.items())
assert milestone_statuses == {name: row['status'] for name, row in status['milestones'].items()}
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'passed': len(identities-skipped),
                  'skipped': len(skipped), 'targets': len(targets),
                  'campaign_seeds': replayed['completed_cases'], 'qualification': 'M0_M3_INCOMPLETE'}))
