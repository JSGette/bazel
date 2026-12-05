"""Bind an immutable qualification command without executing any workload."""
import hashlib
import json
from pathlib import Path
import time

root = Path(__file__).resolve().parent
results = root / 'results/skywalker-cgroup'
binary_path = root / 'results/skywalker-paging/paging10-binary.json'
template_path = results / 'bazel-qualification-v1-registration-template.json'
toolchain_path = results / 'bazel-qualification-v1-toolchain.json'
binary = json.loads(binary_path.read_text())
template = json.loads(template_path.read_text())
toolchain = json.loads(toolchain_path.read_text())
expected_binary = '/mnt/skywalker-20261113/binaries/skywalker-7b1a5d77-linux-x86_64'
expected_hash = 'd40950c155acc7c8fb363332970ccb7f3ae91b395f326709c304b84b31341463'
if binary['binary'] != expected_binary or binary['binary_sha256'] != expected_hash:
    raise RuntimeError('binary metadata differs from explicitly supplied parent pin')
argv = template.pop('argv_template')
for token, replacement in (('<BINARY_FROM_CORRECTED_MANIFEST>', expected_binary),
                           ('<SHA256_FROM_MANIFEST>', expected_hash)):
    if argv.count(token) != 1:
        raise RuntimeError('missing/ambiguous command placeholder')
    argv[argv.index(token)] = replacement
if argv[argv.index('--launcher') + 1] != toolchain['launcher']:
    raise RuntimeError('launcher path does not match frozen toolchain')
if argv[argv.index('--launcher-sha256') + 1] != toolchain['launcher_sha256']:
    raise RuntimeError('launcher digest does not match frozen toolchain')
template.update(status='REGISTERED_WAITING_FOR_ROOT_GO', argv=argv,
                registered_unix_ns=time.time_ns(), binary=binary,
                binary_manifest_path=str(binary_path),
                binary_manifest_sha256=hashlib.sha256(binary_path.read_bytes()).hexdigest(),
                toolchain_manifest_path=str(toolchain_path),
                toolchain_manifest_sha256=hashlib.sha256(toolchain_path.read_bytes()).hexdigest(),
                frozen_source_sha256=toolchain['source_sha256'],
                resource_window='NOT_YET_GRANTED', workload_executed=False)
path = results / 'bazel-qualification-v1-registration.json'
with path.open('x', encoding='utf-8') as stream:
    json.dump(template, stream, indent=2, sort_keys=True)
    stream.write('\n')
print(json.dumps({'registration': str(path), 'status': template['status'],
                  'binary_sha256': expected_hash, 'workload_executed': False}))
