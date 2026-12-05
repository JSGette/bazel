"""Capture one completed diagnostic arm; execute no workloads or native tests."""
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import shutil
import sys

sys.dont_write_bytecode = True
WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
EVIDENCE = WORK / 'results/skywalker-m3-tests/289f7ffe-diagnostics-v1'
BUNDLE = EVIDENCE / 'frozen'
BUNDLE_SHA = 'cff3d987caaed18fcaee653b2327a212c900be414a648e368000d5508d27fcb5'
PRIOR = WORK / 'results/skywalker-m3-tests/f862b1ba-v3-capture'
PRIOR_OUTPUT_SHA = '69a08ebb024052dd62d2df5a9293c6fff2060183a9713ab6f0797d1de6299103'
PRIOR_CAPTURE_SHA = '312c652cf54a2297faa9e3f44d049a49f7fab84caec9e1d1e266739585dd5bc5'
ARM = 'candidate_action_paging_zero'
PREFIX = 'SkyWalker action-payload rejection '
QUOTAS = {'key_function': 96, 'key_class': 96, 'key_label': 192, 'action_label': 192,
          'configuration': 96, 'mnemonic': 96, 'value_class': 128, 'rich_class': 128}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def no_duplicate_keys(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'duplicate JSON field: ' + key)
        result[key] = value
    return result


def loads(text):
    return json.loads(text, object_pairs_hook=no_duplicate_keys)


def read(path):
    return loads(Path(path).read_text(encoding='utf-8'))


def dump(path, value):
    with Path(path).open('x', encoding='utf-8') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')


def integer(value, minimum=0):
    return type(value) is int and minimum <= value <= 2**63 - 1


def encoded_size(value):
    # Match RecordBuilder exactly: controls/non-ASCII use UTF-16 \u escapes, never \n/\t.
    return sum(2 if char in ('"', '\\') else 1 if 32 <= ord(char) <= 126
               else 6 if ord(char) <= 65535 else 12 for char in value)


def parse_diagnostics(console):
    records, summaries = [], []
    for line_number, line in enumerate(console.splitlines(), 1):
        if PREFIX not in line:
            continue
        require(line.count(PREFIX) == 1, 'multiple diagnostics on one console line')
        payload = line.split(PREFIX, 1)[1]
        require(len(PREFIX + payload) <= 4096 and payload.isascii(),
                'diagnostic exceeds ASCII character bound')
        item = loads(payload)
        require(isinstance(item, dict), 'diagnostic must be a JSON object')
        if item.get('type') == 'summary':
            require(set(item) == {'type', 'records', 'omitted', 'limit'}, 'unexpected summary fields')
            require(integer(item['records']) and item['records'] <= 64
                    and integer(item['omitted']) and item['limit'] == 64,
                    'invalid diagnostic summary counters')
            summaries.append({'line': line_number, 'payload': item})
            continue
        require(item.get('type') == 'record', 'unknown diagnostic record type')
        require(set(item) == set(QUOTAS) | {
            'type', 'sequence', 'action_index', 'file_outputs', 'tree_outputs', 'samples', 'truncated'},
            'unexpected diagnostic record fields')
        require(integer(item['sequence'], 1) and item['sequence'] <= 64
                and integer(item['action_index']) and integer(item['file_outputs'])
                and integer(item['tree_outputs']) and type(item['truncated']) is bool,
                'invalid diagnostic record scalars')
        for key, quota in QUOTAS.items():
            value = item[key]
            require(value is None or isinstance(value, str) and encoded_size(value) <= quota,
                    'diagnostic field exceeds escaped quota: ' + key)
        require(isinstance(item['samples'], list) and len(item['samples']) <= 8,
                'diagnostic sample cap exceeded')
        require(all(isinstance(sample, dict) for sample in item['samples']),
                'diagnostic samples must be objects')
        expected_files = min(item['file_outputs'], 8)
        expected_trees = min(item['tree_outputs'], 8 - expected_files)
        require([sample.get('kind') for sample in item['samples']]
                == ['file'] * expected_files + ['tree'] * expected_trees,
                'diagnostic sample cardinality or ordering differs')
        for sample in item['samples']:
            require(set(sample) == {'kind', 'artifact_class', 'metadata_class'},
                    'unexpected sample fields')
            for key in ('artifact_class', 'metadata_class'):
                require(isinstance(sample[key], str) and encoded_size(sample[key]) <= 128,
                        'diagnostic sample field exceeds escaped quota')
        omitted_samples = item['file_outputs'] + item['tree_outputs'] - len(item['samples'])
        require(not omitted_samples or item['truncated'], 'omitted samples lack truncation flag')
        records.append({'line': line_number, 'payload': item, 'omitted_output_samples': omitted_samples})
    require(len(summaries) == 1, 'expected exactly one command diagnostic summary')
    summary = summaries[0]['payload']
    require(len(records) == summary['records'], 'diagnostic record count differs from summary')
    # Quota numbers are claimed before reporter callbacks; concurrent arrival order is not promised.
    require(sorted(row['payload']['sequence'] for row in records) == list(range(1, len(records) + 1)),
            'diagnostic sequence numbers are missing or repeated')
    require(all(row['line'] < summaries[0]['line'] for row in records), 'record follows command summary')
    require(summary['omitted'] == 0 or summary['records'] == 64, 'omission before record cap')
    return {'records': records, 'summary': summary, 'summary_line': summaries[0]['line'],
            'record_arrival_sequences': [row['payload']['sequence'] for row in records],
            'truncated_record_sequences': [row['payload']['sequence'] for row in records
                                           if row['payload']['truncated']],
            'omitted_output_samples': sum(row['omitted_output_samples'] for row in records),
            'omitted_counter_saturated': summary['omitted'] == 2**63 - 1}


def request_trace(console, tests):
    events = [loads(line.split('SKYWALKER ', 1)[1]) for line in console.splitlines()
              if 'SKYWALKER {' in line]
    require(events and len({event['invocation'] for event in events}) == 1,
            'missing request trace or multiple invocations')
    require([event['sequence'] for event in events] == list(range(1, len(events) + 1)),
            'request trace sequence differs')
    counts = Counter(event['event'] for event in events)
    require(counts['request_started'] == counts['request_completed'] == 1
            and events[0]['event'] == 'request_started' and events[0]['subject'] == 'target_window=1'
            and events[-1]['event'] == 'request_completed' and events[-1]['subject'] == 'targets=2',
            'request activation/window/completion differs')
    active, admitted, completed = set(), Counter(), Counter()
    for event in events:
        if event['event'] == 'target_admitted':
            require(not active, 'target window exceeds one')
            active.add(event['subject'])
            admitted[event['subject']] += 1
        elif event['event'] == 'target_completed':
            require(event['subject'] in active, 'target completed without admission')
            active.remove(event['subject'])
            completed[event['subject']] += 1
    require(not active and admitted == completed == Counter({test: 1 for test in tests}),
            'request target completion set differs')
    return {'events': events, 'counts': dict(counts)}


def main():
    require(sys.platform == 'linux', 'Linux source and evidence paths required')
    tool_dir = Path(__file__).resolve().parent
    tool_manifest = read(tool_dir / 'capture-tool-sha256.json')
    require(tool_manifest['script'] == Path(__file__).name and tool_manifest['sha256'] == sha(__file__),
            'capture tool changed after freezing')
    require(sha(BUNDLE / 'bundle-sha256.json') == BUNDLE_SHA, 'diagnostic bundle index changed')
    hashes = read(BUNDLE / 'bundle-sha256.json')
    require(all(not Path(name).is_absolute() and '..' not in Path(name).parts
                and (BUNDLE / name).resolve().is_relative_to(BUNDLE.resolve())
                and sha(BUNDLE / name) == digest for name, digest in hashes.items()),
            'diagnostic bundle member changed')
    require(sha(PRIOR / 'output-equality/assessment.json') == PRIOR_OUTPUT_SHA
            and sha(PRIOR / 'capture.json') == PRIOR_CAPTURE_SHA, 'prior retained proof changed')
    prior_outputs = read(PRIOR / 'output-equality/assessment.json')
    prior_capture = read(PRIOR / 'capture.json')
    prior_assessment = read(PRIOR / 'assessment.json')
    require(sha(PRIOR / 'assessment.json') == prior_capture['assessment_sha256']
            == prior_outputs['source_assessment_sha256'], 'prior capability assessment binding differs')
    expected = prior_outputs['arms']['upstream']
    require(len(expected) == 7, 'prior seven-output proof differs')
    for row in expected.values():
        relative = Path(row['output'])
        require(not relative.is_absolute() and '..' not in relative.parts, 'unsafe prior output path')
        retained = PRIOR / 'output-equality' / relative
        require(retained.resolve().is_relative_to((PRIOR / 'output-equality').resolve())
                and sha(retained) == row['sha256'] and retained.stat().st_size == row['bytes'],
                'retained upstream artifact differs')

    sys.path.insert(0, str(BUNDLE / 'skywalker/scripts/skywalker'))
    import m3_test_capability
    manifest_path = BUNDLE / (ARM + '.json')
    manifest, protocol = read(manifest_path), read(BUNDLE / 'protocol.json')
    command = manifest['commands'][0]
    root = Path(command['create_new_directories'][0]).parent
    require(root == Path(protocol['namespace']) / ARM / 'rules_go_cgo_runfiles_test'
            and root.resolve(strict=True) == root, 'run root is not its canonical registered path')
    recorded, result = read(root / 'manifest.json'), read(root / 'result.json')
    shutdown = read(root / 'shutdown/result.json')
    require(recorded['prepared'] == manifest and recorded['command'] == command
            and recorded['registration_sha256'] == sha(manifest_path)
            and recorded['runner_sha256'] == hashes['run_m3_test_capability.py']
            and recorded['oracle_sha256'] == hashes['skywalker/scripts/skywalker/m3_test_capability.py']
            and recorded['benchmark_sha256'] == hashes['skywalker/scripts/skywalker/benchmark.py'],
            'completed run is not bound to the frozen registration/runner/oracle')
    require(type(result.get('returncode')) is int and type(shutdown.get('returncode')) is int,
            'workload or shutdown has no terminal result')

    destination = EVIDENCE / 'capture'
    require(not destination.exists(), 'capture destination must be unused')
    destination.mkdir()
    captured = {}

    def preserve(source, relative):
        source, relative = Path(source), Path(relative)
        require(source.is_file() and not relative.is_absolute() and '..' not in relative.parts,
                'unsafe capture file')
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        require(not target.exists(), 'capture path collision: ' + str(relative))
        digest, size = sha(source), source.stat().st_size
        shutil.copyfile(source, target)
        require(sha(target) == digest == sha(source) and target.stat().st_size == size,
                'capture source changed while copying')
        captured[relative.as_posix()] = {'source': str(source), 'sha256': digest, 'bytes': size}

    # Preserve raw evidence even if a diagnostic, oracle or equality check below fails.
    for source in sorted(root.iterdir()):
        if source.is_file():
            preserve(source, Path('run') / source.name)
    for source in sorted((root / 'shutdown').iterdir()):
        if source.is_file():
            preserve(source, Path('run/shutdown') / source.name)
    preserve(PRIOR / 'output-equality/assessment.json', 'provenance/v3-output-equality.json')
    preserve(PRIOR / 'assessment.json', 'provenance/v3-capability-assessment.json')
    preserve(PRIOR / 'capture.json', 'provenance/v3-capture.json')
    preserve(manifest_path, 'provenance/prepared.json')
    preserve(BUNDLE / 'protocol.json', 'provenance/protocol.json')
    preserve(BUNDLE / 'bundle-sha256.json', 'provenance/bundle-sha256.json')
    preserve(__file__, Path(__file__).name)
    preserve(tool_dir / 'capture-tool-sha256.json', 'capture-tool-sha256.json')
    errors, checks = [], {}

    def preserve_tests(inspection):
        for label, test in inspection.get('tests', {}).items():
            require(label in manifest['expected_tests'], 'unexpected JUnit label')
            source = Path(test['path']).resolve(strict=True)
            require(source.is_relative_to(root), 'JUnit file outside registered run root')
            relative = Path('tests') / label.removeprefix('//').replace(':', '/')
            for source_file, target_name in ((source, 'test.xml'), (source.with_name('test.log'), 'test.log')):
                target = relative / target_name
                if source_file.is_file() and target.as_posix() not in captured:
                    preserve(source_file, target)

    try:
        preserve_tests(result.get('test_oracle', {}))
    except Exception as failure:
        errors.append({'check': 'recorded_JUnit_capture', 'error': type(failure).__name__ + ': ' + str(failure)})

    def check(name, operation):
        try:
            checks[name] = operation()
        except Exception as failure:
            errors.append({'check': name, 'error': type(failure).__name__ + ': ' + str(failure)})
            checks[name] = {'status': 'FAILED_OR_INCOMPLETE'}

    def lifecycle():
        require(result['status'] == 'CAPABILITY_EVIDENCE_PASS' and result['returncode'] == 0
                and result['shutdown_returncode'] == shutdown['returncode'] == 0
                and result['inputs_unchanged'] and result['binary_unchanged']
                and result['timed_out'] is False, 'native capability or shutdown failed')
        require(sha(manifest['binary']) == manifest['binary_sha256'], 'registered binary changed')
        require(sha(root / 'sources-before.json') == sha(root / 'sources-after.json'),
                'source inventory changed during invocation')
        require(read(root / 'shutdown/process-samples.json')[-1]['processes'] == [],
                'owned processes remain in final shutdown sample')
        return {'status': 'PASS', 'final_owned_process_sample_empty': True}

    def oracle():
        inspected = m3_test_capability.inspect(root, result['returncode'])
        preserve_tests(inspected)
        require(inspected == result.get('test_oracle') and inspected['status'] == 'CAPABILITY_EVIDENCE_PASS',
                'recomputed frozen native-test oracle differs or fails')
        baseline = prior_assessment['arms']['upstream']['test_oracle']
        def projection(value):
            return {'cases': {label: data['cases'] for label, data in value['tests'].items()},
                    'header_producers': value['header_producers']['counts'],
                    'test_spawns': value['test_spawns'],
                    'spawn_mnemonics': value['uncached_logged_spawn_mnemonics']}
        require(projection(inspected) == projection(baseline), 'test semantic projection differs from v3 upstream')
        return inspected

    console = (root / 'console.log').read_text(encoding='utf-8')
    check('lifecycle', lifecycle)
    check('test_oracle', oracle)
    check('native_request_trace', lambda: request_trace(console, m3_test_capability.TESTS))
    check('payload_diagnostics', lambda: parse_diagnostics(console))

    def telemetry():
        lines = [line for line in console.splitlines() if 'SkyWalker cumulative' in line]
        snapshots = [line for line in lines if 'async action-payload snapshot' in line]
        require(len(snapshots) == 1, 'expected one cumulative action-pager snapshot')
        match = re.search(r'Snapshot\[([^\]]+)\]$', snapshots[0])
        require(match is not None, 'malformed action-pager snapshot')
        values = no_duplicate_keys((part.split('=', 1)[0], int(part.split('=', 1)[1]))
                                   for part in match.group(1).split(', '))
        require(values['deserializations'] > 0 and values['encodedResidentTargetBytes'] == 0,
                'zero-target pager hydration not demonstrated')
        reasons_lines = [line for line in lines if 'unsupported registration attempts:' in line]
        reasons = {}
        if reasons_lines:
            require(len(reasons_lines) == 1, 'duplicate unsupported-reason snapshot')
            body = reasons_lines[0].split('unsupported registration attempts: ', 1)[1]
            require(body.startswith('{') and body.endswith('}'), 'malformed reason map')
            if body != '{}':
                reasons = no_duplicate_keys((part.rsplit('=', 1)[0], int(part.rsplit('=', 1)[1]))
                                            for part in body[1:-1].split(', '))
        require(all(integer(count, 1) for count in reasons.values())
                and sum(reasons.values()) == values['unsupportedValues'],
                'reason counts differ from unsupported total')
        diagnostic = checks['payload_diagnostics']
        require('summary' in diagnostic, 'diagnostic summary unavailable for reconciliation')
        summary = diagnostic['summary']
        if diagnostic['omitted_counter_saturated']:
            reconciliation = 'NOT_EXACT_OMITTED_COUNTER_SATURATED'
        else:
            require(summary['records'] + summary['omitted'] == values['unsupportedValues'],
                    'command diagnostic records plus omissions differ from fresh-pager unsupported attempts')
            reconciliation = 'EXACT_ATTEMPT_COUNT_MATCH'
        return {'lines': lines, 'snapshot': values, 'unsupported_reasons': reasons,
                'reconciliation': reconciliation,
                'scope': 'Fresh output base and one registered build command make this pager lifetime command-local; counts are registration attempts, not distinct actions',
                'cold_read_scope': 'synchronousColdReads counts observations, not physical I/O'}

    check('pager_telemetry', telemetry)

    def output_comparison():
        selected = [event for event in m3_test_capability.execution_records(root / 'execution.json')
                    if event.get('mnemonic') in ('GoLink', 'Genrule')]
        rows = {}
        for event in selected:
            identity = event['mnemonic'] + ':' + event['targetLabel']
            require(identity in expected and identity not in rows, 'unexpected/duplicate selected producer')
            require(event.get('exitCode', 0) == 0 and not event.get('cacheHit', False)
                    and len(event['actualOutputs']) == len(event['listedOutputs']) == 1,
                    'selected producer failed, was cached or has unexpected outputs')
            output = event['actualOutputs'][0]
            relative = Path(output['path'])
            require(not relative.is_absolute() and '..' not in relative.parts, 'unsafe execution output path')
            source = (root / 'base/execroot/_main' / relative).resolve(strict=True)
            require(source.is_relative_to(root) and source.is_file(), 'output is outside owned run root')
            digest = output['digest']
            require(digest['hashFunctionName'] in ('SHA-256', 'SHA256')
                    and sha(source) == digest['hash'] and source.stat().st_size == int(digest['sizeBytes']),
                    'actual output differs from execution-log digest')
            row = {'output': relative.as_posix(), 'sha256': digest['hash'], 'bytes': source.stat().st_size}
            rows[identity] = {'observed': row, 'expected': expected[identity], 'matches': row == expected[identity]}
            preserve(source, Path('outputs') / relative)
        require(set(rows) == set(expected), 'seven-output producer identity set differs')
        return {'status': 'PASS' if all(row['matches'] for row in rows.values()) else 'OUTPUT_MISMATCH',
                'outputs': rows, 'all_seven_match': all(row['matches'] for row in rows.values()),
                'scope': 'Four linked binaries and three generated headers; SHA-256 and size against retained v3 upstream proof, not all output content'}

    check('output_equality', output_comparison)
    if checks['output_equality'].get('all_seven_match') is False:
        errors.append({'check': 'output_equality', 'error': 'At least one of seven output hashes differs'})
    diagnostic = checks['payload_diagnostics']
    observations = []
    for row in sorted(diagnostic.get('records', []), key=lambda item: item['payload']['sequence']):
        item = row['payload']
        observations.append({key: item[key] for key in ('sequence', 'key_function', 'key_class',
            'key_label', 'action_label', 'configuration', 'action_index', 'mnemonic', 'value_class',
            'rich_class', 'file_outputs', 'tree_outputs', 'samples', 'truncated')})
    assessment = {
        'status': 'DIAGNOSTIC_CAPABILITY_EVIDENCE_PASS' if not errors else 'DIAGNOSTIC_CAPTURE_FAILED_OR_INCOMPLETE',
        'checks': checks, 'errors': errors, 'observed_rejection_descriptions': observations,
        'observation_scope': 'Emitted class and bounded identity descriptions only. Truncated records may contain partial strings and omitted output samples. Repeated descriptions are not deduplicated actions; per-record rejection reasons are not emitted and cannot be assigned from aggregate counts.',
        'binary_revision': manifest['candidate_revision'], 'binary_sha256': manifest['binary_sha256'],
        'bundle_sha256': BUNDLE_SHA, 'capture_tool_sha256': sha(__file__),
        'prior_output_proof_sha256': PRIOR_OUTPUT_SHA, 'performance_claim': False, 'qualification': 'M3_HOLD',
        'scope': protocol['scope'], 'remaining': protocol['pending']}
    dump(destination / 'assessment.json', assessment)
    dump(destination / 'capture.json', {'files': captured,
        'assessment_sha256': sha(destination / 'assessment.json'), 'capture_tool_sha256': sha(__file__)})
    print(json.dumps({'status': assessment['status'], 'capture': str(destination),
                      'records': len(observations), 'errors': errors, 'qualification': 'M3_HOLD'}))
    return 0 if not errors else 1


if __name__ == '__main__':
    raise SystemExit(main())
