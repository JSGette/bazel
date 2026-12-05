"""Supplement the registered capability run with exact linked-binary/header equality."""
from collections import Counter
import json
from pathlib import Path
import shutil
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
bundle = WORK / 'results/skywalker-m3-tests/f862b1ba-v3'
capture = WORK / 'results/skywalker-m3-tests/f862b1ba-v3-capture'
sys.path.insert(0, str(bundle / 'skywalker/scripts/skywalker'))
import benchmark
import m3_test_capability

destination = capture / 'output-equality'
assert not destination.exists()
protocol = json.loads((bundle / 'protocol.json').read_text())
expected_links = {'@@runfiles_remote_test+//remote_pkg:remote_bin', '//tests/core/cgo:opts_test',
                  '//tests/core/runfiles:local_bin', '//tests/core/runfiles:local_test'}
rows, paths = {}, {}
for arm in protocol['run_order']:
    manifest = json.loads((bundle / (arm + '.json')).read_text())
    root = Path(manifest['commands'][0]['create_new_directories'][0]).parent
    assert benchmark.sha(root / 'execution.json') == benchmark.sha(capture / arm / 'execution.json')
    events = list(m3_test_capability.execution_records(root / 'execution.json'))
    selected = [event for event in events if event.get('mnemonic') in ('GoLink', 'Genrule')]
    assert Counter(e['targetLabel'] for e in selected if e['mnemonic'] == 'GoLink') == Counter(expected_links)
    assert sum(e['mnemonic'] == 'Genrule' for e in selected) == 3
    projection, arm_paths = {}, {}
    for event in selected:
        assert event.get('exitCode', 0) == 0 and not event.get('cacheHit', False)
        assert len(event['actualOutputs']) == len(event['listedOutputs']) == 1
        output = event['actualOutputs'][0]
        relative = Path(output['path'])
        assert not relative.is_absolute() and '..' not in relative.parts
        path = (root / 'base/execroot/_main' / relative).resolve(strict=True)
        assert path.is_relative_to(root.resolve()) and path.is_file()
        digest = output['digest']
        assert digest['hashFunctionName'] in ('SHA-256', 'SHA256')
        assert benchmark.sha(path) == digest['hash'] and path.stat().st_size == int(digest['sizeBytes'])
        if event['mnemonic'] == 'Genrule':
            assert any(str(relative).endswith(header) for header in m3_test_capability.HEADERS)
        identity = event['mnemonic'] + ':' + event['targetLabel']
        assert identity not in projection
        projection[identity] = {'output': str(relative), 'sha256': digest['hash'], 'bytes': path.stat().st_size}
        arm_paths[identity] = path
    assert len(projection) == 7
    rows[arm], paths[arm] = projection, arm_paths
assert all(row == rows['upstream'] for row in rows.values())
assert all(path.read_bytes() == paths['upstream'][identity].read_bytes()
           for arm_paths in paths.values() for identity, path in arm_paths.items())
destination.mkdir()
artifacts = {}
for identity, source in paths['upstream'].items():
    relative = Path(rows['upstream'][identity]['output'])
    target = destination / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)
    assert benchmark.sha(target) == rows['upstream'][identity]['sha256']
    artifacts[str(relative)] = rows['upstream'][identity]
shutil.copyfile(__file__, destination / 'compare_m3_f862_v3_outputs.py')
benchmark.dump(destination / 'assessment.json', {
    'status': 'EXACT_BINARY_AND_GENERATED_HEADER_EQUALITY_PASS', 'arms': rows,
    'retained_upstream_artifacts': artifacts, 'direct_byte_comparison': True,
    'source_assessment_sha256': benchmark.sha(capture / 'assessment.json'),
    'script_sha256': benchmark.sha(__file__), 'performance_claim': False, 'qualification': 'M3_HOLD',
    'scope': 'Post-run supplementary check of four linked binaries and three generated headers; not all artifacts'})
print(json.dumps({'status': 'EXACT_BINARY_AND_GENERATED_HEADER_EQUALITY_PASS', 'artifacts_per_arm': 7}))
