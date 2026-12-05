"""Capture a newly registered v2 diagnostic arm; execute no workloads or native tests."""
from collections import Counter
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import sys

sys.dont_write_bytecode = True
EVIDENCE = BUNDLE = PRIOR = None
BUNDLE_SHA = None
PRIOR_OUTPUT_SHA = '69a08ebb024052dd62d2df5a9293c6fff2060183a9713ab6f0797d1de6299103'
PRIOR_CAPTURE_SHA = '312c652cf54a2297faa9e3f44d049a49f7fab84caec9e1d1e266739585dd5bc5'
ARM = 'candidate_action_paging_zero'
PREFIX = 'SkyWalker action-payload rejection '
FINITE_FLAGS = ('--experimental_skywalker_page_runfiles_values',
                '--experimental_skywalker_paging_budget_bytes=201326592')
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


def validate_pager_counters(values):
    require(isinstance(values, dict) and all(integer(value) for value in values.values()),
            'pager counters must be nonnegative signed-64-bit integers')
    require(values.get('failures') == 0
            and all(value == 0 for name, value in values.items() if name.endswith('Failures')),
            'pager reported a failure')
    require(values.get('deserializations', 0) > 0 and values.get('evictions', 0) > 0
            and values.get('encodedResidentTargetBytes') == 0,
            'zero-target pager eviction/hydration not demonstrated')


def finite_runfiles_profile(console, manifest, protocol, pager):
    declared = protocol.get('finite_runfiles_profile', {})
    require(declared.get('enabled') is True and declared.get('flags') == list(FINITE_FLAGS),
            'finite runfiles profile was not registered')
    require(declared.get('expected_retained_pages') == 2 and declared.get('maximum_pages') == 16
            and declared.get('maximum_partitions') == 256 and declared.get('authority_bytes') == 2 << 20
            and declared.get('root_budget_bytes') == 192 << 20, 'finite profile limits changed')
    argv = manifest['commands'][0]['argv']
    require(argv.count('--') == 1, 'expected one option/target separator')
    at = argv.index('--')
    require(argv[at - 2:at] == list(FINITE_FLAGS) and manifest['additional_flags'][-2:] == list(FINITE_FLAGS),
            'finite profile command differs')
    for flag in FINITE_FLAGS:
        prefix = flag.split('=', 1)[0]
        require([item for item in argv if item == prefix or item.startswith(prefix + '=')] == [flag],
                'duplicate or conflicting finite profile option')
    prefix = 'SkyWalker finite runfiles identity snapshot: '
    lines = [line.split(prefix, 1)[1] for line in console.splitlines() if prefix in line]
    require(len(lines) == 1, 'finite runfiles activation snapshot missing or repeated')
    match = re.fullmatch(r'Snapshot\[pages=([0-9]+), livePartitions=([0-9]+), attempts=([0-9]+), '
                         r'budgetBytes=([0-9]+), closed=(true|false)\]', lines[0])
    require(match is not None, 'malformed finite runfiles snapshot')
    pages, partitions, attempts, budget = map(int, match.groups()[:4])
    require(pages == 2 and 0 < partitions <= 256 and attempts == 0 and 0 < budget <= 2 << 20
            and match[5] == 'false', 'finite runfiles ownership/operation bound differs')
    validate_pager_counters(pager)
    require(pager.get('unsupportedValues') == 0 and pager.get('pendingSerializationHandles') == 0
            and pager.get('pendingCleanupKeys') == 0, 'action-value rejection or unfinished publication/cleanup')
    # 2 MiB authority + 116 MiB adapter workspace + 12 MiB pager arrays + 16 KiB framing.
    # The lower bound catches accidentally uncharged work or reuse of the old 8 MiB ledger.
    require(integer(pager.get('peakBufferBytes'), (130 << 20) + 16384)
            and pager['peakBufferBytes'] <= 192 << 20,
            'declared shared-root reservation missing or exceeded')
    return {'status': 'FINITE_RUNFILES_ACTION_VALUES_PASS', 'pages': pages,
            'live_partitions': partitions, 'active_attempts': attempts, 'authority_bytes': budget,
            'unsupported_action_values': 0, 'whole_heap_claim': False, 'M3_complete': False,
            'scope': 'Command-end finite identity authority and attempted action-value registrations; not all Bazel providers or a live durable-publication timing endpoint'}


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
    global EVIDENCE, BUNDLE, BUNDLE_SHA, PRIOR
    require(sys.platform == 'linux', 'Linux source and evidence paths required')
    tool_dir = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, default=tool_dir / 'capture-config.json')
    args = parser.parse_args()
    require(args.config.resolve() == tool_dir / 'capture-config.json',
            'capture configuration must be the adjacent frozen registration')
    tool_manifest = read(tool_dir / 'capture-tool-sha256.json')
    require(isinstance(tool_manifest.get('members'), dict), 'capture members are not registered')
    for name, digest in tool_manifest['members'].items():
        relative = Path(name)
        require(not relative.is_absolute() and '..' not in relative.parts
                and (tool_dir / relative).resolve().is_relative_to(tool_dir)
                and sha(tool_dir / relative) == digest, 'capture member changed: ' + name)
    required_members = {Path(__file__).name, 'parse_action_payload_diagnostics_v2.py',
                        'capture-config.json'}
    require(required_members <= set(tool_manifest['members']), 'capture registration is incomplete')
    from parse_action_payload_diagnostics_v2 import parse_diagnostics
    config = read(args.config)
    require(set(config) == {'version', 'evidence', 'bundle', 'bundle_sha256', 'prior_capture',
                            'prior_output_sha256', 'prior_capture_sha256'},
            'unexpected capture configuration fields')
    require(config['version'] in (2, 3) and config['prior_output_sha256'] == PRIOR_OUTPUT_SHA
            and config['prior_capture_sha256'] == PRIOR_CAPTURE_SHA,
            'capture configuration changed the retained oracle')
    EVIDENCE, BUNDLE, PRIOR = (Path(config[field]) for field in ('evidence', 'bundle', 'prior_capture'))
    BUNDLE_SHA = config['bundle_sha256']
    require(all(path.is_absolute() and path.resolve(strict=True) == path
                for path in (EVIDENCE, BUNDLE, PRIOR))
            and BUNDLE == EVIDENCE / 'frozen' and tool_dir == EVIDENCE / 'capture-tool',
            'capture paths are not their canonical registered evidence layout')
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
    preserve(tool_dir / 'capture-config.json', 'capture-config.json')
    preserve(tool_dir / 'parse_action_payload_diagnostics_v2.py', 'parse_action_payload_diagnostics_v2.py')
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
        validate_pager_counters(values)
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
    if config['version'] == 3:
        check('finite_runfiles_profile', lambda: finite_runfiles_profile(
            console, manifest, protocol, checks['pager_telemetry']['snapshot']))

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
        if 'inner' in item:
            observations[-1]['inner'] = item['inner']
    assessment = {
        'status': 'DIAGNOSTIC_CAPABILITY_EVIDENCE_PASS' if not errors else 'DIAGNOSTIC_CAPTURE_FAILED_OR_INCOMPLETE',
        'checks': checks, 'errors': errors, 'observed_rejection_descriptions': observations,
        'observation_scope': 'Inner observations do not certify cache consistency, codec applicability or ownership. Emitted class and bounded identity descriptions only. Truncated records may contain partial strings and omitted output samples. Repeated descriptions are not deduplicated actions; per-record rejection reasons are not emitted and cannot be assigned from aggregate counts.',
        'binary_revision': manifest['candidate_revision'], 'binary_sha256': manifest['binary_sha256'],
        'bundle_sha256': BUNDLE_SHA, 'capture_tool_sha256': sha(__file__),
        'diagnostic_protocol_version': 2,
        'parser_sha256': sha(tool_dir / 'parse_action_payload_diagnostics_v2.py'),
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
