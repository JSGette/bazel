"""Record strict finite configuration keys without promoting graph factories or benchmarks."""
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
commit, provenance = proof.validate_snapshot('paging150')
run, ids, skips, targets = proof.validate_run('paging150-focused', commit)
assert len(ids) == 80 and not skips and len(targets) == 8
status['post_checkpoint_prototypes']['finite_configuration_graph_keys150'] = {
    'snapshot': 'paging150', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': [run],
    'native_unique_cases': 80, 'native_passed_cases': 80, 'native_skipped_cases': 0,
    'native_targets': 8,
    'implemented': [
        'Native action, configured-target and configuration key representatives use an explicit finite option schema, snapshot-mode audited codecs and fresh structural admission for every operation. The automatic registry path is removed.',
        'Input-body copies are admitted before allocation. The v4 key envelope rejects v3 bytes, schema/runtime mismatches, unsupported fragments and operation limits; native checksum-based equality identities are preserved.',
        'Eight native targets pass 80 cases, including restoration of every registered option fragment after original objects are collected, sharing-sensitive equal keys, and composed artifact/traversal/repository records.'
    ],
    'limits': [
        'Snapshot-mode option limitations, native interner ownership and all-owned heap accounting remain open. The graph factory is not enabled in production.',
        'This migrates key representatives, not the remaining complete graph value closure, final result catalog or production mutable-value pager.',
        'The last full suite at149 passed 5127 unique cases with eight skipped across 95 targets. Packaged executable, M0 timing qualifications and M3 benchmark qualifications are unchanged.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: finite native configuration graph keys pass scoped validation; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging150: 80 scoped native cases passed across eight targets. The last full suite at149 passed 5127 unique cases with eight skipped across 95 targets. Packaged executable and native95 timing-study provenance remain unchanged. Production graph integration, bounded final results, complete value closure and M3 benchmarks remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary']]
status['validation_totals'].update(latest_incremental_source_unique_cases=80,
    latest_incremental_source_executed_cases=80, latest_incremental_source_skipped_cases=0)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'scoped_passed': 80, 'milestones_complete': False}))
