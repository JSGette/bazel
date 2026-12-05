"""Capture immutable real-test evidence and independently check activation/window behavior."""
from collections import Counter
import json
from pathlib import Path
import re
import shutil
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
bundle = WORK / 'results/skywalker-m3-tests/f862b1ba-v3'
sys.path.insert(0, str(bundle / 'skywalker/scripts/skywalker'))
import benchmark
import m3_test_capability

hashes = json.loads((bundle / 'bundle-sha256.json').read_text())
assert all(benchmark.sha(bundle / name) == digest for name, digest in hashes.items())
protocol = json.loads((bundle / 'protocol.json').read_text())
destination = WORK / 'results/skywalker-m3-tests/f862b1ba-v3-capture'
assert not destination.exists()
rows = {}
copy_files = []
for arm in protocol['run_order']:
    manifest_path = bundle / (arm + '.json')
    manifest = json.loads(manifest_path.read_text())
    command = manifest['commands'][0]
    root = Path(command['create_new_directories'][0]).parent
    assert root.resolve(strict=True) == root
    assert root.is_relative_to(protocol['namespace'])
    result = json.loads((root / 'result.json').read_text())
    assert result['status'] == 'CAPABILITY_EVIDENCE_PASS'
    assert result['returncode'] == result['shutdown_returncode'] == 0
    assert result['inputs_unchanged'] and result['binary_unchanged'] and not result['timed_out']
    recorded = json.loads((root / 'manifest.json').read_text())
    assert recorded['prepared'] == manifest and recorded['registration_sha256'] == benchmark.sha(manifest_path)
    assert recorded['runner_sha256'] == hashes['run_m3_test_capability.py']
    assert recorded['oracle_sha256'] == hashes['skywalker/scripts/skywalker/m3_test_capability.py']
    assert recorded['benchmark_sha256'] == hashes['skywalker/scripts/skywalker/benchmark.py']
    oracle = m3_test_capability.inspect(root, result['returncode'])
    assert oracle == result['test_oracle']
    assert benchmark.sha(manifest['binary']) == manifest['binary_sha256']
    for flag, suffix in [('output_user_root', 'user'), ('output_base', 'base'),
                         ('repository_cache', 'repo-cache'), ('repo_contents_cache', 'repo-contents'),
                         ('disk_cache', 'disk-cache')]:
        assert [x for x in command['argv'] if x.startswith('--' + flag + '=')] == [
            '--' + flag + '=' + str(root / suffix)]
    console = (root / 'console.log').read_text()
    events = [json.loads(line.split('SKYWALKER ', 1)[1])
              for line in console.splitlines() if 'SKYWALKER {' in line]
    counts = Counter(event['event'] for event in events)
    paging_lines = [line for line in console.splitlines()
                    if 'SkyWalker cumulative' in line]
    if arm == 'upstream':
        assert not events and not paging_lines
    else:
        assert counts['request_started'] == counts['request_completed'] == 1
        assert len({event['invocation'] for event in events}) == 1
        assert [event['sequence'] for event in events] == list(range(1, len(events) + 1))
        assert events[0]['event'] == 'request_started' and events[0]['subject'] == 'target_window=1'
        assert events[-1]['event'] == 'request_completed' and events[-1]['subject'] == 'targets=2'
        active, admitted, completed = set(), Counter(), Counter()
        for event in events:
            if event['event'] == 'target_admitted':
                assert not active
                active.add(event['subject'])
                admitted[event['subject']] += 1
            elif event['event'] == 'target_completed':
                assert event['subject'] in active
                active.remove(event['subject'])
                completed[event['subject']] += 1
        assert not active and admitted == completed == Counter({key: 1 for key in m3_test_capability.TESTS})
    if arm == 'candidate_action_paging_zero':
        snapshots = [line for line in paging_lines if 'async action-payload snapshot' in line]
        assert len(snapshots) == 1
        # Keep unsupported counts visible. A working pager is not full semantic closure.
        assert re.search(r'deserializations=[1-9][0-9]*', snapshots[0]), snapshots[0]
    else:
        assert not paging_lines
    rows[arm] = {'status': result['status'], 'binary_sha256': manifest['binary_sha256'],
                 'native_request_event_counts': dict(counts), 'native_request_events': events,
                 'paging_telemetry': paging_lines, 'test_oracle': oracle,
                 'resource_scope': manifest['resource_scope'], 'performance_claim': False}
    for source in sorted(root.iterdir()):
        if source.is_file():
            copy_files.append((source, Path(arm) / source.name))
    for source in sorted((root / 'shutdown').iterdir()):
        if source.is_file():
            copy_files.append((source, Path(arm) / 'shutdown' / source.name))
    for label, test in oracle['tests'].items():
        source = Path(test['path'])
        name = label.removeprefix('//').replace(':', '/')
        copy_files.append((source, Path(arm) / 'tests' / name / 'test.xml'))
        test_log = source.with_name('test.log')
        if test_log.is_file():
            copy_files.append((test_log, Path(arm) / 'tests' / name / 'test.log'))

def semantic_projection(row):
    oracle = row['test_oracle']
    return {'cases': {label: data['cases'] for label, data in oracle['tests'].items()},
            'header_producers': oracle['header_producers']['counts'],
            'test_spawns': oracle['test_spawns'],
            'spawn_mnemonics': oracle['uncached_logged_spawn_mnemonics']}
assert len({json.dumps(semantic_projection(row), sort_keys=True) for row in rows.values()}) == 1
destination.mkdir()
captured = {}
for source, relative in copy_files:
    target = destination / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    digest = benchmark.sha(source)
    shutil.copyfile(source, target)
    assert benchmark.sha(target) == digest
    captured[str(relative)] = {'source': str(source), 'sha256': digest, 'bytes': target.stat().st_size}
shutil.copyfile(__file__, destination / 'capture_m3_f862_v3.py')
benchmark.dump(destination / 'assessment.json', {
    'status': 'THREE_ARM_CAPABILITY_PASS', 'candidate_revision': protocol['candidate']['revision'],
    'arms': rows, 'matching_semantics': semantic_projection(rows['upstream']),
    'bundle_manifest_sha256': benchmark.sha(bundle / 'bundle-sha256.json'),
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'scope': 'Pinned cgo/runfiles named tests, generated-header producers, uncached spawns and native activation only',
    'remaining': protocol['pending'] + ['Exact cross-arm output identity where deterministic',
        'Runfiles file-content coverage', 'Unsupported payload registration closure']})
benchmark.dump(destination / 'capture.json', {'files': captured,
    'assessment_sha256': benchmark.sha(destination / 'assessment.json'),
    'capture_script_sha256': benchmark.sha(__file__)})
print(json.dumps({'status': 'THREE_ARM_CAPABILITY_PASS', 'files': len(captured),
                  'evidence': str(destination), 'qualification': 'M3_HOLD'}))
