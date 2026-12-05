"""Bind the preregistered tree-paging replay to an attested executable; run nothing."""
from pathlib import Path
import argparse
import hashlib
import json
import shutil


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('provenance', type=Path)
args = parser.parse_args()
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
root = work / 'results/skywalker-m3-tests'
template_path = root / 'tree-paging-forced-zero-replay-template.json'
template = json.loads(template_path.read_text())
proof = json.loads(args.provenance.read_text())


def digest(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


assert digest(proof['binary']) == proof['binary_sha256']
assert template['status'] == 'TEMPLATE_NOT_RUNNABLE_REQUIRES_BINARY_ATTESTATION'
assert digest(template['base_registration']) == template['base_registration_sha256']
revision = proof['revision']
assert len(revision) == 40 and all(c in '0123456789abcdef' for c in revision)
run_root = Path('/mnt/skywalker-20261113/evidence/m3-test-capability-candidate-'
                + revision[:8] + '-tree-paging-zero-v2-20261114')
assert not run_root.exists()
disk = shutil.disk_usage(run_root.parent)
assert disk.free >= 6 * 1024**3, disk
frozen = root / 'frozen-harness-2ff10938-v2'
bundle = json.loads((frozen / 'bundle-sha256.json').read_text())
for name, expected in bundle['files'].items():
    assert digest(frozen / name) == expected, name


def bind(value):
    if isinstance(value, str):
        return value.replace('__REQUIRED_PACKAGED_BINARY_PATH__', proof['binary']).replace(
            '__REQUIRED_UNUSED_OWNED_RUN_ROOT__', str(run_root))
    if isinstance(value, list):
        return [bind(v) for v in value]
    if isinstance(value, dict):
        return {k: bind(v) for k, v in value.items()}
    return value


manifest = bind(template)
manifest.update(status='PREPARED_NOT_EXECUTED',
                arm='candidate_' + revision[:8] + '_tree_action_paging_zero',
                binary=proof['binary'], binary_sha256=proof['binary_sha256'],
                candidate_commit=revision, variant='tree-action-paging-zero',
                build_provenance=str(args.provenance),
                build_provenance_sha256=digest(args.provenance),
                template_sha256=digest(template_path),
                frozen_harness=str(frozen),
                frozen_harness_manifest_sha256=digest(frozen / 'bundle-sha256.json'),
                resource_state={'runtime_available_bytes': disk.free,
                                'admission': 'one sequential capability run; unchanged 512MiB JVM / jobs1 envelope'},
                qualification='M3_HOLD', performance_claim=False)
assert '__REQUIRED_' not in json.dumps(manifest)
command = manifest['commands'][0]
assert '--experimental_skywalker_action_payload_target_bytes=0' in command['argv']
assert '--host_jvm_args=-Xmx512m' in command['argv']
destination = root / ('candidate-' + revision[:8] + '-tree-action-paging-zero-v2-prepared.json')
with destination.open('x') as output:
    json.dump(manifest, output, indent=2)
    output.write('\n')
print(json.dumps({'manifest': str(destination), 'runner': str(frozen / 'run_m3_test_capability.py'),
                  'run_root': str(run_root), 'binary_sha256': proof['binary_sha256']}))
