"""Qualify the packaged paging executable with existing strict native output/event oracles."""
from pathlib import Path
import copy
import json
import sys

runtime = Path('/mnt/skywalker-20261113')
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
sys.path.insert(0, str(runtime / 'candidate-source/scripts/skywalker'))
import benchmark
import make_manifest

provenance_path = Path(sys.argv[1]) if len(sys.argv) > 1 else work / 'results/skywalker-paging/paging06-binary.json'
provenance = json.loads(provenance_path.read_text())
destination = runtime / 'evidence' / ('native-paging-' + provenance['revision'][:8])
destination.mkdir(exist_ok=False)
summaries = []
for name, cache, case, fixture, all_arms in (
        ('cold', 'cold_application', 'explicit', 'native-root-v4', True),
        ('warm', 'warm_resident', 'explicit', 'native-root-v4', False),
        ('restart', 'restart_preserved_disk', 'explicit', 'native-root-v4', False),
        ('recursive-no-root', 'cold_application', 'recursive_exclusion', 'native-no-root-added-v4', False)):
    manifest = make_manifest.make(runtime / 'fixtures' / fixture, None,
        candidate=provenance['binary'], case=case, cache_state=cache,
        candidate_source_revision=provenance['revision'],
        candidate_source_manifest=provenance_path)
    paging = copy.deepcopy(next(arm for arm in manifest['arms'] if arm['name'] == 'skywalker'))
    paging['name'] = 'skywalker_paging_zero'
    paging['build_flags'] += ['--experimental_skywalker_page_action_values',
                              '--experimental_skywalker_action_payload_target_bytes=0']
    manifest['arms'] = manifest['arms'] + [paging] if all_arms else [paging]
    report = benchmark.run(manifest, destination / name, mode='functional')
    row = {'cohort': name, 'status': report['status'], 'runs': len(report['runs']),
           'performance_claim': False, 'evidence': str(destination / name)}
    summaries.append(row)
    print(json.dumps(row), flush=True)
    if report['status'] != 'FUNCTIONAL_PASS':
        break
benchmark.dump(destination / 'summary.json', {'binary': provenance, 'cohorts': summaries,
    'restart_scope': 'Native Bazel action cache; no cross-process semantic reuse of SQLite payload handles',
    'performance_claim': False})
raise SystemExit(0 if len(summaries) == 4 and all(s['status'] == 'FUNCTIONAL_PASS' for s in summaries) else 1)
