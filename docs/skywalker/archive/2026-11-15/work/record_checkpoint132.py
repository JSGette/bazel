"""Record committed Cpp/Apple and configuration auxiliary proof without binary promotion."""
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
specs = [
    ('paging131', 'materialized_cpp_apple131', 104,
     ['Exact 17-field Cpp and 12-field Apple snapshots preserve cached lists, derived flags, profile paths, CPU defaults and native options occurrences.',
      'Strict options v5 adds finite DottedVersion/Option memo codecs preserving original version text and shared versus equal-distinct wrappers.',
      'Nine native targets pass 104 cases, including native behavior, current-option divergence, GC, malformed records and admission limits.'],
     ['Twelve default fragment families are covered in this committed slice; Java and full BuildConfigurationValue remain outside it.']),
    ('paging132', 'materialized_configuration_auxiliary132', 97,
     ['Exact seven-field OutputDirectories restoration retains all four raw roots, cached merge flag and mnemonic with the supplied BlazeDirectories runtime.',
      'Finite FeatureSet and CommandLineLimits codecs preserve set occurrences/order, full native signed range and canonical EMPTY/UNLIMITED constants.',
      'Six native targets pass 97 cases, including 59 BuildConfigurationValue and eight FeatureSet regressions.'],
     ['The enclosing envelope must bind the exact BlazeDirectories/filesystem/OS/implementation runtime. Unknown feature comparators and overlapping on/off sets reject.']),
]
for snapshot, key, expected, implemented, limits in specs:
    commit, provenance = proof.validate_snapshot(snapshot)
    runs, ids, skips = [], set(), set()
    for label in commit['validation']:
        run, cases, skipped, _ = proof.validate_run(label, commit)
        runs.append(run)
        ids.update(cases)
        skips.update(skipped)
    assert len(ids) == expected and not skips
    status['post_checkpoint_prototypes'][key] = {
        'snapshot': snapshot, 'source_revision': commit['revision'], 'source_committed': True,
        'status': 'SCOPED_NATIVE_PASS', 'provenance': provenance, 'native_runs': runs,
        'native_unique_cases': len(ids), 'native_passed_cases': len(ids), 'native_skipped_cases': 0,
        'implemented': implemented,
        'limits': limits + ['This is opt-in local configuration closure. Full BCV, native global interners, cross-page canonical ownership, all-owned memory and production paging remain open.'],
        'performance_claim': False,
    }
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: twelve fragment families and configuration auxiliaries pass scoped validation; M0-M3 remain partial'
status['source_state'] = (f"Source {commit['revision']} is immutable paging132: 97 scoped native cases passed; preceding Cpp/Apple131 passed104. Last full native suite at124 passed4047 with seven skipped across73 targets. Packaged executable and native95 timing-study provenance are unchanged. Full graph coverage, all-owned memory, recovery and M3 workload gates remain open.")
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(ids),
    latest_incremental_source_executed_cases=len(ids), latest_incremental_source_skipped_cases=0)
failure = 'paging132 initial validation named nonexistent BuildConfigurationTest and ran no tests. The corrected native2 invocation used BuildConfigurationValueTest and FeatureSetTest; all six targets passed.'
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
print(json.dumps({'revision': commit['revision'], 'scoped_passed': len(ids), 'milestones_complete': False}))
