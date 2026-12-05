import hashlib
import json
from pathlib import Path
import os

root = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-cgroup')
registration = json.loads((root / 'bazel-qualification-v1-registration.json').read_text())
toolchain = json.loads((root / 'bazel-qualification-v1-toolchain.json').read_text())
frozen = Path(toolchain['frozen_directory'])
for name, expected in registration['frozen_source_sha256'].items():
    if hashlib.sha256((frozen / name).read_bytes()).hexdigest() != expected:
        raise RuntimeError('frozen harness source changed: ' + name)
for path, expected in ((toolchain['launcher'], toolchain['launcher_sha256']),
                       (toolchain['python'], toolchain['python_sha256']),
                       (registration['binary']['binary'], registration['binary']['binary_sha256'])):
    if hashlib.sha256(Path(path).read_bytes()).hexdigest() != expected:
        raise RuntimeError('registered executable changed: ' + path)
runroot = Path(registration['runroot_must_not_exist'])
if runroot.exists() or not os.path.ismount('/mnt/skywalker-20261113'):
    raise RuntimeError('runroot/mount preflight failed')
print(json.dumps({'status': 'REGISTERED_INPUTS_VERIFIED', 'workload_executed': False,
                  'uid': os.getuid(), 'runroot': str(runroot)}))
