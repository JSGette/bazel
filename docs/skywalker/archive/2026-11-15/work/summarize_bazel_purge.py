from pathlib import Path
import datetime
import hashlib
import json

project = Path(__file__).resolve().parent.parent
results = project / 'work/results'
def read(name):
    return json.loads((results / name).read_text(encoding='utf-8-sig'))
linux = [read('bazel-purge-linux-receipt.json'), read('bazel-purge-linux-residual-receipt.json')]
windows = read('bazel-purge-windows-receipt.json')
archives = read('bazel-purge-archives-receipt.json')
compact = read('bazel-purge-runtime-compaction.json')
host = read('bazel-purge-host-space.json')
assert all(row['status'] == 'PURGED' and not row['errors'] for row in linux)
assert windows['status'] == archives['status'] == 'PURGED'
assert compact['status'] == 'COMPACTED_REMOUNTED_VERIFIED'
assert host['status'] == 'RETIRED_IMAGE_PURGED'
linux_bytes = sum(row['allocated_bytes_removed'] for row in linux)
windows_bytes = sum(row['logical_bytes'] for row in windows['removed'])
archive_bytes = sum(row['bytes'] for row in archives['removed'])
before = {row['DriveLetter']: row['SizeRemaining'] for row in host['volumes_before']}
after = {row['DriveLetter']: row['SizeRemaining'] for row in host['volumes_after']}
summary = {
    'status': 'COMPLETED', 'finished_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'linux_generated_directories_removed': sum(len(row['removed']) for row in linux),
    'linux_allocated_bytes_removed': linux_bytes,
    'windows_cache_logical_bytes_removed': windows_bytes, 'archive_bytes_removed': archive_bytes,
    'generated_file_bytes_removed_total': linux_bytes + windows_bytes + archive_bytes,
    'runtime_image_file_bytes_before': compact['original_file_bytes'],
    'runtime_image_file_bytes_after': compact['final_file_bytes'],
    'runtime_image_net_reduction_bytes': host['net_image_file_reduction_bytes'],
    'windows_volume_free_bytes_before': before, 'windows_volume_free_bytes_after': after,
    'windows_free_increase_observed_bytes': {drive: after[drive] - before[drive] for drive in before},
    'wsl_root_free_bytes_after': linux[-1]['free_after']['/'],
    'wsl_root_space_reclaimed_bytes': linux[-1]['free_after']['/'] - linux[0]['free_before']['/'],
    'wsl_vhd_physical_compaction': 'Deferred: unrelated Datadog build remains active; online fstrim completed but did not reduce host allocation.',
    'accounting': 'Linux file deletion and runtime-image shrink overlap; do not add these as independent reclaimed space. Windows free changes can include concurrent unrelated activity.',
    'preserved': ['Source trees and Git worktrees', 'Packaged binaries and source patches', 'Raw compact benchmark/test evidence', 'Standalone JDK verified by content hashes and java -version', 'Active Datadog build and its private caches'],
    'runtime_preserved_entries_verified': compact['preserved_entries'],
    'wide_three_v2': 'Cancelled during repository-baseline hashing before build; purged cache state invalidates the v2 registration. No benchmark restarted.',
    'source_revision': 'c011bcd166b0233288fe8a8e17e3726f180b0eb8',
}
with (results / 'bazel-purge-summary.json').open('x', encoding='utf-8') as stream:
    json.dump(summary, stream, indent=2)
    stream.write('\n')
status_path = project / 'outputs/SkyWalker-status.json'
status = json.loads(status_path.read_text(encoding='utf-8-sig'))
status['cache_purge'] = {'status': 'COMPLETED', 'evidence': '../work/results/bazel-purge-summary.json',
                       'source_and_packaged_artifacts_preserved': True, 'benchmark_restart': 'Not scheduled; avoid refilling purged caches.'}
status['runtime_storage'].update(status='Purged generated caches; runtime compacted from 80 GiB to 8 GiB and remounted with all preserved contents verified',
                                 compaction='../work/results/bazel-purge-runtime-compaction.json')
status_path.write_text(json.dumps(status, indent=2) + '\n', encoding='utf-8')
checksums_path = project / 'outputs/SkyWalker-SHA256.json'
checksums = json.loads(checksums_path.read_text())
checksums['SkyWalker-status.json'] = {'sha256': hashlib.sha256(status_path.read_bytes()).hexdigest(), 'bytes': status_path.stat().st_size}
checksums_path.write_text(json.dumps(checksums, indent=2) + '\n')
print(json.dumps(summary, indent=2))
