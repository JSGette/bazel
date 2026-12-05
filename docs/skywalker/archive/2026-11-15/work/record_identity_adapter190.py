"""Record the finite standalone raw-alias prerequisite; never imply native paging activation."""
from copy import deepcopy
import json
import os
import tempfile
import xml.etree.ElementTree as ET
import update_invocation_status as proof

folder = proof.EVIDENCE / 'paging190-adapter'
summary_path = folder / 'summary.json'
summary = proof.read_json(summary_path)
target, = summary['targets']
assert target['target'] == 'lib/skywalker/NativeRunfilesIdentityAdapterTest'
assert target['status'] == 'PASS' and target['testcases'] == 21 and target['failed_testcases'] == 0
directory = proof.child(folder, target['target'])
for name, digest in target['files'].items():
    assert proof.digest(proof.child(directory, name)) == digest
cases = list(ET.parse(directory / 'test.xml').iter('testcase'))
assert len(cases) == 21 and all(not list(case.iter('failure')) and not list(case.iter('error'))
                              and not list(case.iter('skipped')) for case in cases)
names = {case.get('name') for case in cases}
assert {'independentPagesKeepSharedChildReuseInActualCompactSpawnLog',
        'reloadKeepsTheTreeStillHeldByNativeProducer',
        'overlappingNativeProvidersRetainOneTreeAfterReload',
        'treeAliasSurvivesEnvelopeCollectionAndRemainsCanonicalOnReload',
        'childAliasSurvivesTreeCollectionAndRemainsCanonicalOnReload'} <= names
manifest = proof.WORK / 'build-snapshots/paging190/candidate-snapshot.json'
verification = proof.EVIDENCE / 'paging190-overlay-verification.json'
checked = proof.read_json(verification)
assert checked['snapshot'] == 'paging190' and not checked['failures']
assert checked['manifest_sha256'] == proof.digest(manifest)
record_path = proof.EVIDENCE / 'paging190-identity-progress.json'
record = {
    'status': 'STANDALONE_RAW_ALIAS_PREREQUISITE_PASS', 'source_committed': False,
    'frozen_source': 'paging190', 'manifest': proof.link(manifest),
    'manifest_sha256': proof.digest(manifest), 'mirror_verification': proof.link(verification),
    'summary': proof.link(summary_path), 'summary_sha256': proof.digest(summary_path),
    'passed': 21, 'failed': 0, 'skipped': 0,
    'implemented': [
        'Finite weak canonical partitions preserve native trees and shared child arrays without caller Escape tokens or a strong original-object cache.',
        'In-process descriptors bind owner/generation, candidate bytes, authority nonce and original object-identity partitioning; equal-but-distinct objects remain distinct.',
        'Live representatives cannot be discarded for admission. Dead representatives refund their exact charge; concurrent restore, cancellation, retirement and close are tested.',
        'Mutable Runfiles conflict policy is checked before reuse and before commit, including retained parent shortcuts.',
    ],
    'limits': [
        'No production pager/evaluator/CLI/store hookup and no M3 identity-closure claim.',
        'Mapping cache must be disabled and cached artifact union already materialized; at most 16 files, 64 nodes and 256 edges per page.',
        'The latest wide diagnostic has 23 mapping-cache-enabled runfiles trees, including three with more than 1900 files; those are outside this subset.',
        'Declared structural reservations do not measure or bound the entire native heap or caller-retained closure.',
        'Native semantic objects must remain immutable within their generation; arbitrary concurrent external mutation is not made atomic.',
        'The original codec-only manual observer target remains an explicit counterexample; this passing target adds the finite adapter.',
        'No cross-command identity reuse, metadata-proxy-only alias coverage, packed-storage decision, performance claim or binary promotion.',
    ],
    'qualification': 'M3_HOLD', 'performance_claim': False,
}
with record_path.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['post_checkpoint_prototypes']['weak_runfiles_identity_adapter190'] = {
    'status': record['status'], 'record': proof.link(record_path),
    'record_sha256': proof.digest(record_path), 'source_committed': False,
    'frozen_source': 'paging190', 'passed': 21, 'qualification': 'M3_HOLD', 'performance_claim': False,
}
assert all(status[name] == value for name, value in protected.items()
           if name != 'post_checkpoint_prototypes')
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': record['status'], 'passed': 21, 'qualification': 'M3_HOLD'}))
