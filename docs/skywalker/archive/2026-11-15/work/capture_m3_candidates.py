"""Preserve actual native-test results and explicit paging/coverage limitations."""
from collections import Counter
from pathlib import Path
import hashlib
import json
import re
import shutil
import sqlite3
import struct
from urllib.parse import quote

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
runtime = Path('/mnt/skywalker-20261113')
dest = work / 'results/skywalker-m3-tests/candidate-2ff10938-v2-evidence-verified'
dest.mkdir(exist_ok=False)

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def read(path):
    return json.loads(path.read_text())

def dump(path, value):
    path.write_text(json.dumps(value, indent=2) + '\n')

arms = {}
for variant in ('ordinary', 'action-paging-zero'):
    source = runtime / ('evidence/m3-test-capability-candidate-2ff10938-' + variant + '-v2-20261114/rules_go_cgo_runfiles_test')
    target = dest / variant
    target.mkdir()
    for path in source.iterdir():
        if path.is_file() and not path.is_symlink():
            shutil.copyfile(path, target / path.name)
    shutil.copytree(source / 'shutdown', target / 'shutdown')
    result = read(source / 'result.json')
    assert result['status'] == 'CAPABILITY_EVIDENCE_PASS'
    copied_tests = {}
    for label, row in result['test_oracle']['tests'].items():
        xml = Path(row['path'])
        assert sha(xml) == row['sha256']
        xml_dest = target / 'testlogs' / label.removeprefix('//').replace(':', '/')
        xml_dest.mkdir(parents=True)
        for name in ('test.xml', 'test.log'):
            if (xml.parent / name).is_file():
                shutil.copyfile(xml.parent / name, xml_dest / name)
        copied_tests[label] = str((xml_dest / 'test.xml').relative_to(dest))
    log = (source / 'console.log').read_text()
    snapshots = [{key: int(value) for key, value in re.findall(r'(\w+)=(\d+)', raw)}
                 for raw in re.findall(r'Snapshot\[([^\n]+)\]', log)]
    unsupported = re.findall(r'unsupported registration attempts: \{([^\n]+)\}', log)
    arms[variant] = {'status': result['status'], 'tests': copied_tests,
        'inputs_unchanged': result['inputs_unchanged'], 'binary_unchanged': result['binary_unchanged'],
        'shutdown_returncode': result['shutdown_returncode'],
        'test_spawns': result['test_oracle']['test_spawns'],
        'header_producers': result['test_oracle']['header_producers'],
        'snapshots': snapshots, 'unsupported_registration_attempts': unsupported}
    if variant == 'action-paging-zero':
        assert len(snapshots) == 1 and snapshots[0]['encodedResidentTargetBytes'] == 0
        assert snapshots[0]['publications'] > 0 and snapshots[0]['deserializations'] > 0
        assert snapshots[0]['failures'] == 0
        database = source / 'base/skywalker/action-values.sqlite'
        before = sha(database)
        connection = sqlite3.connect('file:' + quote(str(database)) + '?mode=ro', uri=True)
        try:
            integrity = connection.execute('PRAGMA integrity_check').fetchall()
            rows = connection.execute('SELECT digest,data FROM chunks ORDER BY digest').fetchall()
            roots = connection.execute('SELECT semantic_key,snapshot,codec,value,certificate FROM completed ORDER BY semantic_key').fetchall()
            assert integrity == [('ok',)]
            for digest, data in rows:
                children = [row[0] for row in connection.execute(
                    'SELECT child FROM edges WHERE parent=? ORDER BY child', (digest,))]
                encoded = b'SkyWalkerChunkV1' + struct.pack('>II', len(data), len(children))
                encoded += b''.join(bytes.fromhex(child) for child in children) + data
                assert hashlib.sha256(encoded).hexdigest() == digest
            storage = {'database_sha256': before, 'database_bytes': database.stat().st_size,
                'integrity_check': integrity, 'chunk_count': len(rows),
                'chunk_size_histogram': dict(sorted(Counter(len(data) for _, data in rows).items())),
                'retained_candidates': [{'semantic_key': row[0], 'snapshot': row[1], 'codec': row[2],
                                         'value_digest': row[3], 'certificate_digest': row[4]} for row in roots],
                'edge_count': connection.execute('SELECT count(*) FROM edges').fetchone()[0],
                'scope': 'Post-shutdown action-payload store shape; not graph identity coverage or an access-order/latency trace'}
        finally:
            connection.close()
        assert sha(database) == before
        dump(target / 'action-store-shape.json', storage)
        arms[variant]['store_shape'] = str((target / 'action-store-shape.json').relative_to(dest))

upstream = work / 'results/skywalker-m3-tests/upstream-v2-toolchain-attestation'
comparisons = {}
for variant in arms:
    candidate = work / ('results/skywalker-m3-tests/candidate-2ff10938-' + variant + '-v2-toolchain-attestation')
    left, right = read(upstream / 'attestation.json'), read(candidate / 'attestation.json')
    def files(rows):
        return sorted((Path(row['path']).name, row.get('sha256'), row.get('missing', False)) for row in rows)
    def sdk_inputs(folder):
        return sorted((row['relative_path'], row['recorded_digest']['hash'])
                      for row in read(folder / 'recorded-sdk-inputs.json'))
    def action_contexts(folder):
        return Counter(json.dumps({key: row.get(key) for key in
            ('mnemonic', 'targetLabel', 'commandArgs', 'environmentVariables')}, sort_keys=True)
            for row in read(folder / 'recorded-go-actions.json'))
    comparisons[variant] = {
        'go_archive_same': left['sdk']['archive_file']['sha256'] == right['sdk']['archive_file']['sha256'],
        'sdk_recorded_inputs_same': sdk_inputs(upstream) == sdk_inputs(candidate),
        'native_generated_config_files_same': files(left['native_config_files']) == files(right['native_config_files']),
        'native_tool_files_same': files(left['native_tools_after_run']) == files(right['native_tools_after_run']),
        'native_header_snapshot_same': left['header_manifest']['sha256'] == right['header_manifest']['sha256'],
        'runtime_candidates_same': files(left['runtime_candidates_after_run']) == files(right['runtime_candidates_after_run']),
        'go_command_environment_multiset_same': action_contexts(upstream) == action_contexts(candidate),
        'action_mnemonics_same': left['action_mnemonics'] == right['action_mnemonics'],
        'scope': 'Compared with pinned upstream; native sysroot capture remains post-run and incomplete'}

report = {'revision': '2ff10938d46187dcf2d20748272236ad604ac81f', 'arms': arms,
          'toolchain_comparison_to_upstream': comparisons, 'performance_claim': False,
          'qualification': 'M3_HOLD',
          'limits': ['11 registration attempts bypass action paging; full identity coverage is not established.',
                    '40 cold compatibility-path reads are observed; these are not necessarily physical I/O.',
                    'Only action payloads page automatically; graph metadata and general providers remain resident.',
                    'No remote minimal-materialization proof, complete cache/edit/newcomer matrix or cost qualification.',
                    'The two real tests and three header producers establish capability, not milestone completion.']}
dump(dest / 'summary.json', report)
hashes = {str(path.relative_to(dest)): sha(path) for path in sorted(dest.rglob('*')) if path.is_file()}
dump(dest / 'evidence-sha256.json', hashes)
print(json.dumps({'evidence': str(dest), 'files': len(hashes), 'toolchain_comparison': comparisons}))
