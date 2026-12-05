"""Execute one registered workload command; this is a capability probe, not an M3 gate."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
from urllib.parse import unquote, urlparse

sys.path.insert(0, str(Path(__file__).parent / 'skywalker/scripts/skywalker'))
import benchmark

parser = argparse.ArgumentParser()
parser.add_argument('manifest', type=Path)
parser.add_argument('name')
args = parser.parse_args()
manifest = json.loads(args.manifest.read_text())
command = next(c for c in manifest['commands'] if c['name'] == args.name)
assert benchmark.sha(manifest['binary']) == manifest['binary_sha256']
assert benchmark.sha(command['inventory']) == command['inventory_sha256']
root = Path(command['create_new_directories'][0]).parent
root.mkdir(parents=True, exist_ok=False)
for directory in command['create_new_directories']:
    Path(directory).mkdir()
before = benchmark.snapshot(command['cwd'])
registered = json.loads(Path(command['inventory']).read_text())
assert set(before) == set(registered), 'snapshot membership differs from capture'
for key, value in registered.items():
    observed = before[key]
    assert observed['kind'] == value['kind'], key
    if value['kind'] == 'file':
        assert observed['sha256'] == value['sha256'], key
    elif value['kind'] == 'symlink':
        assert observed['target'] == value['target'], key
env = {key: os.environ[key] for key in benchmark.SAFE_ENV if key in os.environ}
env.update(command['environment'])
benchmark.dump(root / 'manifest.json', {'registered': command, 'binary_sha256': manifest['binary_sha256'],
    'environment': env, 'performance_claim': False,
    'not_proven': ['native graph eviction', '100% semantic persistence coverage', 'M3 qualification']})
benchmark.dump(root / 'sources-before.json', before)
result = benchmark.execute(command['argv'], command['cwd'], env, root, 900, str(root / 'base'), 0.5)
result['bep'] = benchmark.bep_result(root / 'bep.jsonl')
result['output_oracle'] = {'status': 'NOT_RUN'}
try:
    if result['returncode'] == 0 and args.name == 'rules_go_pure':
        files = []
        for line in (root / 'bep.jsonl').read_text().splitlines():
            event = json.loads(line)
            for file in event.get('namedSetOfFiles', {}).get('files', []):
                uri = file.get('uri', '')
                if uri.startswith('file://'):
                    path = Path(unquote(urlparse(uri).path))
                    if path.name == 'hello' and path.is_file():
                        files.append(path)
        files = sorted(set(files))
        if len(files) != 1:
            raise RuntimeError('expected exactly one Go hello output, observed: ' + repr(files))
        ran = subprocess.run([str(files[0])], env=env, capture_output=True, timeout=30)
        result['output_oracle'] = {'path': str(files[0]), 'sha256': benchmark.sha(files[0]),
            'returncode': ran.returncode, 'stdout': ran.stdout.decode(), 'stderr': ran.stderr.decode(),
            'status': 'PASS' if ran.returncode == 0 and ran.stdout == b'Hello, world!\n' else 'FAIL'}
finally:
    shutdown = root / 'shutdown'
    shutdown.mkdir()
    benchmark.dump(shutdown / 'result.json', benchmark.execute(command['shutdown_argv'], command['cwd'],
        env, shutdown, 60, str(root / 'base'), 0.5))
    after = benchmark.snapshot(command['cwd'])
    benchmark.dump(root / 'sources-after.json', after)
    result['inputs_unchanged'] = before == after
    result['binary_unchanged'] = benchmark.sha(manifest['binary']) == manifest['binary_sha256']
    result['status'] = ('CAPABILITY_PROBE_PASS' if result['returncode'] == 0
        and result['bep']['complete'] and result['bep']['success'] and result['inputs_unchanged']
        and result['binary_unchanged'] and result['output_oracle']['status'] == 'PASS'
        else 'CAPABILITY_PROBE_FAILED_OR_INCOMPLETE')
    benchmark.dump(root / 'result.json', result)
    print(json.dumps({'status': result['status'], 'returncode': result['returncode'], 'evidence': str(root)}))
