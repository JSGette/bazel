"""Record the verified graph/action bridge and preserved instrumentation HOLD."""
from copy import deepcopy
import hashlib
import json
import os
import tempfile
from pathlib import Path
import update_invocation_status as proof

commit, provenance = proof.validate_snapshot('paging62')
focused, ids, skips, _ = proof.validate_run('paging62-focused', commit)
regression, other_ids, other_skips, _ = proof.validate_run('paging62-regression', commit)
study_dir = proof.WORK / 'results/skywalker-m0/v2'
capture = proof.read_json(study_dir / 'capture.json')
for name, expected in capture['files_sha256'].items():
    assert proof.digest(proof.child(study_dir, name)) == expected
assessment = proof.read_json(study_dir / 'assessment.json')
assert capture['invocations'] == capture['successful_invocations'] == 52
assert assessment['status'] == 'HOLD' and assessment['M0_complete'] is False
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected_names = ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree')
protected = {key: deepcopy(status[key]) for key in protected_names}
unique, skipped = len(ids | other_ids), len(skips | other_skips)
status['post_checkpoint_prototypes']['native_graph_action_publication_bridge'] = {
    'snapshot': 'paging62', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SOURCE_COMPONENT_AND_NATIVE_REGRESSION_PASS; M0-M3 incomplete',
    'production_disk_graph_factory_wired': False,
    'focused_run': focused, 'regression_run': regression, 'provenance': provenance,
    'unique_cases': unique, 'executed_cases': unique - skipped, 'skipped_cases': skipped,
    'implemented': [
        'Prepared, installed and retiring descriptor journal connects native action pages to graph DONE rows, replacement and deletion.',
        'Bounded asynchronous ownership operations preserve independent reader pins, retry ambiguous cleanup and fence late generations.',
        'Persistent graph database UUID prevents two databases from aliasing owners through one pager, including distinct adapters.',
        'Native configured-action keys reconstruct full native/Starlark options without a live checksum map; original payloads can be collected before cold restore.',
        'Exact candidate retirement retries after owner deletion while preserving replacement, other-owner and reader-pin protections.',
        'Blocking compatibility reads wait outside the graph monitor and preserve checked corruption fencing.',
    ],
    'limits': [
        'No production graph factory or native evaluator publication hook selects this bridge.',
        'Full native package/provider/configuration/bootstrap/error/event closure and unclean restart recovery remain incomplete.',
        'Encoded record/operation bounds do not prove total dynamic Java/native memory admission.',
        'Packaged executable remains a6fbcd6e; no integrated M1-M3 gate or performance claim.',
    ],
    'performance_claim': False,
}
status['milestones']['M0']['instrumentation_study_v2'] = {
    'capture': proof.link(study_dir / 'capture.json'),
    'assessment': proof.link(study_dir / 'assessment.json'),
    'invocations': 52, 'successful_invocations': 52, 'pilot_blocks': 6, 'confirmation_blocks': 20,
    'status': 'HOLD', 'comparisons': assessment['comparisons'],
    'scope': assessment['scope'], 'performance_claim': False, 'M0_complete': False,
    'next': 'Fresh v3 registration for reduced-cost cgroup placement sampler; no v2 sample extension.',
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: native graph/action publication and cleanup validated; M0-M3 remain partial'
status['source_state'] = ('Source ' + commit['revision'] + ' validated in immutable paging62. '
    'Production graph closure, total memory admission, recovery and real-workload gates remain open. '
    'Packaged a6fbcd6e unchanged. Instrumentation v2 completed all52 runs; overhead HOLD.')
status['validation_totals'].update({
    'latest_source_focused_cases': focused['cases'], 'latest_source_broad_cases': regression['cases'],
    'latest_source_unique_junit_cases': unique, 'latest_source_unique_executed_cases': unique - skipped,
    'latest_source_focused_skipped_cases': focused['skipped_cases'],
    'latest_source_broad_skipped_cases': regression['skipped_cases'],
})
status['latest_evidence'].update({'latest_source_focused': focused['summary'],
    'latest_source_regression': regression['summary'], 'latest_source_commit': provenance['commit'],
    'instrumentation_v2': proof.link(study_dir / 'assessment.json')})
status['next_required_implementation'] = [
    'Complete native graph identity/value closure and asynchronous evaluator publication, then production factory integration.',
    'Prove all growing-state byte admission, 8/32/128MiB pressure, 1x/4x/16x memory and crash recovery.',
    'Qualify the lower-cost instrumentation path and remaining M0 attribution/timing endpoints.',
    'Run all pinned Go/cgo, normalizer and freshly registered wider Datadog cohorts with complete identity and storage evidence.',
]
status['next_slice_details'] = {'first_slice': 'Canonical identity versus diagnostic key representation; native source artifacts and package-boundary observations',
    'parallel_measurement': 'Fresh v3 reduced-cost observer registration',
    'remaining_gates': status['next_required_implementation'], 'all_milestones_partial': True, 'performance_claim': False}
for line in (
    'paging58-60 compile failures preserved: ignored cleanup Future, missing IOException import and ignored containsKey assertion. No stale XML treated as passing those snapshots.',
    'paging61 DiskGraph corruption regression preserved in paging61-focused; corrected compatibility read error fencing passes paging62.',
    'Instrumentation v1 stopped at pilot startup PID race; v2 completed52 invocations but simultaneous wall/CPU intervals hold qualification.',
):
    if line not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(line)
assert all(status[key] == protected[key] for key in protected_names)
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'unique': unique, 'executed': unique - skipped,
                  'skipped': skipped, 'instrumentation_status': 'HOLD', 'milestones_complete': False}))
