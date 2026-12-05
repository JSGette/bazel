"""Record validated alias forwarding and failed diagnostic honestly, without promoting M0-M3."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof

commit, provenance = proof.validate_snapshot('paging97')
runs, identities, skips = [], set(), set()
for label in commit['validation']:
    run, ids, skipped, _ = proof.validate_run(label, commit)
    runs.append(run)
    identities.update(ids)
    skips.update(skipped)
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in
             ('revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
status['post_checkpoint_prototypes']['configured_target_alias_forwarding'] = {
    'snapshot': 'paging97', 'source_revision': commit['revision'], 'source_committed': True,
    'status': 'SCOPED_NATIVE_VALIDATION_PASS', 'provenance': provenance, 'runs': runs,
    'unique_cases': len(identities), 'executed_cases': len(identities-skips), 'skipped_cases': len(skips),
    'validation_scope': 'Eight focused cases on97;101 regression cases on96, whose production source is identical. Full52-target95 proof remains separate.',
    'implemented': [
        'Exact configured-target delegate keys forward the existing resident-leased dependency reference, retaining native logical edges while avoiding decoded provider retention and alias registries.',
        'Alias publication acknowledges only its logical identity; canonical payload publication remains unique. Reference generation identity, readiness cancellation and retryable decoded-lease closure remain unchanged.',
        'Native dependency-only filegroup with real test-configuration trimming aliases remains DONE through original value/target/provider collection and one later hydration; no synchronous cold read or reevaluation.',
        'Focused 128/512/2048 fanout proof preserves one canonical publication and one hydration; this is operation-count evidence, not total memory admission.',
    ],
    'limits': ['Production configured-target serialization and disk alias descriptors remain open.',
               'Complete graph coverage, all growing-state admission, restart adoption/recovery and M3 workload gates remain open.'],
    'performance_claim': False,
}
binary = json.loads((proof.EVIDENCE / 'paging95-binary.json').read_text())
status['post_checkpoint_prototypes']['native_timing_binary95'] = {
    **binary, 'scope': 'Built/captured executable for instrumentation engineering; full delivery packaging gates not yet rerun.',
    'diagnostic': 'v4-preflight-1 native trace oracle passed51records/four sandbox actions and payload correlation; final harness accounting failed because ROLES was not exported. Original run remains failed.',
    'diagnostic_capture': str(proof.WORK / 'results/skywalker-m0/v4-preflight-1/capture.json'),
    'instrumentation_overhead_qualified': False,
}
status['latest_source_revision'] = commit['revision']
status['overall_status'] = 'INCOMPLETE: native configured-target aliases share one payload; M0-M3 remain partial'
status['source_state'] = ('Source ' + commit['revision'] + ' is immutable paging97 with109 scoped cases; full52-target95 validation remains separately recorded. Production CT/disk closure, memory admission, recovery and workload gates remain open.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities-skips), latest_incremental_source_skipped_cases=len(skips))
for failure in (
    'paging96 alias integration correctly rejected a fixture with only one canonical filegroup node. The97 fixture retains TestOptions on testonly consumers and forces native trimming aliases; assertion remains strict and passes.',
    'v4-preflight-1 build/native trace oracle succeeded but final accounting raised missing qualifier ROLES. Evidence remains failed, captured separately; exact empty leaked cgroups were recorded and retired without promoting their recovered counters.',
):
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
print(json.dumps({'revision': commit['revision'], 'cases': len(identities), 'milestones_complete': False}))
