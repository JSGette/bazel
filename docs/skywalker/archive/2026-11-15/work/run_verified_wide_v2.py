"""Admit and run one frozen v2 wide-three capability arm without other task builds."""
from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import sys

arm = sys.argv[1]
assert arm in ('upstream', 'candidate-c0a5c4c4')
work = Path(__file__).resolve().parent
frozen = work / 'results/skywalker-m3-wide-three/frozen-harness-c0a5c4c4-v2'
bundle_path = frozen / 'bundle-sha256.json'
assert hashlib.sha256(bundle_path.read_bytes()).hexdigest() == 'af71636c7eeb2d0948831548d8b80b85400ef87d24161f578e4dca8546a75e2f'
bundle = json.loads(bundle_path.read_text())
for name, digest in bundle['files'].items():
    with (frozen / name).open('rb') as stream:
        assert hashlib.file_digest(stream, 'sha256').hexdigest() == digest, name
manifest = frozen / (arm + '-wide-three-prepared-v2.json')
registration = json.loads(manifest.read_text())
assert not Path(registration['run_root']).exists()
disk = shutil.disk_usage('/mnt/skywalker-20261113')
assert disk.free >= 16 * 1024**3, disk
memory = dict(line.split(':', 1) for line in Path('/proc/meminfo').read_text().splitlines())
available_memory = int(memory['MemAvailable'].split()[0]) * 1024
assert available_memory >= 6 * 1024**3, available_memory
active_clients = []
for process in Path('/proc').iterdir():
    if not process.name.isdigit():
        continue
    try:
        argv = (process / 'cmdline').read_bytes().split(b'\0')
    except (FileNotFoundError, ProcessLookupError, PermissionError):
        continue
    # A live client declares build/test as a separate token; idle server daemons do not.
    if (any(value in (b'build', b'test') for value in argv)
            and any(value.startswith(b'--output_base=') for value in argv)):
        active_clients.append(process.name)
assert not active_clients, active_clients
admission = {'arm': arm, 'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
             'runtime_available_bytes': disk.free, 'memory_available_bytes': available_memory,
             'manifest_sha256': hashlib.sha256(manifest.read_bytes()).hexdigest(),
             'concurrent_native_build_clients_observed': active_clients,
             'performance_claim': False, 'cache_validation_excluded_from_build_watchdog': True}
relocation_path = work / 'results/skywalker-runtime-relocation.json'
if relocation_path.exists():
    relocation = json.loads(relocation_path.read_text())
    assert relocation['status'] == 'RELOCATED_VERIFIED_IMAGE'
    admission['runtime_storage_provenance'] = {
        'record': str(relocation_path),
        'sha256': hashlib.sha256(relocation_path.read_bytes()).hexdigest(),
        'backing_image': relocation['linux_destination'],
        'device': 'E: WD Blue SN570 2TB NVMe SSD',
        'scope': 'Both v2 arms use this relocated runtime; no comparison of storage economics against v1 on C.'}
record = work / 'results/skywalker-m3-wide-three' / (arm + '-v2-resource-admission.json')
with record.open('x') as stream:
    json.dump(admission, stream, indent=2)
    stream.write('\n')
print(json.dumps(admission), flush=True)
raise SystemExit(subprocess.call([sys.executable, str(frozen / 'skywalker/scripts/skywalker/workload_smoke.py'),
                                  str(manifest), 'datadog_wide_three']))
