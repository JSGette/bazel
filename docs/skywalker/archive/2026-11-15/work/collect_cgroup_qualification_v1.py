import hashlib
import json
from pathlib import Path
import shutil

root = Path('/mnt/skywalker-20261113/evidence/cgroup-qualification-paging10-v1')
destination = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-cgroup/bazel-qualification-v1')
if root.resolve(strict=True) != root or destination.exists():
    raise RuntimeError('exact owned evidence root/new destination invariant failed')
destination.mkdir()
index = {}
for path in root.iterdir():
    if path.is_file() and path.suffix in ('.json', '.jsonl', '.stdout', '.stderr', '.py'):
        if path.resolve() != path:
            raise RuntimeError('unexpected top-level evidence symlink')
        target = destination / path.name
        shutil.copyfile(path, target)
        index[path.name] = {'original': str(path), 'bytes': path.stat().st_size,
                            'sha256': hashlib.sha256(path.read_bytes()).hexdigest()}
outputs = destination / 'outputs'
outputs.mkdir()
for identity in ('000', '001', '002', '003'):
    path = root / 'links/bazel-bin' / ('record_' + identity + '.json')
    if not path.resolve(strict=True).is_relative_to(root) or path.stat().st_size > 16384:
        raise RuntimeError('fixture output escaped owned root or size bound')
    shutil.copyfile(path, outputs / path.name)
    index['outputs/' + path.name] = {'original': str(path), 'bytes': path.stat().st_size,
                                    'sha256': hashlib.sha256(path.read_bytes()).hexdigest()}
result = json.loads((destination / 'result.json').read_text())
manifest = json.loads((destination / 'manifest.json').read_text())
summary = {
    'status': result['status'], 'errors': result['errors'], 'performance_claim': False,
    'measurements_passed': result['measurements_passed'],
    'binary_sha256': manifest['binary_sha256'], 'uid': manifest['uid'], 'gid': manifest['gid'],
    'privileged_orchestration': manifest['privileged_orchestration'],
    'owned_cgroups_removed': result['owned_cgroups_removed'],
    'execution_oracle': result.get('oracle', {}).get('execution'),
    'cpu_lifetime_usec': result.get('oracle', {}).get('cpu_lifetime_usec'),
    'unattributed_cpu_residual_usec': result.get('oracle', {}).get('unattributed_cpu_residual_usec'),
    'memory_peak_bytes': {name: record['files'].get('memory.peak')
                          for name, record in result.get('after', {}).items()},
    'unavailable': {name: record['unavailable'] for name, record in result.get('after', {}).items()},
    'sample_count': sum(1 for line in (destination / 'samples.jsonl').open() if line.strip()),
    'observed_unclassified_control_helpers': len(result['observed_unclassified_control_helpers']),
    'process_diagnostic_scope': result['process_diagnostic_scope'],
    'limitations': result['limitations'], 'runtime_evidence': str(root),
    'preserved_copy': str(destination), 'file_index': index,
}
with (destination.parent / 'bazel-qualification-v1-summary.json').open('x') as stream:
    json.dump(summary, stream, indent=2, sort_keys=True)
    stream.write('\n')
print(json.dumps({key: summary[key] for key in ('status', 'errors', 'execution_oracle',
                  'cpu_lifetime_usec', 'unattributed_cpu_residual_usec', 'memory_peak_bytes',
                  'sample_count', 'observed_unclassified_control_helpers', 'owned_cgroups_removed',
                  'performance_claim', 'measurements_passed')}, indent=2))
