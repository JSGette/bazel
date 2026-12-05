"""Record exact raw option snapshots in the finite configured-target envelope."""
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
commit, provenance = proof.validate_snapshot('paging160')
run, ids, skips, targets = proof.validate_run('paging160-focused', commit)
assert len(ids) == 64 and not skips and len(targets) == 5
status['post_checkpoint_prototypes']['configured_target_option_snapshots160'] = {
    'snapshot': 'paging160', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': [run],
    'native_unique_cases': 64, 'native_passed_cases': 64, 'native_skipped_cases': 0,
    'native_targets': 5,
    'implemented': [
        'The finite local filegroup envelope v3 uses raw-options snapshot mode and a fresh admitted identity domain per operation; v2 records reject before body decoding.',
        'Cold restoration after original option/key/list collection preserves a shared list occurrence across two native option fields, including its mutable or immutable container family.',
        'Unsupported option container implementations reject explicitly, and a fresh supported operation still succeeds after that refusal.',
        'Five native targets pass 64 cases, including native configured-target mutation and read-scope integration with the new envelope.'
    ],
    'limits': [
        'The envelope still supports its declared finite filegroup/provider subset. Native key interners retain their ordinary representative selection; cross-page identity is not proved.',
        'Producer admission, production graph/pager activation, bounded final result storage, all-owned heap accounting and complete graph closure remain open.',
        'Last full suite at157 passed 5145 cases with eight skipped across 97 targets. Packaged executable, M0 timing-study provenance and M3 workload qualifications are unchanged.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: mutable read ownership and configured-target option snapshots pass scoped tests; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging160: 64 scoped native cases passed across five targets. Last full suite at157 passed 5145 cases with eight skipped across 97 targets. Packaged executable and native95 timing-study provenance remain unchanged. Production producer integration, cross-page identity, bounded final results, complete graph closure and M3 benchmarks remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary']]
status['validation_totals'].update(latest_incremental_source_unique_cases=64,
    latest_incremental_source_executed_cases=64, latest_incremental_source_skipped_cases=0)
failure = 'paging159 fixture inferred the native lookup key as ActionLookupKey while declaring a ConfiguredTargetKey weak reference;160 adds the explicit known-subtype cast. The failed compile log is preserved.'
if failure not in status['prior_failures_preserved']:
    status['prior_failures_preserved'].append(failure)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'scoped_passed': 64, 'milestones_complete': False}))
