"""Bind the full native regression and finite order campaign to their exact committed source."""
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile

from capture_m2_native_campaign import assess_junit, assess_rows
import update_invocation_status as proof

snapshot, = sys.argv[1:]
commit, provenance = proof.validate_snapshot(snapshot)
campaign_label = snapshot + '-campaign'
runs, identities, skipped, targets = [], set(), set(), set()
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
assert len(targets) == 108 and 'skyframe/InvocationDependencyCampaignTest' not in targets
assert {'skyframe/InvocationDependencyTest', 'skyframe/DiskBackedProcessableGraphTest',
        'skyframe/SkyframeTests'} <= targets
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
assert 'Build completed successfully' in log.read_text() and '108 tests pass' in log.read_text()
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree',
    'latest_validation_binary')}
milestone_statuses = {name: row['status'] for name, row in status['milestones'].items()}
entry = {
    'status': 'FULL_NATIVE_AND_FINITE_CAMPAIGN_PASS', 'snapshot': snapshot,
    'source_revision': commit['revision'], 'source_committed': True, 'provenance': provenance,
    'native_runs': runs, 'native_unique_cases': len(identities),
    'native_passed_cases': len(identities - skipped), 'native_skipped_cases': len(skipped),
    'native_targets': len(targets), 'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'campaign_junit': campaign_junit, 'campaign_raw': proof.link(raw / 'capture.json'),
    'campaign_raw_sha256': proof.digest(raw / 'capture.json'),
    'campaign': replayed,
    'implemented': [
        'Completed reverse-dependency retention is an explicit NodeEntry lifecycle capability, forwarded by decorators. Invocation retirement removes edges through the original observer wrapper only when its backend retains them.',
        'Disk-backed proxy capability queries require no native entry reconstruction or extra reservation.',
        'The fixed campaign executes 10000 seeds and 20000 native evaluations: 5000 edgeless cases and 2500 admitted descendant rewinds, with bounded graphs, receipt windows and fsync test ledgers.',
        'Native aliases, equal-but-distinct objects, producer counts, late cached consumers, cursor loss, gated asynchronous readiness and exact scope/lease retirement are asserted in the finite fixture.',
        'The original seed1 failure is preserved; the repaired snapshot passes the unchanged seeds, limits and timeouts without automatic retries.',
    ],
    'limits': [
        'The reference readiness gate retains its canonical payload; this campaign does not prove physical disk eviction or the complete Bazel provider closure.',
        'The fsync receipt ledger is a bounded test implementation, not a storage-backend benchmark.',
        'Whole-heap admission, fixed-shape memory plateau, production graph activation and broader M0-M3 workload/cache cohorts remain open.',
        'This checkpoint does not upgrade the separately identified validation or packaged binary.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['native_order_checkpoint'] = entry
campaign_entry = status['post_checkpoint_prototypes']['native_request_order_campaign']
assert campaign_entry['latest_attempt_snapshot'] == snapshot
attempt, = [row for row in campaign_entry['attempts'] if row['snapshot'] == snapshot]
attempt['source_commit'] = commit['revision']
status['latest_source_revision'] = commit['revision']
status['overall_status'] = ('INCOMPLETE: full native regression and the finite 10000-order evaluator '
                            'campaign pass; production paging closure and M0-M3 qualification remain open')
status['source_state'] = (f"Source {commit['revision']} is immutable {snapshot}: "
                         f"{len(identities-skipped)} native cases passed and {len(skipped)} skipped "
                         f"across {len(targets)} targets, plus a separate 10000-seed/20000-evaluation "
                         'native campaign. Runfiles production integration remains work in progress. '
                         'Validation and packaged binaries keep their separate provenance; M0-M3 remain incomplete.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [row['summary'] for row in runs] + [campaign_junit['summary']]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities-skipped),
    latest_incremental_source_skipped_cases=len(skipped), latest_full_native_targets=len(targets))
description = ('Finite 10000-seed/20000-evaluation native graph/request campaign passed, including '
               '5000 edgeless cases and 2500 rewinds; gated reference readiness is not physical paging.')
if description not in status['milestones']['M2']['passed']:
    status['milestones']['M2']['passed'].append(description)
status['milestones']['M2']['missing'] = [
    ('Integrated physical-paging graph/request coverage and fixed-shape memory plateau <=1.10; '
     'finite 10000-order evaluator campaign passed separately')
    if row == '10,000 native graph/request orders and integrated fixed-shape memory plateau <=1.10' else row
    for row in status['milestones']['M2']['missing']]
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
