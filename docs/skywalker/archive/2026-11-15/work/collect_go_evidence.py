import hashlib
import json
from pathlib import Path
import shutil
import sys

root = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
runtime = Path('/mnt/skywalker-20261113')
destination = root / 'work/results/skywalker-go'
destination.mkdir(exist_ok=True)
sys.path.insert(0, str(root / 'work/skywalker/scripts/skywalker'))
import benchmark

summary = []
for arm in ('m3-upstream_skymeld-v2', 'm3-skywalker_snapshot06-v2',
            'm3-skywalker_snapshot11', 'm3-skywalker_final14'):
    source = runtime / 'evidence' / arm / 'rules_go_pure'
    target = destination / arm
    target.mkdir(exist_ok=True)
    for path in source.iterdir():
        if path.is_file():
            shutil.copyfile(path, target / path.name)
    for path in (source / 'shutdown').iterdir():
        if path.is_file():
            (target / 'shutdown').mkdir(exist_ok=True)
            shutil.copyfile(path, target / 'shutdown' / path.name)
    result = json.loads((source / 'result.json').read_text())
    label = '//tests/core/go_binary:hello'
    strict = benchmark.bep_result(source / 'bep.jsonl', [label], [label])
    summary.append({'arm': arm, 'recorded_status': result['status'],
                    'returncode': result['returncode'], 'output_oracle': result['output_oracle'],
                    'strict_bep_reassessment': strict,
                    'inputs_unchanged': result['inputs_unchanged'],
                    'binary_unchanged': result['binary_unchanged'],
                    'native_eviction_tested': False, 'performance_claim': False})
registrations = destination / 'registrations'
registrations.mkdir(exist_ok=True)
for path in (runtime / 'workloads').glob('*.json'):
    shutil.copyfile(path, registrations / path.name)
(destination / 'summary.json').write_text(json.dumps({
    'scope': 'pinned pure-Go capability checks only',
    'strict_bep_reassessment_source_revision': '16bbe8ef0468f4004713079409f65f8f4dde28cf',
    'rules_go_revision': 'fb591bc876354b939ef767887e772c15f679a283',
    'go_toolchain': '1.26.7',
    'arms': summary,
    'not_run': ['cgo test command/runfiles', 'Datadog normalizer behavior',
                'Datadog three-binary closure', 'full M3 cache/edit/newcomer matrix',
                '100% native persistent identity and observation coverage',
                'forced native eviction and rehydration', 'remote minimal materialization'],
    'registration_note': 'Historical registration files preserve prepared-not-executed fields. Per-arm raw results and this summary establish subsequent execution status. The archive inventories include prepared cgo/Datadog inputs, not evidence those builds ran.',
    'performance_note': 'Shared contended host and uncontrolled OS/cache history. Elapsed times are diagnostic only; no speedup or memory saving claim.'
}, indent=2) + '\n')
hashes = {}
for path in sorted(destination.rglob('*')):
    if path.is_file() and path.name != 'evidence-sha256.json':
        with path.open('rb') as file:
            hashes[str(path.relative_to(destination))] = hashlib.file_digest(file, 'sha256').hexdigest()
(destination / 'evidence-sha256.json').write_text(json.dumps(hashes, indent=2) + '\n')
print(json.dumps({'files': len(hashes), 'rows': [{'arm': x['arm'],
    'status': x['recorded_status'], 'strict_bep_success': x['strict_bep_reassessment']['success']}
    for x in summary]}))
