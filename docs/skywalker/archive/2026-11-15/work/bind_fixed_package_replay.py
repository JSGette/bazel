"""Bind the unchanged failed-replay oracle to a newly tested fixed binary."""
from pathlib import Path
import copy
import hashlib
import json
import shutil
import sys


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


work = Path(__file__).resolve().parent
proof_path = Path(sys.argv[1]).resolve()
proof = json.loads(proof_path.read_text())
revision = proof['revision']
assert len(revision) == 40 and revision != '244bc474d961dc6ef385b558de3efd9fe92c47e8'
assert sha(proof['binary']) == proof['binary_sha256']
assert proof['parent'] == '244bc474d961dc6ef385b558de3efd9fe92c47e8'
test_label = proof['snapshot'] + '-package'
test_path = work / 'results/skywalker-paging' / test_label / 'summary.json'
test_result = json.loads(test_path.read_text())
assert test_label in proof['validation']
assert sha(test_path) == proof['validation'][test_label]['summary_sha256']
assert len(test_result['targets']) == 1
assert test_result['targets'][0]['status'] == 'PASS'
assert test_result['targets'][0]['testcases'] >= 18
xml_path = test_path.parent / 'lib/buildtool/SkyWalkerPackagePagingIntegrationTest/test.xml'
assert 'coldPackageAfterAnalysisRestartsBeforePostingAnnouncementExactlyOnce' in xml_path.read_text()
old = work / 'results/skywalker-paging/paging42-diagnostics-r2/frozen-harness'
bundle = json.loads((old / 'bundle-sha256.json').read_text())
for name, digest in bundle['files'].items():
    assert sha(old / name) == digest, name
template_path = work / 'results/skywalker-paging/244bc474-dual-zero-failure-v2/fixed-binary-retry-template.json'
registration = copy.deepcopy(json.loads(template_path.read_text()))
frozen = work / 'results/skywalker-paging' / (proof['snapshot'] + '-diagnostics') / 'frozen-harness'
frozen.mkdir(parents=True, exist_ok=False)
# Copy only the exact native oracle and its dependencies from the frozen failed run.
for name in ('run_native_paging_inventory_controls.py', 'paging_inventory_oracle.py',
             'test_paging_inventory_oracle.py', 'diagnostic-protocol-tests.log',
             'skywalker/scripts/skywalker/benchmark.py',
             'skywalker/scripts/skywalker/make_manifest.py',
             'skywalker/docs/skywalker/benchmark-contract.json',
             'native-root-v4-inventory.json', 'native-no-root-added-v4-inventory.json'):
    dest = frozen / name
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(old / name, dest)
provenance_path = frozen / proof_path.name
shutil.copyfile(proof_path, provenance_path)
shutil.copyfile(test_path, frozen / 'package-regression-summary.json')
shutil.copyfile(xml_path, frozen / 'package-regression-test.xml')
output_root = Path('/mnt/skywalker-20261113/evidence') / ('native-dual-paging-zero-inventory-' + revision[:8] + '-v1')
assert not output_root.exists()
for cohort in registration['cohorts']:
    cohort['fixture_inventory'] = str(frozen / Path(cohort['fixture_inventory']).name)
    assert sha(cohort['fixture_inventory']) == cohort['fixture_inventory_sha256']
    arm, = cohort['manifest']['arms']
    arm.update(binary=proof['binary'], sha256=proof['binary_sha256'],
               source_revision=revision,
               source_manifest={'path': str(provenance_path), 'sha256': sha(provenance_path)},
               source_provenance='versioned candidate binary and frozen source attestation')
registration.update(status='PREPARED_NOT_EXECUTED', binary_provenance=proof,
    output_root=str(output_root), predecessor_template_sha256=sha(template_path),
    fixed_regression={'path': str(frozen / 'package-regression-summary.json'),
                      'sha256': sha(test_path), 'case': 'coldPackageAfterAnalysisRestartsBeforePostingAnnouncementExactlyOnce'},
    required_binding={'binary': proof['binary'], 'binary_sha256': proof['binary_sha256'],
        'build_attestation_path': str(provenance_path), 'build_attestation_sha256': sha(provenance_path),
        'fresh_output_root': str(output_root), 'full_source_revision': revision,
        'source_tree': proof['tree'], 'native_regression_evidence': str(frozen / 'package-regression-summary.json')})
with (frozen / 'native-controls-prepared.json').open('x') as stream:
    json.dump(registration, stream, indent=2)
    stream.write('\n')
hashes = {p.relative_to(frozen).as_posix(): sha(p) for p in frozen.rglob('*') if p.is_file()}
with (frozen / 'bundle-sha256.json').open('x') as stream:
    json.dump({'files': hashes, 'performance_claim': False, 'qualification': 'M3_HOLD',
               'scope': 'Fixed binary registration with unchanged native functional and diagnostic oracles'}, stream, indent=2)
    stream.write('\n')
print(json.dumps({'frozen': str(frozen), 'output_root': str(output_root),
                  'bundle_sha256': sha(frozen / 'bundle-sha256.json'), 'files': len(hashes)}))
