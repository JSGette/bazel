"""Capture two actual normalizer capability runs without promoting M3."""
from pathlib import Path
import hashlib
import json
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
runtime = Path('/mnt/skywalker-20261113')
dest = work / 'results/skywalker-m3-normalizer/native-results-2ff10938'
dest.mkdir(exist_ok=False)
rows = {}

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

for arm in ('upstream', 'candidate-2ff10938'):
    source = runtime / ('evidence/m3-normalizer-' + arm + '-20261114')
    target = dest / arm
    target.mkdir()
    for path in source.iterdir():
        if path.is_file() and not path.is_symlink():
            shutil.copyfile(path, target / path.name)
    for name in ('shutdown', 'normalizer-behavior'):
        shutil.copytree(source / name, target / name)
    result = json.loads((source / 'result.json').read_text())
    assert result['status'] == 'CAPABILITY_PROBE_PASS'
    assert result['inputs_unchanged'] and result['binary_unchanged']
    oracle = result['output_oracle']
    assert oracle['status'] == 'PASS'
    rows[arm] = {'status': result['status'], 'returncode': result['returncode'],
        'bep': result['bep'], 'inputs_unchanged': result['inputs_unchanged'],
        'binary_unchanged': result['binary_unchanged'], 'output_oracle': oracle}
left, right = [row['output_oracle'] for row in rows.values()]
summary = {'arms': rows,
    'executable_bytes_same': left['binary_sha256'] == right['binary_sha256'],
    'normalized_output_bytes_same': left['output_sha256'] == right['output_sha256'],
    'status': 'CAPABILITY_PROBE_PASS', 'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': ['One pinned Datadog normalizer profile; not general Datadog compatibility.',
              'No native package/provider graph eviction in this run.',
              'No complete immutable toolchain, cache/edit/newcomer, memory, CPU or latency qualification.',
              'The wider three-binary workload is not established by this result.']}
(dest / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
hashes = {str(path.relative_to(dest)): sha(path) for path in sorted(dest.rglob('*')) if path.is_file()}
(dest / 'evidence-sha256.json').write_text(json.dumps(hashes, indent=2) + '\n')
print(json.dumps({'evidence': str(dest), 'files': len(hashes),
    'executable_bytes_same': summary['executable_bytes_same'],
    'normalized_output_bytes_same': summary['normalized_output_bytes_same']}))
