"""Pure command/provenance/counter mutation tests; never prepare or start a workload."""
import copy
import json
from pathlib import Path, PurePosixPath
import subprocess
import tempfile
import types
import unittest
from unittest.mock import patch

import capture_wide_runfiles_paging_v1 as capture
import parse_action_payload_diagnostics_v2 as diagnostics
import prepare_wide_runfiles_paging_v1 as prepare

HERE = Path(__file__).resolve().parent
PROVENANCE = HERE / 'provenance'
PRIOR = HERE / 'results/skywalker-m3-wide-three/f862b1ba-v5/frozen'
OLD = json.loads(((PROVENANCE / 'v5-prepared.json') if PROVENANCE.exists()
                 else PRIOR / (prepare.ARM + '-prepared.json')).read_text())
RUNNER = ((PROVENANCE / 'v5-runner.py') if PROVENANCE.exists() else PRIOR / prepare.PRIOR_RUNNER).read_text()
BINARY = {'revision': '1' * 40, 'binary': '/home/jgett/skywalker-profile-test-binary',
          'binary_sha256': '2' * 64}
NAMESPACE = '/home/jgett/skywalker-m3-wide-20261114/test-wide-profile'


def configured():
    replacements = [(OLD['binary'], BINARY['binary']),
                    (str(PurePosixPath(OLD['run_root']).parent), NAMESPACE)]
    manifest = prepare.relocate(copy.deepcopy(OLD), replacements)
    manifest.update(binary_sha256=BINARY['binary_sha256'], candidate_commit=BINARY['revision'])
    protocol = manifest['capability_protocol']
    protocol.update(protocol_version='wide-runfiles-paging-v1', runfiles_paging=prepare.paging_protocol())
    registration = {'namespace': NAMESPACE, 'runfiles_paging': prepare.paging_protocol()}
    prepare.add_paging_flags(manifest['commands'])
    with patch.object(prepare, 'Path', PurePosixPath):
        source = prepare.adapt_runner(RUNNER, OLD, BINARY, NAMESPACE)
    runner = types.ModuleType('pure_profile_command_fixture')
    exec(compile(source, '<pure-frozen-runner>', 'exec'), runner.__dict__)
    runner.Path, runner.NAMESPACE = PurePosixPath, PurePosixPath(NAMESPACE)
    # This fixture isolates argv validation; production keeps its exact canonical/fresh-root guard.
    runner.canonical_unused_root = lambda root, arm: None
    return manifest, registration, replacements, runner


def ordinary():
    result = dict.fromkeys(capture.SNAPSHOT_FIELDS, 0)
    result.update(serializations=16000, publications=16000, deserializations=20000,
                  evictions=36000, peakBufferBytes=700 << 20)
    return result


def console():
    return diagnostics.PREFIX + json.dumps({'type': 'summary', 'records': 0, 'omitted': 0, 'limit': 64})


class WideProfileWrapperTest(unittest.TestCase):
    def setUp(self):
        for name in ('run', 'Popen'):
            guard = patch.object(subprocess, name, side_effect=AssertionError('No native jobs'))
            guard.start()
            self.addCleanup(guard.stop)

    def validate(self, manifest, registration):
        with patch.object(prepare, 'Path', PurePosixPath), patch.object(capture, 'Path', PurePosixPath):
            capture.validate_mode(registration, manifest['capability_protocol'], manifest, OLD)

    def test_exact_three_flags_preserve_all_resources_sources_outputs_and_shutdown(self):
        manifest, registration, replacements, runner = configured()
        prepare.verify_command_changes(OLD['commands'], manifest['commands'], replacements)
        self.validate(manifest, registration)
        runner.validate_manifest(manifest, prepare.ARM)
        self.assertEqual(runner.extra_flags(prepare.ARM)[-3:], prepare.PAGING_FLAGS)
        self.assertEqual(manifest['commands'][0]['shutdown_argv'],
                         prepare.relocate(OLD['commands'][0]['shutdown_argv'], replacements))
        self.assertEqual(manifest['commands'][0]['inventory_sha256'], OLD['commands'][0]['inventory_sha256'])

    def test_missing_duplicate_negative_split_or_other_profile_rejected(self):
        for change in ([], [prepare.PAGING_FLAGS[0]] * 2,
                       ['--noexperimental_skywalker_page_runfiles_values'],
                       ['--experimental_skywalker_page_runfiles_values=false'],
                       ['--experimental_skywalker_page_runfiles_values', 'true']):
            manifest, registration, _, runner = configured()
            argv = manifest['commands'][0]['argv']
            position = argv.index(prepare.PAGING_FLAGS[0])
            argv[position:position + 1] = change
            with self.subTest(change=change), self.assertRaises(ValueError):
                runner.validate_manifest(manifest, prepare.ARM)
            with self.assertRaises(ValueError):
                self.validate(manifest, registration)

    def test_budget_profile_survey_and_sort_mutations_rejected(self):
        for old, new in ((prepare.PAGING_FLAGS[1], '--experimental_skywalker_runfiles_profile=tiny-v1'),
                         (prepare.PAGING_FLAGS[2], '--experimental_skywalker_paging_budget_bytes=1073741823'),
                         ('--noexecution_log_sort', '--execution_log_sort'),
                         (prepare.PAGING_FLAGS[0], '--experimental_skywalker_runfiles_shape_survey')):
            manifest, registration, _, runner = configured()
            argv = manifest['commands'][0]['argv']
            argv[argv.index(old)] = new
            with self.subTest(new=new), self.assertRaises(ValueError):
                runner.validate_manifest(manifest, prepare.ARM)
            with self.assertRaises(ValueError):
                self.validate(manifest, registration)

    def test_paging_flags_must_precede_final_sort_flag(self):
        manifest, registration, _, runner = configured()
        argv = manifest['commands'][0]['argv']
        argv.remove(prepare.PAGING_FLAGS[0])
        argv.insert(argv.index('build') + 1, prepare.PAGING_FLAGS[0])
        with self.assertRaises(ValueError):
            runner.validate_manifest(manifest, prepare.ARM)
        with self.assertRaises(ValueError):
            self.validate(manifest, registration)

    def test_resource_and_output_oracle_changes_rejected(self):
        for old, new in (('--jobs=4', '--jobs=8'), ('--remote_download_outputs=minimal', '--remote_download_outputs=all'),
                         ('--host_linkopt=-lstdc++', '--host_linkopt=-lc++')):
            manifest, registration, _, runner = configured()
            argv = manifest['commands'][0]['argv']
            argv[argv.index(old)] = new
            with self.subTest(new=new), self.assertRaises(ValueError):
                runner.validate_manifest(manifest, prepare.ARM)
            with self.assertRaises(ValueError):
                self.validate(manifest, registration)

    def test_profile_digest_or_claim_mutation_rejected(self):
        for field, value in (('profile_digest', '0' * 64), ('performance_claim', True),
                             ('expected_first_restored_pages', 1), ('survey_enabled', True)):
            manifest, registration, _, _ = configured()
            manifest['capability_protocol']['runfiles_paging'][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.validate(manifest, registration)

    def test_runner_and_wrapper_files_are_distinct_from_historical_helpers(self):
        _, _, _, runner = configured()
        self.assertEqual(runner.ARMS, (prepare.ARM,))
        self.assertNotEqual(prepare.RUNNER, prepare.PRIOR_RUNNER)
        self.assertIn('parse_runfiles_admission_v1.py', prepare.wrapper_files())
        self.assertNotIn('parse_runfiles_shape_survey_v3.py', prepare.wrapper_files())

    def test_zero_ordinary_counters_call_independent_rich_page_parser(self):
        with patch('parse_runfiles_admission_v1.parse', return_value={'fixture': True}) as parser:
            result = capture.telemetry(console(), ordinary())
        parser.assert_called_once_with(console(), expected_publications=23, expected_first_restores=23)
        self.assertEqual(result['runfiles_admission'], {'fixture': True})

    def test_every_ordinary_failure_or_debt_is_rejected(self):
        for field in capture.ZERO_FIELDS:
            values = ordinary()
            values[field] = 1
            with self.subTest(field=field), self.assertRaises(ValueError):
                capture.telemetry(console(), values)

    def test_counter_types_bounds_and_exact_schema_rejected(self):
        for field, value in (('evictions', True), ('publications', -1), ('serializations', 2**63),
                             ('deserializations', '1'), ('peakBufferBytes', (1 << 30) + 1)):
            values = ordinary()
            values[field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                capture.telemetry(console(), values)
        for values in ({**ordinary(), 'newUnknown': 0}, {k: v for k, v in ordinary().items() if k != 'failures'}):
            with self.assertRaises(ValueError):
                capture.telemetry(console(), values)

    def test_zero_activity_or_unregistered_survey_rejected(self):
        for field in ('deserializations', 'evictions', 'publications', 'peakBufferBytes'):
            values = ordinary()
            values[field] = 0
            with self.subTest(field=field), self.assertRaises(ValueError):
                capture.telemetry(console(), values)
        with self.assertRaises(ValueError):
            capture.telemetry(console() + '\nSkyWalker runfiles-shape survey v3 {}', ordinary())

    def test_omitted_rejections_are_not_zero_unsupported_proof(self):
        text = diagnostics.PREFIX + json.dumps({'type': 'summary', 'records': 0, 'omitted': 1, 'limit': 64})
        with self.assertRaises(ValueError):
            capture.telemetry(text, ordinary())

    def test_native_xml_requires_all_six_methods_and_no_failure_skip_or_duplicate(self):
        class_name = 'com.google.devtools.build.lib.skywalker.RunfilesAdmissionProfileTest'
        cases = ''.join('<testcase name="' + name + '" classname="' + class_name + '"/>'
                        for name in sorted(prepare.PROFILE_TEST_METHODS))
        valid = '<testsuites><testsuite failures="0" errors="0">' + cases + '</testsuite></testsuites>'
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / 'native.xml'
            path.write_text(valid)
            prepare.validate_profile_xml(path)
            for changed in (valid.replace('failures="0"', 'failures="1"'),
                            valid.replace('</testsuite>', '<skipped/></testsuite>'),
                            valid.replace('profileSelectionAndCanonicalBindingAreExact', 'wrongMethod'),
                            valid.replace('</testsuite>', cases + '</testsuite>')):
                path.write_text(changed)
                with self.subTest(changed=changed[:70]), self.assertRaises(ValueError):
                    prepare.validate_profile_xml(path)

    def test_actual_large_sqlite_fixture_is_bound_to_committed_validation(self):
        root = HERE / 'results/skywalker-paging'
        if PROVENANCE.exists():
            commit = prepare.read(PROVENANCE / 'candidate-commit.json')
            fixture = PROVENANCE / 'sqlite-fixture'
            summary = fixture / 'summary.json'
        else:
            commit = prepare.read(root / 'paging225-commit.json')
            summary = root / 'paging225-full-focused/summary.json'
            fixture = summary.parent / 'lib/skywalker/SkyWalkerRunfilesValuePagerTest'
        measured = prepare.validate_sqlite_fixture(summary, fixture / 'test.log', fixture / 'test.xml', commit)
        self.assertEqual(measured['root_peak_bytes'], 880820224)
        wrong = copy.deepcopy(commit)
        label = next(label for label, row in wrong['validation'].items()
                     if row['summary_sha256'] == prepare.sha(summary))
        wrong['validation'][label]['summary_sha256'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'not bound'):
            prepare.validate_sqlite_fixture(summary, fixture / 'test.log', fixture / 'test.xml', wrong)
        with tempfile.TemporaryDirectory() as temporary:
            log = Path(temporary) / 'test.log'
            log.write_bytes((fixture / 'test.log').read_bytes() + b'changed')
            with self.assertRaisesRegex(ValueError, 'bytes changed'):
                prepare.validate_sqlite_fixture(summary, log, fixture / 'test.xml', commit)


if __name__ == '__main__':
    unittest.main()
