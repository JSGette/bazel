"""Record private materialized native publication without widening production admission."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
             ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
commit, provenance = proof.validate_snapshot('paging146')
runs, ids, skips = [], set(), set()
for label in commit['validation']:
    run, cases, skipped, _ = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
assert len(ids) == 251 and not skips
status['post_checkpoint_prototypes']['private_materialized_native_publication146'] = {
    'snapshot': 'paging146', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': 251, 'native_passed_cases': 251, 'native_skipped_cases': 0,
    'implemented': [
        'A fresh generation cell can retain its original private materialized wrapper after byte-exact validation against the pinned durable record. Binding precedes readiness, without a second decode.',
        'The finite native generation adapter admits store reads, input copies and streaming record comparison; native clear callbacks reuse the exact cell capability.',
        'Ten native targets pass251 cases. The11 native integration cases include exact original wrapper/provider identity, no-decode publication, initial owned clear before readiness, record mismatch and clearing between validation and binding.'
    ],
    'limits': [
        'The producer must own construction admission and keep the value private/quiescent until transfer. Prior escapes cannot be recovered or accounted retroactively.',
        'This is a component handoff, not an installed SkyFunction producer path. Consumer ownership migration, shared dependency/provider identities and complete graph coverage remain open.',
        'Declared admission does not establish all-owned heap bounds. Production pager/graph factories stay disabled; packaged executable and M0/M3 benchmark qualifications are unchanged.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: private original-wrapper publication passes scoped native validation; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging146: 251 scoped native cases passed. The last full suite at144 passed5112 unique cases with eight skipped across95 targets. Packaged executable and native95 timing-study provenance remain unchanged. Native producer/consumer integration, broader graph closure, all-owned memory and M3 benchmarks remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=251,
    latest_incremental_source_executed_cases=251, latest_incremental_source_skipped_cases=0)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'scoped_passed': 251, 'milestones_complete': False}))
