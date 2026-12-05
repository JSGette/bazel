"""Preserve the observed prelaunch mount failure and verify the unchanged fresh registration."""
import datetime
import hashlib
import json
from pathlib import Path
import subprocess
import sys

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
evidence = work / 'results/skywalker-m3-wide-three/c2dd9018-runfiles-paging-v1'
frozen = evidence / 'frozen'
namespace = Path('/home/jgett/skywalker-m3-wide-20261114/c2dd9018-runfiles-paging-v1')
arm = 'candidate_action_paging_zero'
bundle_sha = 'dd49f3dec70e5e8f9cae2dc288df4bb934c7485c6f115999f0366d3473c489f6'

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

assert not namespace.exists()
assert not (evidence / (arm + '-resource-admission.json')).exists()
assert not (evidence / (arm + '-registered-result.json')).exists()
assert sha(frozen / 'bundle-sha256.json') == bundle_sha
for name, digest in json.loads((frozen / 'bundle-sha256.json').read_text())['files'].items():
    assert sha(frozen / name) == digest
mount = subprocess.check_output(['findmnt', '-no', 'SOURCE,TARGET', '/mnt/skywalker-20261113'], text=True).strip()
manifest = json.loads((frozen / (arm + '-prepared.json')).read_text())
sys.path.insert(0, str(frozen / 'skywalker/scripts/skywalker'))
import workload_commands
command = manifest['commands'][0]
workload_commands.verify_snapshot({'snapshot': command['cwd'], 'readonly': True,
    'inventory': command['inventory'], 'inventory_sha256': command['inventory_sha256']})
receipt = {
    'status': 'PRELAUNCH_MOUNT_RECOVERY_VERIFIED',
    'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'bundle_sha256': bundle_sha, 'namespace': str(namespace),
    'observed_failure': {'source': 'Root observation of tool output; not a saved raw stderr file',
                         'exit_code': 1, 'error': 'ValueError: read-only snapshot unavailable',
                         'stage': 'verify_snapshot before resource admission and Bazel launch'},
    'observed_environment': 'WSL restarted; runtime mount and workload source directory were absent.',
    'restore_script_sha256': sha(work / 'restore_runtime_20261114.sh'),
    'restored_mount': mount, 'source_inventory_sha256': command['inventory_sha256'],
    'source_snapshot_reverified': True, 'namespace_still_absent': True,
    'resource_admission_still_absent': True, 'registered_result_still_absent': True,
    'frozen_bundle_unchanged': True, 'native_workload_started_on_failed_attempt': False,
    'retry': 'Same frozen registration and unused namespace; no native settings or limits changed.',
    'performance_claim': False, 'qualification': 'M3_HOLD',
}
with (evidence / 'prelaunch-mount-recovery.json').open('x') as stream:
    json.dump(receipt, stream, indent=2)
    stream.write('\n')
print(json.dumps(receipt))
