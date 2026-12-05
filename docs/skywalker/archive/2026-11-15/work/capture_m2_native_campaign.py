"""Capture bounded native campaign outputs and independently replay their fixed protocol."""
import argparse
import datetime
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import xml.etree.ElementTree as ET
import zipfile

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
STATE = Path('/home/jgett/skywalker-validation-20261114')
TARGET = Path('skyframe/InvocationDependencyCampaignTest')
HEADER = {
    'schema': 'native-invocation-campaign-v1', 'seed_first': 0, 'seed_last': 9999,
    'expected_cases': 10000, 'expected_evaluations': 20000, 'max_nodes': 48,
    'max_declared_edges': 96, 'max_workers': 2, 'max_ledger_workers': 1,
    'max_ledger_bytes': 4096, 'max_pending_ledger_operations': 16,
    'edgeless_cases': 5000, 'rewind_cases': 2500, 'evaluation_timeout_ms': 5000,
    'cleanup_timeout_ms': 5000, 'campaign_timeout_seconds': 840,
    'external_timeout_seconds': 900, 'hydration_scope': 'gated-readiness-not-physical-paging',
    'whole_heap_claim': False, 'bazel_provider_closure_claim': False,
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def strict_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'duplicate JSON field: ' + key)
        result[key] = value
    return result


def read_json(path):
    return json.loads(path.read_text(), object_pairs_hook=strict_object)


def exact_fields(actual, expected):
    return (isinstance(actual, dict) and set(actual) == set(expected)
            and all(type(actual[key]) is type(value) and actual[key] == value
                    for key, value in expected.items()))


def assess_rows(path):
    """A failed run may have a valid prefix, but only all fixed rows plus footer pass."""
    require(path.stat().st_size <= 11 * 1024 * 1024, 'oversized campaign report')
    completed, edgeless, rewinds = 0, 0, 0
    digest = hashlib.sha256()
    footer = None
    with path.open('rb') as stream:
        line = stream.readline(4097)
        require(len(line) <= 4096 and line.endswith(b'\n'), 'invalid campaign header framing')
        require(exact_fields(json.loads(line, object_pairs_hook=strict_object), HEADER),
                'protocol header mismatch')
        for line in stream:
            require(footer is None, 'data after campaign footer')
            require(len(line) <= 1024 and line.endswith(b'\n'), 'invalid campaign row framing')
            row = json.loads(line, object_pairs_hook=strict_object)
            if 'status' in row:
                footer = row
                continue
            require(completed < 10000, 'too many seeds')
            expected = {
                'seed': completed, 'evaluations': 2, 'keeps_edges': completed % 2 == 0,
                'workers': 1 + ((completed >> 2) & 1),
                'rewinds': int(completed % 4 == 0), 'receipts': 9, 'cursor_drops': 1,
                'hydration_scope': 'gated-readiness', 'hydrations': 1,
                'active_scopes': 0, 'active_leases': 0,
            }
            require(set(row) == set(expected) | {'nodes', 'shape_sha256'}, 'unexpected seed fields')
            for key, value in expected.items():
                require(type(row[key]) is type(value) and row[key] == value,
                        'seed ' + str(completed) + ' mismatched ' + key)
            require(type(row['nodes']) is int and 1 <= row['nodes'] <= 48, 'node bound exceeded')
            require(isinstance(row['shape_sha256'], str)
                    and re.fullmatch(r'[0-9a-f]{64}', row['shape_sha256']), 'invalid shape digest')
            digest.update(line)
            edgeless += not row['keeps_edges']
            rewinds += row['rewinds']
            completed += 1
    if footer is not None:
        require(completed == 10000 and edgeless == 5000 and rewinds == 2500,
                'incomplete fixed campaign')
        require(exact_fields(footer, {
            'status': 'FINITE_NATIVE_CAMPAIGN_PASS', 'completed_cases': 10000,
            'completed_evaluations': 20000, 'seed_rows_sha256': digest.hexdigest(),
            'M2_complete': False, 'performance_claim': False,
        }), 'campaign footer mismatch')
    return {'status': 'PASS' if footer else 'INCOMPLETE', 'completed_cases': completed,
            'completed_evaluations': completed * 2, 'edgeless_cases': edgeless,
            'rewind_cases': rewinds, 'seed_rows_sha256': digest.hexdigest(),
            'M2_complete': False, 'performance_claim': False}


def allowed_output(name, size):
    path = PurePosixPath(name)
    require(len(path.parts) == 1 and path.name == name, 'unexpected output path')
    if name == 'native-invocation-campaign.jsonl':
        require(size <= 11 * 1024 * 1024, 'oversized JSONL')
    else:
        require(re.fullmatch(r'failed-seed-[0-9]{1,4}-request-[01]\.receipts', name)
                and size <= 4096, 'unexpected failed ledger')


def assess_junit(path, command):
    root = ET.parse(path)
    suites = list(root.iter('testsuite'))
    require(len(suites) == 1 and suites[0].get('name') ==
            'com.google.devtools.build.skyframe.InvocationDependencyCampaignTest', 'unexpected JUnit suite')
    timestamp = datetime.datetime.fromisoformat(suites[0].get('timestamp', '').replace('Z', '+00:00'))
    require(timestamp.tzinfo is not None, 'JUnit timestamp has no timezone')
    started_ns = int(timestamp.timestamp() * 1_000_000_000)
    require(command['started_unix_ns'] - 1_000_000 <= started_ns <= command['finished_unix_ns'],
            'stale JUnit evidence outside registered command')
    cases = list(root.iter('testcase'))
    require(len(cases) == 1 and cases[0].get('name') == 'tenThousandSeededNativeGraphAndRequestOrders',
            'unexpected JUnit case')
    return all(case.find(name) is None for case in cases for name in ('failure', 'error', 'skipped'))


def capture(label):
    require(re.fullmatch(r'paging[0-9]+', label), 'invalid snapshot label')
    evidence = WORK / 'results/skywalker-paging'
    destination = evidence / (label + '-campaign-raw')
    destination.mkdir(exist_ok=False)
    shutil.copyfile(Path(__file__), destination / 'capture-helper.py')
    inputs = {
        'registration.json': evidence / (label + '-m2-campaign-registration.json'),
        'command.json': evidence / (label + '-m2-campaign-command.json'),
        'native-command.log': evidence / (label + '-m2-native-campaign.log'),
        'snapshot.json': WORK / 'build-snapshots' / label / 'candidate-snapshot.json',
        'overlay-verification.json': evidence / (label + '-overlay-verification.json'),
    }
    captured = evidence / (label + '-campaign')
    inputs.update({name: captured / TARGET / name for name in ('test.log', 'test.xml')})
    inputs['junit-summary.json'] = captured / 'summary.json'
    for name, source in inputs.items():
        require(source.is_file() and source.stat().st_size <= 16 * 1024 * 1024,
                'missing or oversized input: ' + str(source))
        shutil.copyfile(source, destination / name)
    source = (STATE / 'output-base/execroot/_main/bazel-out/k8-fastbuild/testlogs/'
              'src/test/java/com/google/devtools/build' / TARGET / 'test.outputs')
    outputs = destination / 'outputs'
    outputs.mkdir()
    archive = source / 'outputs.zip'
    if archive.exists():
        require(not archive.is_symlink() and archive.stat().st_size <= 12 * 1024 * 1024,
                'invalid output archive')
        shutil.copyfile(archive, destination / 'outputs.zip')
        with zipfile.ZipFile(destination / 'outputs.zip') as zf:
            infos = zf.infolist()
            require(1 <= len(infos) <= 3 and len({i.filename for i in infos}) == len(infos),
                    'invalid archive entries')
            for info in infos:
                allowed_output(info.filename, info.file_size)
                require(not stat.S_ISLNK(info.external_attr >> 16), 'symlink in output archive')
                (outputs / info.filename).write_bytes(zf.read(info))
    else:
        files = list(source.iterdir())
        require(1 <= len(files) <= 3, 'unexpected output count')
        for path in files:
            require(path.is_file() and not path.is_symlink(), 'non-regular output')
            allowed_output(path.name, path.stat().st_size)
            shutil.copyfile(path, outputs / path.name)
    registration, command = read_json(destination / 'registration.json'), read_json(destination / 'command.json')
    require(registration['snapshot'] == command['snapshot'] == label, 'snapshot binding mismatch')
    require(command['registration_sha256'] == sha(destination / 'registration.json')
            and command['log_sha256'] == sha(destination / 'native-command.log'), 'command binding mismatch')
    require(registration['snapshot_manifest_sha256'] == sha(destination / 'snapshot.json'),
            'manifest binding mismatch')
    manifest = read_json(destination / 'snapshot.json')
    require(all(manifest['files'][name] == value for name, value in registration['source_sha256'].items()),
            'registered source mismatch')
    overlay = read_json(destination / 'overlay-verification.json')
    require(overlay['snapshot'] == label and overlay['failures'] == []
            and overlay['manifest_sha256'] == sha(destination / 'snapshot.json'), 'unverified mirror')
    junit_pass = assess_junit(destination / 'test.xml', command)
    assessment = assess_rows(outputs / 'native-invocation-campaign.jsonl')
    assessment.update(snapshot=label, junit_pass=junit_pass, command_returncode=command['returncode'])
    passed = assessment['status'] == 'PASS' and junit_pass and command['returncode'] == 0
    require(not passed or len(list(outputs.iterdir())) == 1, 'failed ledgers beside PASS')
    assessment['status'] = 'FINITE_NATIVE_CAMPAIGN_PASS' if passed else 'FAILED_CAMPAIGN_PRESERVED'
    assessment['qualification'] = 'M2_HOLD'
    (destination / 'assessment.json').write_text(json.dumps(assessment, indent=2) + '\n')
    files = {p.relative_to(destination).as_posix(): {'bytes': p.stat().st_size, 'sha256': sha(p)}
             for p in sorted(destination.rglob('*')) if p.is_file()}
    (destination / 'capture.json').write_text(json.dumps({
        'snapshot': label, 'capture_helper_sha256': sha(Path(__file__)), 'files': files,
    }, indent=2) + '\n')
    print(json.dumps({'destination': str(destination), **assessment}))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('label')
    capture(parser.parse_args().label)
