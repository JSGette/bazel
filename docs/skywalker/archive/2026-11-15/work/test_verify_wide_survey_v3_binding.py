"""Resealed adversarial raw fixtures; no native process, build, or real evidence access."""
import copy
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import prepare_wide_diagnostics_v1 as prepare
import test_verify_wide_diagnostic_binding as legacy_fixture
import test_wide_diagnostics_survey_v1 as wire
import verify_wide_survey_v3_binding as binding

HERE = Path(__file__).resolve().parent
PRIOR = HERE / 'results/skywalker-m3-wide-three/f862b1ba-v5/frozen'
TARGETS = {'//cmd/cluster-agent:cluster-agent': 'Cluster Agent',
           '//cmd/process-agent:process-agent': 'Agent', '//cmd/trace-agent:trace-agent': 'trace-agent'}
EXPECTED = {'version': '7.86.0-localbuild', 'commit': 'dev', 'serialization': 'v5.0.215', 'go': 'go1.26.10'}
dump = legacy_fixture.dump


def reindex(evidence):
    frozen, capture = evidence / 'frozen', evidence / (binding.ARM + '-capture')
    members = {p.relative_to(frozen).as_posix(): binding.digest(p)
               for p in frozen.rglob('*') if p.is_file() and p.name != 'bundle-sha256.json'}
    dump(frozen / 'bundle-sha256.json', {'files': members})
    sha = binding.digest(frozen / 'bundle-sha256.json')
    prepared = binding.read(frozen / (binding.ARM + '-prepared.json'))
    root = Path(prepared['run_root'])
    run = binding.read(root / 'manifest.json')
    run.update(prepared=prepared, registered=prepared['commands'][0])
    run.update({field: members['skywalker/scripts/skywalker/' + name] for field, name in binding.HELPERS.items()})
    dump(root / 'manifest.json', run)
    registered = binding.read(evidence / (binding.ARM + '-registered-result.json'))
    registered['workload_result_sha256'] = binding.digest(root / 'result.json')
    dump(evidence / (binding.ARM + '-registered-result.json'), registered)
    admission = binding.read(evidence / (binding.ARM + '-resource-admission.json'))
    admission.update(bundle_sha256=sha, manifest_sha256=members[binding.ARM + '-prepared.json'])
    dump(evidence / (binding.ARM + '-resource-admission.json'), admission)
    assessment = binding.read(capture / 'assessment.json')
    assessment.update(bundle_sha256=sha, activation=registered['activation'],
                      upstream_assessment_sha256=members['provenance/v5-upstream-assessment.json'])
    dump(capture / 'assessment.json', assessment)
    sources = {'run/' + p.name: p for p in root.iterdir() if p.is_file()}
    for name in ('shutdown', 'wide-three-behavior'):
        sources.update({'run/' + p.relative_to(root).as_posix(): p
                        for p in (root / name).rglob('*') if p.is_file()})
    for suffix in ('registered-result.json', 'resource-admission.json'):
        name = binding.ARM + '-' + suffix
        sources[name] = evidence / name
    for row in binding.read(root / 'result.json')['output_oracle']['targets'].values():
        source = Path(row['argv'][0])
        sources['executables/' + source.name] = source
    for old in capture.rglob('*'):
        if old.is_file() and old.relative_to(capture).as_posix() not in set(sources) | {'capture.json', 'assessment.json'}:
            old.unlink()
    captured = {}
    for name, source in sources.items():
        target = capture / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        captured[name] = {'source': str(source), 'sha256': binding.digest(target), 'bytes': target.stat().st_size}
    dump(capture / 'capture.json', {'files': captured, 'assessment_sha256': binding.digest(capture / 'assessment.json'),
                                   'script_sha256': members['capture_wide_diagnostics_v1.py']})
    return sha


def fixture(base):
    evidence, _ = legacy_fixture.fixture(base)
    frozen, capture = evidence / 'frozen', evidence / (binding.ARM + '-capture')
    prepared = binding.read(frozen / (binding.ARM + '-prepared.json'))
    root = Path(prepared['run_root'])
    for name in ('prepare_wide_diagnostics_v1.py', 'capture_wide_diagnostics_v1.py',
                 'parse_action_payload_diagnostics_v2.py', 'parse_runfiles_shape_survey_v3.py'):
        shutil.copyfile(HERE / name, frozen / name)
    for name in ('run_verified_wide_f862_v5.py', 'skywalker/scripts/skywalker/benchmark.py',
                 'skywalker/scripts/skywalker/m3_wide_three.py'):
        shutil.copyfile(PRIOR / name, frozen / name)
    flags = ['--experimental_skywalker', '--experimental_skywalker_trace',
             '--experimental_skywalker_target_window=1', '--experimental_skywalker_page_action_values',
             '--experimental_skywalker_action_payload_target_bytes=0']
    prepared['commands'][0]['argv'] = [prepared['binary'], 'build', *flags, '--noexecution_log_sort', '--', *TARGETS]
    dump(frozen / 'provenance/v5-prepared.json', copy.deepcopy(prepared))
    shutil.copyfile(PRIOR / 'run_verified_wide_f862_v5.py', frozen / 'provenance/v5-runner.py')
    dump(frozen / 'provenance/v5-bundle-sha256.json', {'files': {
        binding.ARM + '-prepared.json': binding.digest(frozen / 'provenance/v5-prepared.json'),
        'run_verified_wide_f862_v5.py': binding.digest(frozen / 'provenance/v5-runner.py')}})
    prior_sha = binding.digest(frozen / 'provenance/v5-bundle-sha256.json')
    # The fixture has its own historical command/provenance bundle. Substitute only its
    # trusted index anchor; all command, parser and raw oracle functions remain real source.
    source = (frozen / 'prepare_wide_diagnostics_v1.py').read_text()
    source = source.replace(prepare.BUNDLE_SHA, prior_sha)
    (frozen / 'prepare_wide_diagnostics_v1.py').write_text(source)
    prepared.update(prior_bundle_sha256=prior_sha,
                    prior_prepared_manifest_sha256=binding.digest(frozen / 'provenance/v5-prepared.json'))
    prepare.add_survey_flags(prepared['commands'])
    protocol = {'protocol_version': 'wide-diagnostics-survey-v3', 'runfiles_shape_survey': prepare.survey_protocol()}
    dump(frozen / 'protocol-registration.json', protocol)
    prepared.update(capability_protocol=protocol, protocol_sha256=binding.digest(frozen / 'protocol-registration.json'))
    dump(frozen / (binding.ARM + '-prepared.json'), prepared)
    registration = binding.read(frozen / 'registration.json')
    registration.update(runfiles_shape_survey=True, prior_bundle_sha256=prior_sha)
    dump(frozen / 'registration.json', registration)

    outputs, producers, upstream, events = {}, {}, {}, []
    configured = [{'targetConfigured': {'label': label}} for label in TARGETS]
    events.append({'id': {'pattern': {'pattern': list(TARGETS)}}, 'expanded': {}, 'children': configured})
    spawns = [{'mnemonic': 'GoCompilePkg', 'runner': 'linux-sandbox', 'cacheHit': False}]
    for index, (label, display) in enumerate(TARGETS.items()):
        name = label.rsplit(':', 1)[1]
        output = 'bazel-out/bin/' + name
        path = root / 'base/execroot/_main' / output
        path.write_bytes(bytes([index]) * 10)
        digest = {'hash': binding.digest(path), 'hashFunctionName': 'SHA-256', 'sizeBytes': '10'}
        sandbox = root / 'wide-three-behavior' / name / 'sandbox'
        environment = {'PATH': '/usr/bin:/bin', 'HOME': str(sandbox / 'home'),
            'TMPDIR': str(sandbox / 'tmp'), 'TMP': str(sandbox / 'tmp'), 'TEMP': str(sandbox / 'tmp'),
            'LANG': 'C', 'LC_ALL': 'C', 'TERM': 'dumb', 'NO_COLOR': '1', 'GOMAXPROCS': '1',
            'TRACE_FX': '0', 'DD_FX_TRACING_ENABLED': 'false'}
        outputs[label] = {'argv': [str(path), 'version'], 'binary_sha256': digest['hash'], 'status': 'PASS',
            'returncode': 0, 'binary_unchanged': True, 'owned_home_tmp_cwd_unchanged': True,
            'parsed_version': EXPECTED, 'cwd': str(sandbox / 'cwd'), 'environment': environment}
        producers[label] = {'output': output, 'uncached_link_producers': 1, 'output_digest': digest}
        upstream[label] = {'file': 'executables/' + name, 'sha256': digest['hash'], 'bytes': 10}
        probe = sandbox.parent
        probe.mkdir(parents=True)
        (probe / 'stdout').write_text(display + ' 7.86.0-localbuild - Commit: dev - Serialization version: v5.0.215 - Go version: go1.26.10\n', encoding='utf-8', newline='')
        (probe / 'stderr').write_bytes(b'')
        dump(probe / 'sandbox-before.json', {})
        dump(probe / 'sandbox-after.json', {})
        completion = {'targetCompleted': {'label': label}}
        events += [{'id': configured[index], 'configured': {}, 'children': [completion]},
            {'id': completion, 'completed': {'success': True, 'outputGroup': [
                {'name': 'default', 'fileSets': [{'id': str(index)}]}]}},
            {'id': {'namedSet': {'id': str(index)}}, 'namedSetOfFiles': {'files': [{'name': name, 'uri': path.as_uri()}]}}]
        spawns.append({'mnemonic': 'GoLink', 'targetLabel': label, 'runner': 'linux-sandbox',
                       'cacheHit': False, 'listedOutputs': [output], 'actualOutputs': [{'path': output, 'digest': digest}]})
    events.append({'id': {'buildFinished': {}}, 'finished': {'overallSuccess': True}, 'lastMessage': True})
    (root / 'bep.jsonl').write_text('\n'.join(json.dumps(row) for row in events))
    (root / 'execution.json').write_text('\n'.join(json.dumps(row) for row in spawns))
    oracle = {'status': 'PASS', 'targets': outputs, 'producer': {'targets': producers,
              'uncached_compile_spawns': 1, 'logged_spawns': 4}, 'all_executables_unchanged': True}
    result = binding.read(root / 'result.json')
    result.update(argv=prepared['commands'][0]['argv'], output_oracle=oracle)
    dump(root / 'result.json', result)
    dump(root / 'wide-three-behavior/result.json', oracle)
    dump(frozen / 'provenance/v5-upstream-assessment.json', {'executables': upstream})
    dump(frozen / 'provenance/v5-upstream-capture.json', {'fixture': 'upstream capture'})
    dump(frozen / 'provenance/v5-output-equality.json', {'status': 'THREE_ARM_EXACT_OUTPUTS_PASS',
        'all_equal': True, 'arms': {'upstream': {
            'assessment_sha256': binding.digest(frozen / 'provenance/v5-upstream-assessment.json'),
            'capture_sha256': binding.digest(frozen / 'provenance/v5-upstream-capture.json')}}})
    equality_sha = binding.digest(frozen / 'provenance/v5-output-equality.json')
    source = (frozen / 'prepare_wide_diagnostics_v1.py').read_text()
    (frozen / 'prepare_wide_diagnostics_v1.py').write_text(source.replace(prepare.EQUALITY_SHA, equality_sha))
    registration['prior_equality_sha256'] = equality_sha
    dump(frozen / 'registration.json', registration)
    protocol['prior_equality_sha256'] = equality_sha
    dump(frozen / 'protocol-registration.json', protocol)
    prepared.update(capability_protocol=protocol, protocol_sha256=binding.digest(frozen / 'protocol-registration.json'))
    dump(frozen / (binding.ARM + '-prepared.json'), prepared)
    traces = [('request_started', 'target_window=1')]
    for label in TARGETS:
        traces += [('target_admitted', label), ('target_completed', label)]
    traces += [('request_completed', 'targets=3')]
    lines = ['SKYWALKER ' + json.dumps({'invocation': 'request-uuid', 'sequence': i + 1, 'event': event, 'subject': subject})
             for i, (event, subject) in enumerate(traces)]
    lines.append('SkyWalker cumulative async action-payload snapshot (publication may be pending): '
                 'Snapshot[deserializations=2, evictions=2, encodedResidentTargetBytes=0, failures=0, unsupportedValues=1]')
    lines.append(wire.console([wire.legacy_record()], [wire.survey_record()]))
    (root / 'console.log').write_text('\n'.join(lines))
    # Exercise the real source-only frozen modules, not stubbed parser return values.
    members = {p.relative_to(frozen).as_posix(): binding.digest(p) for p in frozen.rglob('*') if p.is_file()}
    modules = binding.frozen_modules(frozen, members)
    activation = modules['run_verified_wide_f862_v5'].activation_evidence(root, binding.ARM)
    diagnostics = modules['capture_wide_diagnostics_v1'].diagnostic_evidence(
        (root / 'console.log').read_text(), activation['parsed_action_payload_snapshot'], True)
    registered = binding.read(evidence / (binding.ARM + '-registered-result.json'))
    registered['activation'] = activation
    dump(evidence / (binding.ARM + '-registered-result.json'), registered)
    assessment = binding.read(capture / 'assessment.json')
    assessment.update(status=binding.SURVEY_PASS, output_oracle=oracle, executables=upstream,
        whole_object_closure=False, paging_coverage=False, heap_qualification=False, **diagnostics)
    dump(capture / 'assessment.json', assessment)
    return evidence, reindex(evidence)


class SurveyBindingTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name).resolve()
        for name in ('run', 'Popen'):
            guard = mock.patch.object(subprocess, name, side_effect=AssertionError('No native job'))
            guard.start()
            self.addCleanup(guard.stop)
        self.evidence, self.sha = fixture(self.base)
        self.root = self.base / 'runs' / binding.ARM
        self.capture = self.evidence / (binding.ARM + '-capture')
        guard = mock.patch.object(binding, 'no_live_owner', return_value=[])
        guard.start()
        self.addCleanup(guard.stop)

    def check(self):
        return binding.assess(self.evidence, self.sha)

    def reseal(self):
        self.sha = reindex(self.evidence)

    def test_real_frozen_parsers_bind_exact_synthetic_raw_evidence_without_execution(self):
        result = self.check()
        self.assertEqual(result['status'], 'SURVEY_V3_RAW_BINDING_PASS')
        self.assertEqual(result['raw_replay']['producer']['logged_spawns'], 4)
        self.assertEqual(result['raw_replay']['runfiles_shape_survey']['summary']['eligible'], 1)
        self.assertFalse(result['heap_qualification'])
        self.assertFalse((self.evidence / 'survey-v3-run-binding.json').exists())

    def test_resealed_run_command_change_fails(self):
        result = binding.read(self.root / 'result.json')
        result['argv'].insert(2, '--noexperimental_skywalker_runfiles_shape_survey')
        dump(self.root / 'result.json', result)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'argv differs'):
            self.check()

    def test_resealed_registration_with_extra_treatment_fails_reverse_proof(self):
        path = self.evidence / 'frozen' / (binding.ARM + '-prepared.json')
        prepared = binding.read(path)
        prepared['commands'][0]['argv'].insert(2, '--experimental_skywalker_page_runfiles_values')
        dump(path, prepared)
        result = binding.read(self.root / 'result.json')
        result['argv'] = prepared['commands'][0]['argv']
        dump(self.root / 'result.json', result)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'command changed'):
            self.check()

    def test_resealed_historical_command_preimage_is_not_a_new_baseline(self):
        frozen = self.evidence / 'frozen'
        path = frozen / 'provenance/v5-prepared.json'
        prior = binding.read(path)
        prior['commands'][0]['argv'].insert(2, '--unregistered')
        dump(path, prior)
        prepared_path = frozen / (binding.ARM + '-prepared.json')
        prepared = binding.read(prepared_path)
        prepared['prior_prepared_manifest_sha256'] = binding.digest(path)
        dump(prepared_path, prepared)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'historical command preimage'):
            self.check()

    def test_source_loader_ignores_ambient_parser_modules_and_bytecode(self):
        import types
        poisoned = types.ModuleType('parse_runfiles_shape_survey_v3')
        poisoned.parse_survey = lambda _: (_ for _ in ()).throw(AssertionError('ambient module imported'))
        with mock.patch.dict(sys.modules, {'parse_runfiles_shape_survey_v3': poisoned}):
            self.assertEqual(self.check()['status'], 'SURVEY_V3_RAW_BINDING_PASS')

    def test_coordinated_upstream_baseline_reseal_cannot_replace_historical_equality(self):
        frozen = self.evidence / 'frozen'
        path = frozen / 'provenance/v5-upstream-assessment.json'
        row = binding.read(path)
        row['replacement_baseline'] = True
        dump(path, row)
        seal_path = frozen / 'provenance/v5-output-equality.json'
        seal = binding.read(seal_path)
        seal['arms']['upstream']['assessment_sha256'] = binding.digest(path)
        dump(seal_path, seal)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'historical upstream equality seal'):
            self.check()

    def test_console_cap_precedes_frozen_activation_reader(self):
        # Avoid allocating a huge log: use the real replay with a smaller supplementary cap.
        frozen = self.evidence / 'frozen'
        members = binding.read(frozen / 'bundle-sha256.json')['files']
        modules = binding.frozen_modules(frozen, members)
        modules['run_verified_wide_f862_v5'].activation_evidence = mock.Mock(
            side_effect=AssertionError('activation read must not precede size guard'))
        with mock.patch.object(binding, 'frozen_modules', return_value=modules), \
             mock.patch.object(binding, 'MAX_CONSOLE_BYTES', 1), \
             self.assertRaisesRegex(ValueError, 'console exceeds'):
            binding.replay_raw(frozen, members, binding.read(frozen / 'registration.json'),
                binding.read(frozen / (binding.ARM + '-prepared.json')), self.capture, self.root,
                binding.read(self.capture / 'assessment.json'),
                binding.read(self.evidence / (binding.ARM + '-registered-result.json')),
                binding.read(self.root / 'result.json'))

    def test_resealed_raw_version_stdout_fails(self):
        (self.root / 'wide-three-behavior/cluster-agent/stdout').write_bytes(b'Cluster Agent wrong\n')
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'version fields differ'):
            self.check()

    def test_resealed_raw_producer_owner_digest_cache_or_duplicates_fail(self):
        path = self.root / 'execution.json'
        original = path.read_text()
        mutations = [lambda rows: rows[1].update(targetLabel='//wrong:owner'),
                     lambda rows: rows[1].update(cacheHit=True),
                     lambda rows: rows[1]['actualOutputs'][0]['digest'].update(hash='0' * 64),
                     lambda rows: rows.append(copy.deepcopy(rows[1])),
                     lambda rows: rows.pop(0)]
        for mutate in mutations:
            with self.subTest(mutate=mutate):
                rows = [json.loads(line) for line in original.splitlines()]
                mutate(rows)
                path.write_text('\n'.join(json.dumps(row) for row in rows))
                self.reseal()
                with self.assertRaises(ValueError):
                    self.check()

    def test_resealed_reachable_bep_output_failure_is_not_hidden_by_result(self):
        path = self.root / 'bep.jsonl'
        rows = [json.loads(line) for line in path.read_text().splitlines()]
        rows[2]['completed']['outputGroup'][0]['fileSets'] = [{'id': 'absent'}]
        path.write_text('\n'.join(json.dumps(row) for row in rows))
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'missing named output set'):
            self.check()

    def test_raw_trace_failure_cannot_be_hidden_by_registered_activation(self):
        path = self.root / 'console.log'
        path.write_text(path.read_text().replace('"sequence": 2', '"sequence": 20', 1))
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'trace sequence'):
            self.check()

    def test_raw_census_change_cannot_be_hidden_by_assessment(self):
        path = self.root / 'console.log'
        text = path.read_text().replace('"path_characters_examined":0', '"path_characters_examined":1', 1)
        path.write_text(text)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'census replay differs'):
            self.check()

    def test_resealed_assessment_cannot_claim_heap_or_forge_census(self):
        path = self.capture / 'assessment.json'
        original = binding.read(path)
        for mutate in (lambda row: row.update(heap_qualification=True),
                       lambda row: row['runfiles_shape_survey']['summary'].update(eligible=2)):
            with self.subTest(mutate=mutate):
                row = copy.deepcopy(original)
                mutate(row)
                dump(path, row)
                self.reseal()
                with self.assertRaises(ValueError):
                    self.check()

    def test_self_consistent_truncated_census_cannot_pass(self):
        path = self.root / 'console.log'
        rows = path.read_text().splitlines()
        for i, line in enumerate(rows):
            if wire.v3.PREFIX not in line:
                continue
            row = json.loads(line.split(wire.v3.PREFIX, 1)[1])
            if row['type'] == 'record':
                row.update(text_truncated=True, truncated=True)
            else:
                row.update(complete=0, truncated=1)
            rows[i] = wire.v3.PREFIX + json.dumps(row)
        path.write_text('\n'.join(rows))
        assessment_path = self.capture / 'assessment.json'
        assessment = binding.read(assessment_path)
        assessment['runfiles_shape_survey'] = wire.v3.parse_survey(rows)
        dump(assessment_path, assessment)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'truncated records'):
            self.check()

    def test_stale_resource_and_shutdown_evidence_are_rejected(self):
        path = self.evidence / (binding.ARM + '-resource-admission.json')
        admission = binding.read(path)
        admission['memory_available_bytes'] = 1
        dump(path, admission)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'resource admission'):
            self.check()
        admission['memory_available_bytes'] = 6 * 1024**3
        dump(path, admission)
        shutdown_path = self.root / 'shutdown/result.json'
        shutdown = binding.read(shutdown_path)
        shutdown['argv'] = ['/another-binary', 'shutdown']
        dump(shutdown_path, shutdown)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'shutdown argv differs'):
            self.check()

    def test_raw_source_inventory_and_provenance_changes_fail(self):
        dump(self.root / 'sources-before.json', {'extra': {'kind': 'file'}})
        dump(self.root / 'sources-after.json', {'extra': {'kind': 'file'}})
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'sealed inventory'):
            self.check()
        dump(self.root / 'sources-before.json', {})
        dump(self.root / 'sources-after.json', {})
        self.reseal()
        (self.base / 'commit.json').write_text('{}')
        with self.assertRaisesRegex(ValueError, 'source proof changed'):
            self.check()

    def test_wrong_bundle_parser_bytes_or_captured_source_attribution_fail(self):
        parser = self.evidence / 'frozen/parse_runfiles_shape_survey_v3.py'
        original = parser.read_bytes()
        parser.write_bytes(original + b'\n')
        with self.assertRaisesRegex(ValueError, 'frozen member changed'):
            self.check()
        parser.write_bytes(original)
        path = self.capture / 'capture.json'
        index = binding.read(path)
        index['files']['run/console.log']['source'] = str(self.root / 'another-console.log')
        dump(path, index)
        with self.assertRaisesRegex(ValueError, 'copied source belongs'):
            self.check()

    def test_stream_decoder_crosses_chunks_and_rejects_truncated_or_oversized_record(self):
        path = self.base / 'decoder.json'
        row = {'text': 'a' * 70000}
        path.write_text(json.dumps(row) + '\n{}')
        self.assertEqual(list(binding.records(path)), [row, {}])
        with self.assertRaisesRegex(ValueError, 'cap'):
            list(binding.records(path, cap=100))
        path.write_text('{"broken":')
        with self.assertRaisesRegex(ValueError, 'incomplete'):
            list(binding.records(path))


if __name__ == '__main__':
    unittest.main()
