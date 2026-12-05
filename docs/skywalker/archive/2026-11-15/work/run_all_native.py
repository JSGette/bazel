"""Run the union of the evidence collector's declared native targets in one frozen build."""
import ast
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
label, = sys.argv[1:]
if not re.fullmatch(r'paging[0-9]+', label):
    raise ValueError('invalid snapshot label')
if os.environ.get('SKYWALKER_VALIDATION_STATE') != '/home/jgett/skywalker-validation-20261114':
    raise ValueError('dedicated validation state required')
verification = work / 'results/skywalker-paging' / (label + '-overlay-verification.json')
if verification.exists():
    # A focused test or separately registered campaign may have verified this same snapshot.
    # Preserve its immutable proof and recheck every byte before the full regression.
    manifest_path = work / 'build-snapshots' / label / 'candidate-snapshot.json'
    manifest = json.loads(manifest_path.read_text())
    proof = json.loads(verification.read_text())
    assert proof['snapshot'] == label and not proof['failures']
    assert proof['manifest_sha256'] == hashlib.sha256(manifest_path.read_bytes()).hexdigest()
    mirror = Path('/mnt/skywalker-20261113/candidate-source')
    assert all(hashlib.sha256((mirror / name).read_bytes()).hexdigest() == digest
               for name, digest in manifest['files'].items())
else:
    subprocess.run(['python3', str(work / 'verify_frozen_mirror.py'), label], check=True)
names = []
for node in ast.walk(ast.parse((work / 'capture_paging_results.py').read_text())):
    if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == 'targets' for t in node.targets) and isinstance(node.value, ast.List):
        names.extend(ast.literal_eval(node.value))
targets = [
    '//src/test/java/com/google/devtools/build/' + name.rsplit('/', 1)[0] + ':' + name.rsplit('/', 1)[1]
    for name in dict.fromkeys(names)
]
log = work / 'results/skywalker-paging' / f'{label}-all-native.log'
if log.exists():
    raise FileExistsError(log)
print(f'Running {len(targets)} native targets for {label}', flush=True)
result = subprocess.run([
    'bash', str(work / 'run_logged.sh'), str(work / 'test_paging_ct.sh'), str(log), *targets,
])
print(log.read_text()[-12000:], flush=True)
sys.exit(result.returncode)
