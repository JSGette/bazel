"""Read existing action evidence and snapshot resolved toolchain files; never build."""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import time


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def dump(path, value):
    path.write_text(json.dumps(value, sort_keys=True, indent=2) + '\n')


def query(argv):
    result = subprocess.run(argv, capture_output=True, text=True, timeout=30,
                            env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'})
    return {'argv': argv, 'returncode': result.returncode,
            'stdout': result.stdout, 'stderr': result.stderr}


def file_record(path):
    path = Path(path)
    if not path.exists():
        return {'path': str(path), 'missing': True}
    resolved = path.resolve()
    stat = resolved.stat()
    return {'path': str(path), 'resolved': str(resolved), 'size': stat.st_size,
            'sha256': sha(resolved), 'mtime_ns': stat.st_mtime_ns}


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('root', type=Path)
parser.add_argument('output', type=Path)
args = parser.parse_args()
root, out = args.root.resolve(), args.output.resolve()
out.mkdir(parents=True, exist_ok=False)
start = time.time_ns()
raw = (root / 'execution.json').read_text()
decoder, offset, records = json.JSONDecoder(), 0, []
while offset < len(raw):
    if raw[offset].isspace():
        offset += 1
        continue
    row, offset = decoder.raw_decode(raw, offset)
    records.append(row)
go_rows = [row for row in records if row.get('mnemonic', '').startswith('Go')]
compact = [{key: value for key, value in row.items()
            if key not in ('inputs', 'actualOutputs', 'listedOutputs', 'metrics')}
           for row in go_rows]
dump(out / 'recorded-go-actions.json', compact)
sdk = root / 'base/external/+go_sdk+go_default_sdk'
sdk_prefix = 'external/+go_sdk+go_default_sdk/'
observed = {}
conflicts = []
for row in go_rows:
    for item in row['inputs']:
        if item['path'].startswith(sdk_prefix):
            name = item['path'][len(sdk_prefix):]
            digest = item.get('digest', {})
            if name in observed and observed[name] != digest:
                conflicts.append(name)
            observed[name] = digest
sdk_inputs = []
for name, digest in sorted(observed.items()):
    actual = file_record(sdk / name)
    actual.update(relative_path=name, recorded_digest=digest,
                  matches_recorded_digest=actual.get('sha256') == digest.get('hash'))
    sdk_inputs.append(actual)
dump(out / 'recorded-sdk-inputs.json', sdk_inputs)
cache = root / 'repo-cache/content_addressable/sha256'
metadata = None
archive_row = None
for candidate in cache.glob('*/file'):
    if candidate.stat().st_size > 3000000:
        continue
    content = candidate.read_bytes()
    if b'go1.26.7.linux-amd64.tar.gz' not in content:
        continue
    try:
        releases = json.loads(content)
    except ValueError:
        continue
    if not isinstance(releases, list):
        continue
    for release in releases:
        if release.get('version') == 'go1.26.7':
            for row in release['files']:
                if row['filename'] == 'go1.26.7.linux-amd64.tar.gz':
                    metadata, archive_row = file_record(candidate), row
assert archive_row is not None
archive = cache / archive_row['sha256'] / 'file'
archive_actual = file_record(archive)
assert archive_actual['sha256'] == archive_row['sha256']
archive_inventory = []
archive_mismatches = []
with tarfile.open(archive, mode='r|gz') as tar:
    for item in tar:
        name = item.name.removeprefix('go/').rstrip('/')
        if not name or item.isdir():
            continue
        row = {'path': name, 'mode': item.mode, 'size': item.size}
        if item.isfile():
            with tar.extractfile(item) as stream:
                row['sha256'] = hashlib.file_digest(stream, 'sha256').hexdigest()
            current = sdk / name
            row['matches_extracted_file'] = current.is_file() and sha(current) == row['sha256']
            if not row['matches_extracted_file']:
                archive_mismatches.append(name)
        else:
            row.update(type=str(item.type), linkname=item.linkname)
        archive_inventory.append(row)
dump(out / 'sdk-archive-members.json', archive_inventory)
ccroot = root / 'base/external/rules_cc++cc_configure_extension+local_config_cc'
ccbuild = (ccroot / 'BUILD').read_text()
include_dirs = re.search(r'cxx_builtin_include_directories = \[(.*?)\]', ccbuild, re.S).group(1)
include_dirs = re.findall(r'"([^"]+)"', include_dirs)
tool_paths = re.search(r'tool_paths = \{(.*?)\}', ccbuild, re.S).group(1)
tools = dict(re.findall(r'"([^"]+)": "([^"]+)"', tool_paths))
queries = [query(['/usr/bin/gcc', flag]) for flag in
           ['--version', '-dumpmachine', '-dumpfullversion', '-print-sysroot', '-print-search-dirs']]
extra = ['/usr/bin/ld.gold', '/usr/bin/as', '/usr/bin/g++']
for name in ('cc1', 'cc1plus', 'collect2', 'lto-wrapper'):
    result = query(['/usr/bin/gcc', '-print-prog-name=' + name])
    queries.append(result)
    extra.append(result['stdout'].strip())
for name in ('crt1.o', 'Scrt1.o', 'crti.o', 'crtn.o', 'crtbegin.o', 'crtend.o',
             'libgcc.a', 'libgcc_s.so.1', 'libstdc++.so', 'libc.so', 'libm.so'):
    result = query(['/usr/bin/gcc', '-print-file-name=' + name])
    queries.append(result)
    extra.append(result['stdout'].strip())
native_tools = [file_record(value if value.startswith('/') else ccroot / value)
                for value in dict.fromkeys([*tools.values(), *extra])]
before_tools = json.loads((root / 'host-toolchain-candidates.json').read_text())['tools']
prepost = [{'name': row['name'], 'same_digest_now': sha(row['path']) == row['sha256']}
           for row in before_tools if row.get('available', True)]
headers = {}
for directory in include_dirs:
    for base, dirs, files in os.walk(directory, followlinks=False):
        for name in files:
            path = Path(base) / name
            if path.is_file():
                headers[str(path)] = file_record(path)
dump(out / 'native-header-inventory-after-run.json', headers)
lib_dir = Path('/usr/lib/x86_64-linux-gnu')
runtime_names = ('libc.so.6', 'libm.so.6', 'libstdc++.so.6', 'libgcc_s.so.1',
                 'libpthread.so.0', 'libdl.so.2', 'librt.so.1', 'ld-linux-x86-64.so.2')
runtimes = [file_record(lib_dir / name) for name in runtime_names]
binary = root / 'base/execroot/io_bazel_rules_go/bazel-out/k8-fastbuild/bin/tests/core/cgo/opts_test_/opts_test'
if not binary.exists():
    matches = list((root / 'base/execroot').glob('*/bazel-out/k8-fastbuild/bin/tests/core/cgo/opts_test_/opts_test'))
    assert len(matches) == 1
    binary = matches[0]
queries += [query(['/usr/bin/readelf', '-d', str(binary)]),
            query(['/usr/bin/readelf', '-l', str(binary)]),
            query(['/usr/bin/dpkg-query', '-W', 'gcc-13', 'g++-13', 'binutils',
                   'libc6', 'libc6-dev', 'libgcc-13-dev', 'libstdc++-13-dev'])]
dump(out / 'native-query-evidence.json', queries)
config_files = [file_record(ccroot / name) for name in
                ('BUILD', 'cc_toolchain_config.bzl', 'builtin_include_directory_paths')]
config_files += [file_record(root / 'base/external/rules_cc+/MODULE.bazel'),
                 file_record(root / 'base/external/platforms+host_platform+host_platform/BUILD.bazel')]
dump(out / 'attestation.json', {
    'status': 'PARTIAL_RESOLVED_TOOLCHAIN_ATTESTATION', 'started_ns': start,
    'finished_ns': time.time_ns(), 'evidence_root': str(root),
    'execution_log': file_record(root / 'execution.json'),
    'manifest': file_record(root / 'manifest.json'),
    'sdk': {'resolved_root': str(sdk.resolve()), 'version': (sdk / 'VERSION').read_text(),
            'archive_metadata': archive_row, 'archive_metadata_file': metadata,
            'archive_file': archive_actual, 'archive_members': len(archive_inventory),
            'archive_vs_extracted_mismatches': archive_mismatches,
            'recorded_input_count': len(sdk_inputs), 'recorded_input_conflicts': conflicts,
            'recorded_input_digest_mismatches': [r['relative_path'] for r in sdk_inputs
                                                 if not r['matches_recorded_digest']],
            'recorded_input_manifest': file_record(out / 'recorded-sdk-inputs.json'),
            'archive_member_manifest': file_record(out / 'sdk-archive-members.json')},
    'action_mnemonics': dict(Counter(row['mnemonic'] for row in records)),
    'go_action_contexts': sorted({tuple((e['name'], e['value']) for e in row['environmentVariables']
                                     if e['name'] in ('CC', 'GOOS', 'GOARCH', 'CGO_ENABLED',
                                                      'GOTOOLCHAIN', 'PATH')) for row in go_rows}),
    'native_tools_after_run': native_tools, 'host_candidate_prepost': prepost,
    'runtime_candidates_after_run': runtimes, 'native_config_files': config_files,
    'configured_include_dirs': include_dirs, 'header_file_count': len(headers),
    'header_manifest': file_record(out / 'native-header-inventory-after-run.json'),
    'gaps': [
        'Native tools/headers/libraries are host absolute paths; no immutable toolchain snapshot was admitted before this run.',
        'Recorded Go spawn inputs attest the SDK bytes, but execution.json does not enumerate compiler subprocess execs or all host file opens.',
        'Header inventory is a post-run snapshot of configured search directories, not proof of the exact headers read at execution time.',
        'Runtime candidates and readelf metadata are not a complete loader resolution or sysroot file-open trace.',
        'Only gcc/g++/ld/ar PATH candidates have before/after hashes; helper, header and library hashes were collected after the run.',
        'The generated Go stdlib is an action output under the recorded host-toolchain environment, not the downloaded SDK tree.',
        'No M1/M2/M3 identity or economics gate is promoted by this provenance capture.'
    ], 'qualification': 'M3_HOLD', 'performance_claim': False})
print(json.dumps({'output': str(out), 'sdk_inputs': len(sdk_inputs),
                  'archive_members': len(archive_inventory), 'archive_mismatches': archive_mismatches,
                  'native_headers': len(headers), 'native_prepost': prepost}))
