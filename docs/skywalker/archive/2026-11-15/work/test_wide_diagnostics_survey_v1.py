"""Pure wrapper/admission mutation tests; never prepare or launch a workload."""
import copy
import json
from pathlib import Path, PurePosixPath
import subprocess
import types
import unittest
from unittest.mock import patch

import capture_wide_diagnostics_v1 as capture
import parse_action_payload_diagnostics_v2 as v2
import parse_runfiles_shape_survey_v3 as v3
import prepare_wide_diagnostics_v1 as prepare

HERE = Path(__file__).resolve().parent
PRIOR = HERE / 'results/skywalker-m3-wide-three/f862b1ba-v5/frozen'
OLD_PATH = HERE / 'provenance/v5-prepared.json'
RUNNER_PATH = HERE / 'provenance/v5-runner.py'
if not OLD_PATH.exists():
    OLD_PATH = PRIOR / (prepare.ARM + '-prepared.json')
    RUNNER_PATH = PRIOR / prepare.RUNNER
OLD = json.loads(OLD_PATH.read_text())
RUNNER = RUNNER_PATH.read_text()
BINARY = {'revision': '1' * 40, 'binary': '/home/jgett/skywalker-test-survey-binary',
          'binary_sha256': '2' * 64}
NAMESPACE = '/home/jgett/skywalker-m3-wide-20261114/test-survey'


def configured(survey):
    replacements = [(OLD['binary'], BINARY['binary']),
                    (str(PurePosixPath(OLD['run_root']).parent), NAMESPACE)]
    manifest = prepare.relocate(copy.deepcopy(OLD), replacements)
    manifest.update(binary_sha256=BINARY['binary_sha256'], candidate_commit=BINARY['revision'])
    protocol = manifest['capability_protocol']
    protocol['protocol_version'] = 'wide-diagnostics-survey-v3' if survey else 'wide-diagnostics-v1'
    registration = {'namespace': NAMESPACE}
    if survey:
        prepare.add_survey_flags(manifest['commands'])
        protocol['runfiles_shape_survey'] = prepare.survey_protocol()
        registration['runfiles_shape_survey'] = True
    with patch.object(prepare, 'Path', PurePosixPath):
        source = prepare.adapt_runner(RUNNER, OLD, BINARY, NAMESPACE, survey)
    runner = types.ModuleType('isolated_admission_fixture')
    exec(compile(source, '<frozen-runner-fixture>', 'exec'), runner.__dict__)
    # Only the filesystem freshness check is outside this pure command-validation fixture.
    runner.Path = PurePosixPath
    runner.NAMESPACE = PurePosixPath(NAMESPACE)
    runner.canonical_unused_root = lambda root, arm: None
    return manifest, registration, replacements, runner


def legacy_record(sequence=1, rich=True):
    return {'type': 'record', 'sequence': sequence, 'key_function': 'ACTION_EXECUTION',
            'key_class': 'OwnerKey', 'key_label': '//native:runfiles',
            'action_label': '//native:runfiles', 'configuration': 'abc', 'action_index': 0,
            'mnemonic': 'TestAction', 'value_class': 'NativeValue',
            'rich_class': v2.RUNFILES_VALUE_CLASS if rich else None,
            'file_outputs': 1, 'tree_outputs': 0,
            'samples': [{'kind': 'file', 'artifact_class': 'Artifact', 'metadata_class': 'Metadata'}],
            'truncated': False}


def survey_record(sequence=1):
    row = dict.fromkeys(v3.COUNTERS, 0)
    row.update(v3.QUOTAS)
    row.update(dict.fromkeys(v3.COMPLETENESS, True))
    row.update(type='record', sequence=sequence, repository='', package='native', target='runfiles',
               files_total=1, files_visited=1, unique_objects=1, examined_edges=1, maximum_depth=1,
               text_truncated=False, truncated=False, stop='none', scope='Typed shape only', classes=[
        {'index': 0, 'name': 'NativeValue', 'native_loader': True, 'unique': 1, 'metadata_entries': 1}])
    return row


def console(old_rows, rows=None, omitted=0, final=None):
    old_summary = {'type': 'summary', 'records': len(old_rows), 'omitted': omitted, 'limit': 64}
    lines = [v2.PREFIX + json.dumps(row, separators=(',', ':')) for row in [*old_rows, old_summary]]
    if rows is not None:
        summary = dict.fromkeys(v3.SUMMARY_COUNTERS, 0)
        summary.update(type='summary', scope='Completed observations only', record_limit=64,
                       records=len(rows), eligible=len(rows),
                       complete=sum(not row['truncated'] for row in rows),
                       truncated=sum(row['truncated'] for row in rows))
        summary.update(final or {})
        lines += [v3.PREFIX + json.dumps(row, separators=(',', ':')) for row in [*rows, summary]]
    return '\n'.join(lines)


class SurveyWrapperTest(unittest.TestCase):
    def setUp(self):
        for name in ('run', 'Popen'):
            guard = patch.object(subprocess, name, side_effect=AssertionError('No native jobs'))
            guard.start()
            self.addCleanup(guard.stop)

    def validate(self, manifest, registration):
        with patch.object(prepare, 'Path', PurePosixPath):
            # Capture's own path arithmetic also follows Linux command semantics on Windows.
            with patch.object(capture, 'Path', PurePosixPath):
                return capture.validate_mode(registration, manifest['capability_protocol'], manifest, OLD)

    def test_default_preserves_commands_allowlist_and_dependency_set(self):
        manifest, registration, replacements, runner = configured(False)
        prepare.verify_command_changes(OLD['commands'], manifest['commands'], replacements, False)
        runner.validate_manifest(manifest, prepare.ARM)
        self.assertFalse(self.validate(manifest, registration))
        self.assertEqual(runner.extra_flags(prepare.ARM), [
            '--experimental_skywalker', '--experimental_skywalker_trace',
            '--experimental_skywalker_target_window=1', '--experimental_skywalker_page_action_values',
            '--experimental_skywalker_action_payload_target_bytes=0'])
        self.assertEqual(prepare.wrapper_files(False), [
            'prepare_wide_diagnostics_v1.py', 'capture_wide_diagnostics_v1.py',
            'parse_action_payload_diagnostics_v2.py'])

    def test_survey_adds_only_two_flags_before_sort_with_unchanged_shutdown(self):
        manifest, registration, replacements, runner = configured(True)
        prepare.verify_command_changes(OLD['commands'], manifest['commands'], replacements, True)
        runner.validate_manifest(manifest, prepare.ARM)
        self.assertTrue(self.validate(manifest, registration))
        argv = manifest['commands'][0]['argv']
        offset = argv.index('--noexecution_log_sort')
        self.assertEqual(argv[offset - 2:offset + 2], [*prepare.SURVEY_FLAGS, '--noexecution_log_sort', '--'])
        self.assertEqual(manifest['commands'][0]['shutdown_argv'],
                         prepare.relocate(OLD['commands'][0]['shutdown_argv'], replacements))
        self.assertEqual(runner.extra_flags(prepare.ARM)[-2:], prepare.SURVEY_FLAGS)
        self.assertIn('parse_runfiles_shape_survey_v3.py', prepare.wrapper_files(True))

    def test_admission_rejects_changed_duplicate_split_and_negative_survey_flags(self):
        replacements = [
            [], [prepare.SURVEY_FLAGS[0]] * 2,
            ['--noexperimental_skywalker_runfiles_shape_survey'],
            ['--experimental_skywalker_runfiles_shape_survey=false'],
            ['--experimental_skywalker_runfiles_shape_survey', 'true'],
            ['--experimental_skywalker_page_runfiles_values'],
        ]
        for replacement in replacements:
            with self.subTest(replacement=replacement):
                manifest, _, _, runner = configured(True)
                argv = manifest['commands'][0]['argv']
                offset = argv.index(prepare.SURVEY_FLAGS[0])
                argv[offset:offset + 1] = replacement
                with self.assertRaises(ValueError):
                    runner.validate_manifest(manifest, prepare.ARM)

    def test_admission_rejects_changed_duplicate_or_split_budget(self):
        for replacement in ([], [prepare.SURVEY_FLAGS[1]] * 2,
                            ['--experimental_skywalker_paging_budget_bytes=33554432'],
                            ['--experimental_skywalker_paging_budget_bytes', '67108864']):
            with self.subTest(replacement=replacement):
                manifest, _, _, runner = configured(True)
                argv = manifest['commands'][0]['argv']
                offset = argv.index(prepare.SURVEY_FLAGS[1])
                argv[offset:offset + 1] = replacement
                with self.assertRaises(ValueError):
                    runner.validate_manifest(manifest, prepare.ARM)

    def test_admission_rejects_extra_negations_while_required_flags_remain(self):
        for flag in ('--noexperimental_skywalker_runfiles_shape_survey',
                     '--noexperimental_skywalker_page_action_values',
                     '--noexperimental_skywalker_trace', '--noexperimental_skywalker'):
            with self.subTest(flag=flag):
                manifest, _, replacements, runner = configured(True)
                argv = manifest['commands'][0]['argv']
                argv.insert(argv.index(prepare.SURVEY_FLAGS[0]), flag)
                with self.assertRaises(ValueError):
                    runner.validate_manifest(manifest, prepare.ARM)
                with self.assertRaises(ValueError):
                    prepare.verify_command_changes(OLD['commands'], manifest['commands'], replacements, True)

    def test_reverse_proof_rejects_unrelated_command_and_shutdown_changes(self):
        mutations = [lambda command: command['argv'].append('//unregistered:target'),
                     lambda command: command['argv'].insert(10, '--unregistered'),
                     lambda command: command['shutdown_argv'].append('--unregistered'),
                     lambda command: command['environment'].update(GOMAXPROCS='2')]
        for mutate in mutations:
            with self.subTest(mutate=mutate):
                manifest, _, replacements, _ = configured(True)
                mutate(manifest['commands'][0])
                with self.assertRaises(ValueError):
                    prepare.verify_command_changes(OLD['commands'], manifest['commands'], replacements, True)

    def test_reverse_proof_rejects_moved_or_reordered_survey_flags(self):
        for reversed_flags in (False, True):
            manifest, _, replacements, _ = configured(True)
            argv = manifest['commands'][0]['argv']
            offset = argv.index(prepare.SURVEY_FLAGS[0])
            del argv[offset:offset + 2]
            if reversed_flags:
                argv[offset:offset] = list(reversed(prepare.SURVEY_FLAGS))
            else:
                argv[argv.index('build') + 1:argv.index('build') + 1] = prepare.SURVEY_FLAGS
            with self.assertRaises(ValueError):
                prepare.verify_command_changes(OLD['commands'], manifest['commands'], replacements, True)

    def test_survey_insertion_rejects_existing_flag_aliases_and_sort_position(self):
        for flag in (*prepare.SURVEY_FLAGS, '--noexperimental_skywalker_runfiles_shape_survey',
                     '--experimental_skywalker_paging_budget_bytes'):
            manifest, _, _, _ = configured(False)
            manifest['commands'][0]['argv'].insert(10, flag)
            with self.assertRaises(ValueError):
                prepare.add_survey_flags(manifest['commands'])
        manifest, _, _, _ = configured(False)
        argv = manifest['commands'][0]['argv']
        argv.insert(argv.index('--noexecution_log_sort') + 1, '--unregistered')
        with self.assertRaises(ValueError):
            prepare.add_survey_flags(manifest['commands'])

    def test_runner_anchor_drift_is_rejected(self):
        with patch.object(prepare, 'Path', PurePosixPath), self.assertRaises(ValueError):
            prepare.adapt_runner(RUNNER.replace('    return flags\n', '    return list(flags)\n'),
                                 OLD, BINARY, NAMESPACE, True)

    def test_capture_rejects_protocol_modes_quotas_and_claim_changes(self):
        mutations = [lambda m, r: r.update(runfiles_shape_survey=False),
                     lambda m, r: r.update(runfiles_shape_survey=1),
                     lambda m, r: m['capability_protocol']['runfiles_shape_survey']['quotas'].update(entry_limit=9000),
                     lambda m, r: m['capability_protocol']['runfiles_shape_survey'].update(heap_qualification=True),
                     lambda m, r: m['capability_protocol']['runfiles_shape_survey'].update(finite_runfiles_paging=True)]
        for mutate in mutations:
            with self.subTest(mutate=mutate):
                manifest, registration, _, _ = configured(True)
                mutate(manifest, registration)
                with self.assertRaises(ValueError):
                    self.validate(manifest, registration)

    def test_legacy_capture_needs_no_survey_and_retains_unsupported_accounting(self):
        evidence = capture.diagnostic_evidence(console([legacy_record()]), {'unsupportedValues': 1})
        self.assertNotIn('runfiles_shape_survey', evidence)
        with self.assertRaises(ValueError):
            capture.diagnostic_evidence(console([legacy_record()]), {'unsupportedValues': 2})

    def test_complete_census_accepts_reordered_records_and_mixed_v2_classes(self):
        evidence = capture.diagnostic_evidence(console(
            [legacy_record(1), legacy_record(2, False), legacy_record(3)],
            [survey_record(2), survey_record(1)]), {'unsupportedValues': 3}, True)
        capture.require_complete_survey(evidence)
        self.assertEqual(evidence['runfiles_shape_survey']['summary']['eligible'], 2)
        for name in ('whole_object_closure', 'paging_coverage', 'heap_qualification', 'performance_claim'):
            self.assertIs(evidence['runfiles_shape_survey'][name], False)

    def test_complete_census_does_not_hardcode_historical_record_count(self):
        for count in (1, 5, 24):
            with self.subTest(count=count):
                evidence = capture.diagnostic_evidence(console(
                    [legacy_record(i) for i in range(1, count + 1)],
                    [survey_record(i) for i in range(1, count + 1)]), {'unsupportedValues': count}, True)
                capture.require_complete_survey(evidence)

    def test_eligible_mismatch_fails_even_if_both_parsers_pass(self):
        evidence = capture.diagnostic_evidence(console(
            [legacy_record(), legacy_record(2)], [survey_record()]), {'unsupportedValues': 2}, True)
        with self.assertRaisesRegex(ValueError, 'eligible count'):
            capture.require_complete_survey(evidence)

    def test_v2_omission_prevents_comparison_without_relaxing_unsupported_accounting(self):
        rows = [legacy_record(i, rich=i == 1) for i in range(1, 65)]
        data = console(rows, [survey_record()], omitted=2)
        evidence = capture.diagnostic_evidence(data, {'unsupportedValues': 66}, True)
        with self.assertRaisesRegex(ValueError, 'v2 omitted'):
            capture.require_complete_survey(evidence)
        with self.assertRaisesRegex(ValueError, 'attempt counts'):
            capture.diagnostic_evidence(data, {'unsupportedValues': 64}, True)

    def test_each_skip_prevents_complete_census_with_accounted_eligible_count(self):
        for name in ('budget_skipped', 'concurrency_skipped', 'record_limit_skipped'):
            with self.subTest(name=name):
                count = 64 if name == 'record_limit_skipped' else 1
                rich_count = count if name == 'record_limit_skipped' else count + 1
                data = console([legacy_record(i) for i in range(1, rich_count + 1)],
                               [survey_record(i) for i in range(1, count + 1)],
                               final={name: 1, 'eligible': count + 1})
                evidence = capture.diagnostic_evidence(data, {'unsupportedValues': rich_count}, True)
                self.assertEqual(evidence['runfiles_shape_survey']['status'], 'INCOMPLETE_SCOPED_CENSUS')
                with self.assertRaises(ValueError):
                    capture.require_complete_survey(evidence)

    def test_truncated_or_empty_census_cannot_pass(self):
        row = survey_record()
        row.update(opaque_boundaries=1, topology_complete=False, paths_complete=False, truncated=True)
        for data, unsupported in ((console([legacy_record()], [row]), 1), (console([], []), 0)):
            with self.subTest(unsupported=unsupported):
                evidence = capture.diagnostic_evidence(data, {'unsupportedValues': unsupported}, True)
                with self.assertRaisesRegex(ValueError, 'no observations'):
                    capture.require_complete_survey(evidence)

    def test_missing_malformed_survey_and_overflowed_snapshot_fail_closed(self):
        for data in (console([legacy_record()]), console([legacy_record()]) + '\n' + v3.PREFIX + '{}'):
            with self.assertRaises(ValueError):
                capture.diagnostic_evidence(data, {'unsupportedValues': 1}, True)
        data = console([legacy_record()], [survey_record()])
        for value in (True, -1, 1 << 63):
            with self.subTest(value=value), self.assertRaises(ValueError):
                capture.diagnostic_evidence(data, {'unsupportedValues': 1, 'failures': value}, True)


if __name__ == '__main__':
    unittest.main()
