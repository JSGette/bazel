"""Record the exact materialized Platform/Android checkpoint without promoting a binary."""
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
commit, provenance = proof.validate_snapshot('paging130')
runs, ids, skips = [], set(), set()
for label in commit['validation']:
    run, cases, skipped, _ = proof.validate_run(label, commit)
    runs.append(run)
    ids.update(cases)
    skips.update(skipped)
assert len(ids) == 123 and not skips
status['post_checkpoint_prototypes']['materialized_platform_android130'] = {
    'snapshot': 'paging130', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': 123, 'native_passed_cases': 123, 'native_skipped_cases': 0,
    'implemented': [
        'Exact five-field Platform and 22-field Android snapshots preserve native cached observations independently of subsequently mutated options.',
        'Strict options v4 preserves finite RegexFilter occurrences in the common memo, including original spelling and bounded pattern inputs without a global interner.',
        'Twelve native targets pass 123 cases covering fragment behavior, shared/equal-distinct objects, native copies, GC, malformed input, admission limits and options regressions.'
    ],
    'limits': [
        'Ten of the 13 default native fragment families have tested opt-in codecs. Cpp, Java and Apple remain outside this committed slice; full BuildConfigurationValue is not restored.',
        'This is local memo closure only. Native interners, all-owned memory, cross-page canonical ownership, production pager activation and M3 workload gates remain open.'
    ],
    'performance_claim': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: materialized Platform and Android fragments pass scoped validation; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging130: 123 scoped native cases passed across 12 targets. The last full suite at124 passed 4047 cases with seven skipped across 73 targets. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=123,
    latest_incremental_source_executed_cases=123, latest_incremental_source_skipped_cases=0)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                 prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'scoped_passed': 123, 'milestones_complete': False}))
