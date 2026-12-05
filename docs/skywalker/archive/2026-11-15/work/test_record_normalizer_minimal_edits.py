"""Pure retained-evidence mutation tests; no workload or status-file writes."""
from copy import deepcopy
import json
import os
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest import mock
from datetime import datetime, timedelta, timezone

import record_normalizer_minimal_edits as record
import test_capture_normalizer_minimal_edits as fixtures

edits = fixtures.edits


def put(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding='utf-8')


class PinsAndCommandsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.evidence = Path(self.temp.name).resolve() / 'work/results/edits/aef21097-v1'
        self.evidence.mkdir(parents=True)
        self.matrix_sha = 'a' * 64

    def matrix(self):
        commands, seal = record.command_plan(self.evidence, str(self.evidence.anchor + 'python'))
        return {'order': record.ORDER, 'attempts_each': 1, 'serial': True, 'stop_on_failure': True,
                'registration_sha256': record.REGISTRATION, 'bundle_sha256': record.BUNDLE,
                'qualification': 'M3_HOLD', 'performance_claim': False, 'commands': commands, 'seal_command': seal,
                'helpers': {name: {'path': str(self.evidence.parents[2] / name), 'sha256': sha}
                            for name, sha in record.HELPERS.items()}}

    def command(self, case='local-upstream'):
        frozen = self.evidence / 'frozen'
        argv = [str(self.evidence.anchor + 'python'), '-B', str(frozen / 'm3_normalizer_minimal_edits.py'), 'run',
                '--manifest', str(frozen / 'registration.json'), '--sha256', record.REGISTRATION, '--case', case]
        if not case.endswith('-upstream'):
            argv += ['--upstream-oracle', str(self.evidence / 'upstream-oracle.json'), '--upstream-oracle-sha256', 'b' * 64]
        return {'case': case, 'argv': argv, 'capture_argv': record.command_plan(self.evidence, argv[0])[0][case]['capture_argv'], 'matrix_registration_sha256': self.matrix_sha,
                'runner_returncode': 0, 'capture_returncode': 0,
                'started_at_utc': '2026-11-15T12:00:00+00:00', 'finished_at_utc': '2026-11-15T12:01:00+00:00'}

    def test_reviewed_matrix_exact_helper_and_execution_order(self):
        record.validate_matrix(self.matrix(), self.evidence, self.matrix_sha)
        for key, value in [('order', list(reversed(record.ORDER))), ('attempts_each', 2),
                           ('serial', False), ('stop_on_failure', False), ('performance_claim', True)]:
            matrix = self.matrix()
            matrix[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                record.validate_matrix(matrix, self.evidence, self.matrix_sha)
        matrix = self.matrix()
        matrix['helpers']['run_normalizer_minimal_edits_matrix.py']['sha256'] = 'c' * 64
        with self.assertRaisesRegex(ValueError, 'helper'):
            record.validate_matrix(matrix, self.evidence, self.matrix_sha)

    def test_exact_candidate_command_requires_oracle_and_rejects_added_flags(self):
        command = self.command('shared-candidate')
        record.validate_command(command, command['case'], self.evidence, self.matrix_sha, 'b' * 64)
        with self.assertRaisesRegex(ValueError, 'before authenticated'):
            record.validate_command(command, command['case'], self.evidence, self.matrix_sha)
        command['argv'].append('--skip-validation')
        with self.assertRaisesRegex(ValueError, 'command differs'):
            record.validate_command(command, command['case'], self.evidence, self.matrix_sha, 'b' * 64)

    def test_command_returncode_type_and_interval_are_not_truthiness_checks(self):
        for key, value in [('runner_returncode', False), ('capture_returncode', '0'),
                           ('finished_at_utc', '2026-11-15T11:00:00+00:00'),
                           ('started_at_utc', '2026-11-15T12:00:00')]:
            command = self.command()
            command[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                record.validate_command(command, command['case'], self.evidence, self.matrix_sha)

    def test_evidence_fence_detects_changed_bytes_and_new_completion(self):
        path = self.evidence / 'raw.json'
        put(path, {'failure': 'original'})
        check = record.Evidence()
        check.read(path)
        check.fence()
        put(path, {'failure': 'substituted'})
        with self.assertRaisesRegex(ValueError, 'changed'):
            check.fence()
        check = record.Evidence()
        future = self.evidence / 'future-command.json'
        self.assertFalse(check.exists(future))
        put(future, {'returncode': 0})
        with self.assertRaisesRegex(ValueError, 'appeared'):
            check.fence()

    def test_missing_and_unsealed_capture_never_promote_summary_pass(self):
        check = record.Evidence()
        self.assertEqual(record.capture_case(check, self.evidence, 'local-upstream', {}, {}, edits)['status'], 'NO_CAPTURE')
        put(self.evidence / 'local-upstream-capture/assessment.json', {'status': edits.PASS})
        row = record.capture_case(record.Evidence(), self.evidence, 'local-upstream', {}, {}, edits)
        self.assertEqual(row['status'], 'UNSEALED_CAPTURE')

    def test_merge_preserves_all_other_status_and_does_not_mutate_inputs(self):
        source = {'source': {'revision': 'newest'}, 'binary': {'revision': 'different'}, 'milestones': {'M3': 'HOLD'},
                  'post_checkpoint_prototypes': {'other': {'status': 'PASS'}}, 'latest_evidence': {'other': 'original'}}
        original = deepcopy(source)
        entry = {'status': 'PARTIAL_MINIMAL_EDIT_EVIDENCE', 'registration': {'path': 'pinned'}, 'passed_cases': 2}
        merged = record.merged_status(source, entry)
        self.assertEqual(source, original)
        self.assertEqual(merged['post_checkpoint_prototypes'][record.KEY], entry)
        del merged['post_checkpoint_prototypes'][record.KEY]
        del merged['latest_evidence'][record.KEY]
        self.assertEqual(merged, original)


class OracleTest(unittest.TestCase):
    def setUp(self):
        self.manifest = {'namespace': '/owned/cells'}
        self.rows = {kind + '-upstream': {'status': edits.PASS, 'accepted_pass': True,
            'result': {'sha256': kind + '-result'}, 'evidence': {'sha256': kind + '-evidence'},
            'differential': {'exact': kind}} for kind in ('local', 'shared')}
        self.oracle = {'schema': edits.SCHEMA, 'status': 'UPSTREAM_DIFFERENTIAL_SEALED',
            'manifest_sha256': edits.manifest_digest(self.manifest), 'qualification': 'M3_HOLD', 'performance_claim': False,
            'cases': {kind: {'root': str(Path(self.manifest['namespace']) / (kind + '-upstream')),
                'result_sha256': kind + '-result', 'evidence_sha256': kind + '-evidence', 'differential': {'exact': kind}}
                for kind in ('local', 'shared')}}

    def test_both_upstream_captures_are_required_and_byte_bound(self):
        record.verify_oracle(self.oracle, self.manifest, self.rows, edits)
        for field in ('result_sha256', 'evidence_sha256', 'differential', 'root'):
            oracle = deepcopy(self.oracle)
            oracle['cases']['shared'][field] = 'substitute'
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, 'retained upstream'):
                record.verify_oracle(oracle, self.manifest, self.rows, edits)

    def test_captured_pass_without_completed_launcher_is_not_a_sealed_upstream(self):
        self.rows['shared-upstream']['accepted_pass'] = False
        with self.assertRaisesRegex(ValueError, 'completed captured pass'):
            record.verify_oracle(self.oracle, self.manifest, self.rows, edits)


class PartialMatrixTest(unittest.TestCase):
    """Use the actual pinned frozen bytes, with synthetic launcher outcomes only."""
    matrix = PinsAndCommandsTest.matrix
    command = PinsAndCommandsTest.command

    def setUp(self):
        PinsAndCommandsTest.setUp(self)
        work = Path(record.__file__).resolve().parent
        shutil.copytree(work / 'results/skywalker-m3-normalizer-minimal-edits/aef21097-v1/frozen', self.evidence / 'frozen')
        for name in record.HELPERS:
            shutil.copyfile(work / name, self.evidence.parents[2] / name)
        put(self.evidence / 'matrix-v1.json', self.matrix())
        self.matrix_sha = edits.sha(self.evidence / 'matrix-v1.json')
        # Only the presentation root changes; all frozen hashes and oracle checks stay real.
        patcher = mock.patch.object(record.proof, 'WORK', self.evidence.parents[2])
        patcher.start()
        self.addCleanup(patcher.stop)

    def entry(self):
        with mock.patch.object(edits.edits.subprocess, 'run', side_effect=AssertionError('no subprocess')):
            return record.build_entry(self.evidence, self.matrix_sha)[0]

    def test_registered_matrix_without_attempt_is_explicitly_partial(self):
        entry = self.entry()
        self.assertEqual(entry['status'], 'PARTIAL_MINIMAL_EDIT_EVIDENCE')
        self.assertEqual(entry['passed_cases'], 0)
        self.assertEqual([row['status'] for row in entry['cases']], ['NOT_ATTEMPTED'] * 6)

    def test_failed_command_without_capture_preserves_codes_and_unknown_launch_boundary(self):
        command = self.command()
        command.update(runner_returncode=1, capture_returncode=1)
        put(self.evidence / 'local-upstream-attempt.json', {key: command[key] for key in ('case', 'argv', 'capture_argv', 'matrix_registration_sha256', 'started_at_utc')})
        put(self.evidence / 'local-upstream-command.json', command)
        row = self.entry()['cases'][0]
        self.assertEqual(row['status'], 'COMMAND_FINISHED_WITHOUT_CAPTURE')
        self.assertEqual(row['runner_returncode'], 1)
        self.assertFalse(row['accepted_pass'])
        self.assertNotIn('native_invocation_started', row)

    def test_later_case_after_failed_or_missing_predecessor_is_rejected(self):
        put(self.evidence / 'shared-upstream-command.json', self.command('shared-upstream'))
        with self.assertRaisesRegex(ValueError, 'launcher prefix'):
            self.entry()
        failed = self.command()
        failed.update(runner_returncode=1, capture_returncode=1)
        put(self.evidence / 'local-upstream-attempt.json', {key: failed[key] for key in ('case', 'argv', 'capture_argv', 'matrix_registration_sha256', 'started_at_utc')})
        put(self.evidence / 'local-upstream-command.json', failed)
        with self.assertRaisesRegex(ValueError, 'launcher prefix'):
            self.entry()

    def test_interrupted_capture_with_pass_summary_stays_unsealed(self):
        put(self.evidence / 'local-upstream-capture/assessment.json', {'status': edits.PASS})
        row = self.entry()['cases'][0]
        self.assertEqual(row['status'], 'UNSEALED_CAPTURE')
        self.assertFalse(row['accepted_pass'])
        self.assertTrue(row['launcher_completion_missing'])
        self.assertIn('assessment.json', row['unsealed_files'])

    def test_exclusive_attempt_without_completion_stays_incomplete(self):
        command = self.command()
        attempt = {key: command[key] for key in ('case', 'argv', 'capture_argv', 'matrix_registration_sha256', 'started_at_utc')}
        put(self.evidence / 'local-upstream-attempt.json', attempt)
        row = self.entry()['cases'][0]
        self.assertEqual(row['status'], 'ATTEMPT_STARTED_WITHOUT_COMPLETION')
        self.assertFalse(row['accepted_pass'])
        attempt['capture_argv'].append('--skip-checks')
        put(self.evidence / 'local-upstream-attempt.json', attempt)
        with self.assertRaisesRegex(ValueError, 'Attempt command differs'):
            self.entry()

    def test_completion_without_exclusive_attempt_and_false_terminal_pass_fail(self):
        command = self.command()
        command.update(runner_returncode=1, capture_returncode=1)
        put(self.evidence / 'local-upstream-command.json', command)
        with self.assertRaisesRegex(ValueError, 'matching exclusive attempt'):
            self.entry()
        attempt = {key: command[key] for key in ('case', 'argv', 'capture_argv', 'matrix_registration_sha256', 'started_at_utc')}
        put(self.evidence / 'local-upstream-attempt.json', attempt)
        put(self.evidence / 'matrix-result.json', {'status': 'REGISTERED_MINIMAL_EDIT_MATRIX_PASS',
            'matrix_registration_sha256': self.matrix_sha, 'qualification': 'M3_HOLD', 'performance_claim': False,
            'completed_cases': [], 'upstream_oracle_sha256': None})
        with self.assertRaisesRegex(ValueError, 'terminal PASS lacks'):
            self.entry()


@unittest.skipUnless(os.name == 'posix', 'Exact native source mode fixture is POSIX-only')
class RetainedReplayTest(unittest.TestCase):
    def setUp(self):
        self.fixture = fixtures.CaptureMutationTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name).resolve() / 'captured'
        self.directory.mkdir()
        self.original = self.fixture.root
        self.manifest = deepcopy(self.fixture.manifest)
        self.recorded = edits.read(self.original / 'manifest.json')
        self.result = deepcopy(self.fixture.result)
        for source, relative in fixtures.capture.common.run_files(self.original, (*edits.PHASES, 'final-shutdown', 'inventories')):
            target = self.directory / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
        provenance = self.directory / 'provenance'
        (provenance / 'edited-source').mkdir(parents=True)
        shutil.copyfile(self.fixture.base['inventory'], provenance / 'original-source-inventory.json')
        shutil.copyfile(self.original / 'source/local.go', provenance / 'edited-source/local.go')
        self.index = {'files': {'provenance/original-source-inventory.json': {
            'sha256': edits.sha(provenance / 'original-source-inventory.json')}}}

    def replay(self):
        return record.replay_pass(edits, self.directory, self.manifest, self.result, self.recorded, self.index)

    def reseal(self):
        run = self.directory / 'run'
        put(run / 'evidence.json', edits.evidence_files(run))
        self.result['evidence_sha256'] = edits.sha(run / 'evidence.json')

    def test_captured_replay_needs_no_original_roots_and_resolves_no_inventory_key(self):
        shutil.rmtree(self.original)
        with mock.patch.object(edits.edits.subprocess, 'run', side_effect=AssertionError('no process')), \
                mock.patch.object(record.proof, 'child', side_effect=AssertionError('unopened key must stay lexical')):
            self.assertEqual(len(self.replay()), 4)
        self.assertFalse(self.original.exists())

    def test_resealed_fake_absence_and_executable_substitution_fail(self):
        path = self.directory / 'run' / edits.PHASES[0] / 'after-artifact-lstat.json'
        original = edits.read(path)
        changed = deepcopy(original)
        changed[edits.NORMALIZER]['allocated_bytes'] = 4096
        put(path, changed)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'fake physical absence'):
            self.replay()
        put(path, original)
        (self.directory / 'run' / edits.PHASES[1] / 'executables/normalize_cmd').write_bytes(b'substituted')
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'retained executable'):
            self.replay()

    def test_retrieval_behavior_argv_and_native_identity_are_independently_bound(self):
        path = self.directory / 'run' / edits.PHASES[1] / 'behavior/normalizer-process.json'
        original = edits.read(path)
        put(path, dict(original, argv=['/wrong/executable']))
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'Captured behavior command'):
            self.replay()
        put(path, original)
        native_path = self.directory / 'run' / edits.PHASES[1] / 'native-result.json'
        value = edits.read(native_path)
        value['instance']['servers'][0]['start_ticks'] += 1
        put(native_path, value)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'daemon'):
            self.replay()

    def test_captured_source_inventory_and_retrieval_cost_cannot_be_coordinately_rewritten(self):
        for name in ('baseline', 'edited', 'final'):
            path = self.directory / 'run/inventories' / (name + '.json')
            value = edits.read(path)
            value['extra.go'] = {'kind': 'file', 'mode': 0o444, 'size': 1, 'sha256': 'f' * 64}
            put(path, value)
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'Captured source delta'):
            self.replay()

    def test_missing_retrieval_charge_or_differential_cannot_pass(self):
        original = deepcopy(self.result['costs'])
        self.result['costs'] = [row for row in original if row['operation'] != edits.PHASES[1] + '_native']
        with self.assertRaisesRegex(ValueError, 'charges differ'):
            self.replay()
        self.result['costs'] = original
        self.result['differential'] = {'forged': True}
        with self.assertRaisesRegex(ValueError, 'differential'):
            self.replay()


@unittest.skipUnless(os.name == 'posix', 'Exact captured native mode fixtures are POSIX-only')
class CompleteMatrixTest(unittest.TestCase):
    def setUp(self):
        self.fixture = fixtures.CaptureMutationTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        fixture = self.fixture
        fixture.make_case('shared-upstream')
        oracle = fixture.evidence / 'upstream-oracle.json'
        edits.seal_upstream(fixture.manifest, oracle)
        binding = {'path': str(oracle), 'sha256': edits.sha(oracle)}
        for case in record.ORDER[2:]:
            fixture.make_case(case, binding)
        self.evidence = fixture.evidence
        self.frozen = fixture.frozen
        self.manifest = fixture.manifest
        for name in record.HELPERS:
            shutil.copyfile(Path(record.__file__).parent / name, fixture.work / name)
        for patcher in (mock.patch.object(record, 'BUNDLE', edits.sha(self.frozen / 'bundle-sha256.json')),
                        mock.patch.object(record, 'REGISTRATION', edits.sha(self.frozen / 'registration.json')),
                        mock.patch.object(record.proof, 'WORK', fixture.work),
                        mock.patch.object(fixtures.capture, 'load_runtime', return_value=edits)):
            patcher.start()
            self.addCleanup(patcher.stop)
        python = '/fixture/python'
        commands, seal = record.command_plan(self.evidence, python)
        matrix = {'order': record.ORDER, 'attempts_each': 1, 'serial': True, 'stop_on_failure': True,
            'registration_sha256': record.REGISTRATION, 'bundle_sha256': record.BUNDLE,
            'qualification': 'M3_HOLD', 'performance_claim': False, 'commands': commands, 'seal_command': seal,
            'helpers': {name: {'path': str(fixture.work / name), 'sha256': sha} for name, sha in record.HELPERS.items()}}
        put(self.evidence / 'matrix-v1.json', matrix)
        self.matrix_sha = edits.sha(self.evidence / 'matrix-v1.json')
        clock = datetime(2026, 11, 15, tzinfo=timezone.utc)
        for i, case in enumerate(record.ORDER):
            self.capture_case(case, binding)
            command = {**commands[case], 'case': case, 'matrix_registration_sha256': self.matrix_sha,
                'started_at_utc': (clock + timedelta(seconds=i * 120)).isoformat()}
            command['argv'] = [binding['sha256'] if item == '$SEALED_UPSTREAM_SHA256' else item for item in command['argv']]
            put(self.evidence / (case + '-attempt.json'), command)
            put(self.evidence / (case + '-command.json'), {**command, 'runner_returncode': 0, 'capture_returncode': 0,
                'finished_at_utc': (clock + timedelta(seconds=i * 120 + 60)).isoformat()})
        attempt = {'argv': seal, 'matrix_registration_sha256': self.matrix_sha,
                   'started_at_utc': (clock + timedelta(seconds=200)).isoformat()}
        put(self.evidence / 'upstream-seal-attempt.json', attempt)
        put(self.evidence / 'upstream-seal-command.json', {**attempt, 'returncode': 0, 'oracle_sha256': binding['sha256'],
            'finished_at_utc': (clock + timedelta(seconds=220)).isoformat()})
        put(self.evidence / 'matrix-result.json', {'status': 'REGISTERED_MINIMAL_EDIT_MATRIX_PASS',
            'matrix_registration_sha256': self.matrix_sha, 'completed_cases': record.ORDER,
            'upstream_oracle_sha256': binding['sha256'], 'qualification': 'M3_HOLD', 'performance_claim': False})

    def capture_case(self, case, binding):
        root = self.fixture.namespace / case
        result = self.fixture.results[case]
        destination = self.evidence / (case + '-capture')
        destination.mkdir()
        files = fixtures.capture.common.run_files(root, (*edits.PHASES, 'final-shutdown', 'inventories'))
        files.extend((path, Path('registration') / path.relative_to(self.frozen))
                     for path in self.frozen.rglob('*') if path.is_file())
        files.append((Path(self.fixture.base['inventory']), Path('provenance/original-source-inventory.json')))
        kind, arm = edits.case_parts(case)
        files.append((root / 'source' / edits.PATCHES[kind]['path'],
                      Path('provenance/edited-source') / Path(edits.PATCHES[kind]['path']).name))
        if arm != 'upstream':
            files.append((Path(binding['path']), Path('provenance/upstream-oracle.json')))
        files.extend((Path(record.__file__).parent / name, Path(name))
                     for name in record.HELPERS if name != 'run_normalizer_minimal_edits_matrix.py')
        index = {}
        for source, relative in files:
            target = destination / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
            index[relative.as_posix()] = {'sha256': edits.sha(target), 'bytes': target.stat().st_size,
                                         'source': str(source)}
        assessment = {key: result.get(key) for key in ('status', 'source_delta', 'differential', 'lifecycle', 'error', 'cleanup_error')}
        assessment.update(case=case, qualification='M3_HOLD', performance_claim=False,
            frozen_bundle_sha256=record.BUNDLE, frozen_bundle=str(self.frozen), source_current_binary_or_m3_promotion=False,
            artifacts={phase: {label: {'sha256': output['sha256'], 'bytes': output['bytes'],
                'file': None if phase == edits.PHASES[0] else 'run/' + phase + '/executables/' + edits.BASENAMES[label]}
                for label, output in value['outputs'].items()} for phase, value in result['phases'].items()},
            materialization={phase: value['materialization'] for phase, value in result['phases'].items()})
        put(destination / 'assessment.json', assessment)
        put(destination / 'capture.json', {'files': index, 'assessment_sha256': edits.sha(destination / 'assessment.json'),
            'qualification': 'M3_HOLD', 'performance_claim': False})

    def entry(self):
        with mock.patch.object(edits.edits.subprocess, 'run', side_effect=AssertionError('no process')):
            return record.build_entry(self.evidence, self.matrix_sha)[0]

    def test_six_retained_captures_replay_to_finite_pass_after_all_mutable_cases_removed(self):
        shutil.rmtree(self.fixture.namespace)
        value = self.entry()
        self.assertEqual(value['status'], 'FINITE_MINIMAL_EDIT_MATRIX_PASS')
        self.assertEqual(value['passed_cases'], 6)
        self.assertEqual(value['qualification'], 'M3_HOLD')

    def test_six_captures_without_final_launcher_receipt_are_still_partial(self):
        (self.evidence / 'matrix-result.json').unlink()
        value = self.entry()
        self.assertEqual(value['status'], 'PARTIAL_MINIMAL_EDIT_EVIDENCE')
        self.assertEqual(value['passed_cases'], 6)


class StatusCasTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.status = Path(temporary.name) / 'status.json'
        self.original = {'source': 'current', 'binary': 'packaged', 'milestones': {'M3': 'HOLD'},
                         'post_checkpoint_prototypes': {'old_toplevel': {'status': 'PASS'}}, 'latest_evidence': {}}
        put(self.status, self.original)
        self.entry = {'status': 'PARTIAL_MINIMAL_EDIT_EVIDENCE', 'passed_cases': 0, 'registration': {'path': 'pinned'}}

    def invoke(self, check, record_flag):
        with mock.patch.object(record.proof, 'STATUS', self.status), \
                mock.patch.object(record.sys, 'platform', 'linux'), \
                mock.patch.object(record, 'build_entry', return_value=(self.entry, check)), \
                mock.patch.object(record.sys, 'argv', ['recorder', record.NAME, '--matrix-sha256', 'a' * 64]
                                  + (['--record'] if record_flag else [])), mock.patch('builtins.print'):
            record.main()

    def test_default_check_never_writes_status_and_record_changes_only_minimal_evidence_key(self):
        original_bytes = self.status.read_bytes()
        self.invoke(mock.Mock(), False)
        self.assertEqual(self.status.read_bytes(), original_bytes)
        self.invoke(mock.Mock(), True)
        result = json.loads(self.status.read_bytes())
        del result['post_checkpoint_prototypes'][record.KEY]
        del result['latest_evidence'][record.KEY]
        self.assertEqual(result, self.original)

    def test_concurrent_status_change_is_not_overwritten(self):
        check = mock.Mock()
        newer = {**self.original, 'source': 'concurrent-new-source'}
        check.fence.side_effect = lambda: put(self.status, newer)
        with self.assertRaisesRegex(ValueError, 'Status changed during verification'):
            self.invoke(check, True)
        self.assertEqual(json.loads(self.status.read_bytes()), newer)


if __name__ == '__main__':
    unittest.main()


