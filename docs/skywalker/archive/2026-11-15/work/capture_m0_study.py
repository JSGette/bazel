"""Capture bounded raw instrumentation evidence; never copy output bases or caches."""
from pathlib import Path
import hashlib
import json
import re
import sys

version = sys.argv[1]
assert re.fullmatch(r'v[1-9][0-9]*(?:-[1-9][0-9]*)?(?:-(?:preflight|study)-[1-9][0-9]*)?', version)
root = Path('/home/jgett/skywalker-m0-' + version)
assert root.resolve(strict=True) == root
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
destination = work / 'results/skywalker-m0' / version
destination.mkdir(parents=True, exist_ok=False)
manifest = {}

def capture(source, relative):
    if not source.is_file():
        return
    if source.stat().st_size > 32 * 1024**2:
        raise ValueError('Unexpectedly large evidence: ' + str(source))
    data = source.read_bytes()
    output = destination / relative
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(data)
    digest = hashlib.sha256(data).hexdigest()
    assert hashlib.sha256(source.read_bytes()).hexdigest() == digest
    manifest[str(relative)] = digest

for name in ('registration.json', 'host-before.json', 'runs.json', 'assessment.json', 'execution-mode.json'):
    capture(root / name, Path(name))
registration = json.loads((root / 'registration.json').read_text())
v5 = registration.get('schema') == 'skywalker-m0-native-instrumentation-v5'
for pin in registration['config']['source_pins'].values():
    source = Path(pin['path'])
    assert hashlib.sha256(source.read_bytes()).hexdigest() == pin['sha256']
    capture(source, Path('frozen-tools') / source.name)
rows = json.loads((root / 'runs.json').read_text())
for row in rows:
    arm = row['arm']
    stage = row['stage']
    block = row['block']
    assert arm in ('observed', 'boundary_only') and stage in ('pilot', 'confirmation')
    assert isinstance(block, int) and 0 <= block < 30
    name = f'{stage}-{block:03d}-{arm}'
    capture(root / (name + '-result.json'), Path(name + '-result.json'))
    run = root / name
    for filename in ('run.json', 'control.py', 'control-result.json', 'build.stdout', 'build.stderr',
                     'shutdown.stdout', 'shutdown.stderr', 'control.stdout', 'control.stderr',
                     'observer.stdout', 'observer.stderr', 'observer-samples.jsonl',
                     'raw-final-counters.json', 'execution.json', 'bep.jsonl',
                     'native-timing-v4.trace', 'native-timing-v5.trace', 'native-timing-oracle.json'):
        capture(run / filename, Path(name) / filename)
    for partial in sorted(run.glob('native-timing-v*.trace.partial.*')):
        capture(partial, Path(name) / partial.name)
    for folder in ('workspace', 'gates'):
        if (run / folder).is_dir():
            for source in (run / folder).iterdir():
                if source.is_file() and not source.is_symlink():
                    capture(source, Path(name) / folder / source.name)
    for identity in range(registration['config']['actions']):
        filename = f'record_{identity:03d}.json'
        source = run / 'links/bazel-bin' / filename
        if source.is_file():
            assert source.resolve().is_relative_to((run / 'base').resolve())
            capture(source, Path(name) / ('links/bazel-bin' if v5 else 'outputs') / filename)
assessment = (json.loads((root / 'assessment.json').read_text())
              if (root / 'assessment.json').is_file() else {'status': 'FAILED_BEFORE_ASSESSMENT'})
summary = {'registration_sha256': hashlib.sha256((root / 'registration.json').read_bytes()).hexdigest(),
    'capture_script_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
    'study_status': assessment['status'], 'invocations': len(rows),
    'successful_invocations': sum(r.get('returncode') == 0 and not r.get('oracle_errors') for r in rows),
    'failed_invocations': [{k: r.get(k) for k in ('stage', 'block', 'arm', 'oracle_errors')}
                           for r in rows if r.get('returncode') != 0 or r.get('oracle_errors')],
    'performance_claim': False, 'M0_complete': False,
    'source_run_root': str(root), 'copied_files': len(manifest), 'files_sha256': manifest}
(destination / 'capture.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({key: value for key, value in summary.items() if key != 'files_sha256'}))
