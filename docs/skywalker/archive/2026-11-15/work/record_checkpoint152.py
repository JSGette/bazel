"""Record finite native configuration values in the experimental graph backend."""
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
commit, provenance = proof.validate_snapshot('paging152')
run, ids, skips, targets = proof.validate_run('paging152-focused', commit)
assert len(ids) == 57 and not skips and len(targets) == 6
status['post_checkpoint_prototypes']['finite_configuration_graph_values152'] = {
    'snapshot': 'paging152', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': [run],
    'native_unique_cases': 57, 'native_passed_cases': 57, 'native_skipped_cases': 0,
    'native_targets': 6,
    'implemented': [
        'The experimental graph composes all audited configuration fragment, option, detail, environment, directory and cached-event codecs in one finite admitted memo operation.',
        'A bounded envelope binds the schema, implementation and exact runtime directory/filesystem owner. Changed runtime bindings and incompatible records fail explicitly; native configurations have no generic serializer fallback.',
        'Six native targets pass 57 cases. The new six-case suite includes actual target/execution/trimmed configurations, malformed records, admission limits and explicit delegation for other supported value families.',
        'A SQLite graph closes, releases its original private configuration and every fragment, and reopens with a fresh codec using the same runtime binding. Completed state, version, direct dependency, reverse dependency and cached event survive without an evaluator or SkyFunctions.'
    ],
    'limits': [
        'This is physical recovery within the exact live runtime binding, not independent semantic reuse across process restarts.',
        'The caller still owns encoded buffers and must provide a quiescent source value. Structural codec admission is not all-owned heap measurement.',
        'Production graph factories remain disabled. Cross-page identity, native mutable producer/consumer integration, bounded final result collections and complete graph coverage remain open.',
        'Packaged executable, M0 timing qualifications and M3 benchmark qualifications are unchanged. Last full suite at149 passed 5127 cases with eight skipped across 95 targets; the collector now includes 96 targets.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: finite configuration graph records pass cold SQLite recovery tests; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging152: 57 scoped native cases passed across six targets. Last full suite at149 passed 5127 cases with eight skipped across 95 targets; the new suite expands the collector to 96 targets. Packaged executable and native95 timing-study provenance remain unchanged. Complete graph closure, cross-page lifetime/identity, bounded final results and M3 benchmarks remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary']]
status['validation_totals'].update(latest_incremental_source_unique_cases=57,
    latest_incremental_source_executed_cases=57, latest_incremental_source_skipped_cases=0)
failure = 'paging151 test target referenced a nonexistent configured_rule_class_provider BUILD label (and an unnecessary Scratch label). The152 fixture uses the existing analysis_core/testutil owners and completes all six selected native targets; the initial analysis-failure log is preserved.'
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
print(json.dumps({'revision': commit['revision'], 'scoped_passed': 57, 'milestones_complete': False}))
