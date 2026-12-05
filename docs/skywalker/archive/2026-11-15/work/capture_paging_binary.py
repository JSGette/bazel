from pathlib import Path
import hashlib
import json
import os
import shutil
import sys

runtime = Path('/mnt/skywalker-20261113')
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
label = sys.argv[1] if len(sys.argv) > 1 else 'paging06'
if not label.replace('-', '').isalnum():
    raise ValueError('invalid snapshot label')
record = json.loads((work / 'results/skywalker-paging' / (label + '-commit.json')).read_text())
state = os.environ.get('SKYWALKER_VALIDATION_STATE')
if state is not None:
    if state != '/home/jgett/skywalker-validation-20261114':
        raise ValueError('unexpected validation state')
    base = Path(state) / 'output-base'
    if base.resolve(strict=True) != base:
        raise ValueError('noncanonical validation output base')
    build_log = work / 'results/skywalker-paging' / (label + '-binary-build.log')
else:
    base = runtime / 'candidate-output'
    build_log = runtime / ('logs/build-' + label + '.log')
if not build_log.is_file():
    raise FileNotFoundError(build_log)
source = base / 'execroot/_main/bazel-out/k8-fastbuild/bin/src/bazel-dev'
target = runtime / 'binaries' / ('skywalker-' + record['revision'][:8] + '-linux-x86_64')
with source.open('rb') as src, target.open('xb') as dst:
    shutil.copyfileobj(src, dst)
target.chmod(0o755)
with target.open('rb') as data:
    digest = hashlib.file_digest(data, 'sha256').hexdigest()
record.update(binary=str(target), binary_sha256=digest, binary_bytes=target.stat().st_size,
              build_log=str(build_log), build_output_base=str(base),
              platform='Linux x86_64 Ubuntu/WSL2', performance_claim=False)
with (work / 'results/skywalker-paging' / (label + '-binary.json')).open('x') as output:
    output.write(json.dumps(record, indent=2) + '\n')
print(json.dumps(record))
