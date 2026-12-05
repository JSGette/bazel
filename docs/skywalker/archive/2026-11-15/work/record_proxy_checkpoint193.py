"""Record incremental native identity proofs and their separate validation executable."""
from copy import deepcopy
import json
import os
import tempfile
import update_invocation_status as proof

snapshot = 'paging193'
commit, provenance = proof.validate_snapshot(snapshot)
runs, identities, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    identities.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(identities) == 450 and not skips
assert targets == {'lib/skywalker/NativeRunfilesIdentityAdapterTest',
                   'lib/skywalker/NativeRunfilesMetadataIdentityTest',
                   'lib/skywalker/NativeRunfilesValueCodecTest',
                   'lib/actions/ActionsTests', 'lib/analysis/RunfilesTest'}
binary_path = proof.EVIDENCE / (snapshot + '-binary.json')
binary = proof.read_json(binary_path)
assert binary['revision'] == commit['revision'] and binary['snapshot'] == snapshot
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree', 'milestones')}
full = status['post_checkpoint_prototypes']['bounded_identity_symlink_discovery']
assert full['snapshot'] == 'paging191' and full['native_targets'] == 106
entry = {
    'status': 'FOCUSED_NATIVE_PASS', 'snapshot': snapshot,
    'source_revision': commit['revision'], 'source_committed': True,
    'provenance': provenance, 'native_runs': runs, 'native_unique_cases': 450,
    'native_passed_cases': 450, 'native_skipped_cases': 0, 'native_targets': 5,
    'implemented': [
        'A bounded weak metadata-proxy partition preserves the actual native Merkle cache key after original envelope/rich/tree collection. The native observer records one upload with the adapter versus two with serialization alone, with equal Merkle digests.',
        'Publication validates the original computed proxy against bounded native reconstruction before admitting a descriptor; restore checks live proxies before reuse and commit, including retained-parent shortcuts.',
        'A validated immutable native copy seam reuses canonical metadata without another digest/mapping computation; generated AutoCodec wire semantics remain unchanged.',
        'Native trees can share a small cache cell with only a weak mapping reference. Five tests cover later creation, later replacement, tree/map collection, concurrent computation and cache-disabled rejection.',
    ],
    'limits': [
        'The standalone adapter still rejects mapping-cache-enabled trees and all shapes outside its existing finite limits. Production paging remains disconnected.',
        'The native cache-cell seam requires external generation, semantic-map and canonical-artifact authentication; it does not supply that authority itself.',
        'Native fields and escaped maps must not be concurrently mutated during an admitted operation.',
        'Declared structural workspace and weak-slot reservations do not establish an entire native-heap bound.',
        'The latest full regression is paging191: 5790 passed, 32 skipped across 106 targets. This checkpoint is an incremental five-target validation.',
        'No workload, timing qualification, production graph closure or cross-command reuse is transferred to this new binary.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['native_metadata_and_mapping_identity193'] = entry
status['latest_source_revision'] = commit['revision']
status['latest_validation_binary'] = {
    **binary, 'evidence': proof.link(binary_path), 'evidence_sha256': proof.digest(binary_path)}
status['overall_status'] = (
    'INCOMPLETE: native runfiles metadata identity and weak mapping lifetimes pass focused '
    'regression; production closure and remaining M0-M3 gates are open')
status['source_state'] = (
    f"Source {commit['revision']} is immutable paging193: 450 native cases passed across five targets. "
    'The latest full suite is paging191 (5790 passed, 32 skipped, 106 targets). '
    'The fresh validation binary is separate from the packaged executable. '
    'Mapping-cache adapter integration and M0-M3 qualification remain incomplete.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=450,
    latest_incremental_source_executed_cases=450, latest_incremental_source_skipped_cases=0)
failure = ('Paging192 failed to compile two shifted-index test helper calls after adding a metadata '
           'proxy weak reference. Its codec target ran and passed 20 cases; three other targets had '
           'NO STATUS. Paging193 fixes only the two helper calls and all five targets pass.')
if failure not in status['prior_failures_preserved']:
    status['prior_failures_preserved'].append(failure)
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'native_passed': 450,
                  'native_targets': 5, 'qualification': entry['qualification']}))
