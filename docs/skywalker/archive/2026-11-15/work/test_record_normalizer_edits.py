"""Pure retained-evidence mutation tests; no workload or status-file writes."""
from copy import deepcopy
import json
import os
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest import mock

import record_normalizer_edits as record
import test_capture_normalizer_edits as fixtures

edits = fixtures.edits


def put(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding='utf-8')


class PinsAndCommandsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.evidence = Path(self.temp.name).resolve() / 'work/results/edits/d7265b43-v1'
        self.evidence.mkdir(parents=True)
        self.matrix_sha = 'a' * 64

    def matrix(self):
        return {'order': record.ORDER, 'attempts_each': 1, 'serial': True, 'stop_on_failure': True,
                'registration_sha256': record.REGISTRATION, 'bundle_sha256': record.BUNDLE,
                'qualification': 'M3_HOLD', 'performance_claim': False,
                'helpers': {name: {'path': str(self.evidence.parents[2] / name), 'sha256': sha}
                            for name, sha in record.HELPERS.items()}}

    def command(self, case='local-upstream'):
        frozen = self.evidence / 'frozen'
        argv = [str(self.evidence.anchor + 'python'), '-B', str(frozen / 'm3_normalizer_edits.py'), 'run',
                '--manifest', str(frozen / 'registration.json'), '--sha256', record.REGISTRATION, '--case', case]
        if not case.endswith('-upstream'):
            argv += ['--upstream-oracle', str(self.evidence / 'upstream-oracle.json'), '--upstream-oracle-sha256', 'b' * 64]
        return {'case': case, 'argv': argv, 'matrix_registration_sha256': self.matrix_sha,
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
        matrix['helpers']['run_normalizer_edits_matrix.py']['sha256'] = 'c' * 64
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
        entry = {'status': 'PARTIAL_EDIT_EVIDENCE', 'registration': {'path': 'pinned'}, 'passed_cases': 2}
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
        shutil.copytree(work / 'results/skywalker-m3-normalizer-edits/d7265b43-v1/frozen', self.evidence / 'frozen')
        for name in record.HELPERS:
            shutil.copyfile(work / name, self.evidence.parents[2] / name)
        put(self.evidence / 'matrix-v1.json', self.matrix())
        self.matrix_sha = edits.sha(self.evidence / 'matrix-v1.json')
        # Only the presentation root changes; all frozen hashes and oracle checks stay real.
        patcher = mock.patch.object(record.proof, 'WORK', self.evidence.parents[2])
        patcher.start()
        self.addCleanup(patcher.stop)

    def entry(self):
        with mock.patch.object(edits.subprocess, 'run', side_effect=AssertionError('no subprocess')):
            return record.build_entry(self.evidence, self.matrix_sha)[0]

    def test_registered_matrix_without_attempt_is_explicitly_partial(self):
        entry = self.entry()
        self.assertEqual(entry['status'], 'PARTIAL_EDIT_EVIDENCE')
        self.assertEqual(entry['passed_cases'], 0)
        self.assertEqual([row['status'] for row in entry['cases']], ['NOT_ATTEMPTED'] * 6)

    def test_failed_command_without_capture_preserves_codes_and_unknown_launch_boundary(self):
        command = self.command()
        command.update(runner_returncode=1, capture_returncode=1)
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


@unittest.skipUnless(os.name == 'posix', 'Exact native source mode fixture is POSIX-only')
class RetainedReplayTest(unittest.TestCase):
    def setUp(self):
        self.fixture = fixtures.CaptureMutationTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name).resolve() / 'captured'
        self.directory.mkdir()
        self.manifest = deepcopy(self.fixture.manifest)
        # The existing pure fixture's root is not named for its case; bind the recorder's
        # registered root to it using a renamed case root before constructing native argv.
        self.original = self.fixture.root
        self.case = 'local-upstream'
        self.manifest['namespace'] = str(self.original / 'registered')
        self.native_root = Path(self.manifest['namespace']) / self.case
        self.recorded = deepcopy(self.fixture.recorded)
        self.result = deepcopy(self.fixture.result)
        self.recorded['manifest'] = self.manifest
        self.recorded['commands'] = {phase: edits.phase_command(self.fixture.base, self.native_root, 'upstream', phase, '/fake/bazel')
                                     for phase in edits.PHASES}
        self.result['manifest_sha256'] = edits.manifest_digest(self.manifest)
        put(self.original / 'manifest.json', self.recorded)
        for phase in edits.PHASES:
            directory = self.original / phase
            native = edits.read(directory / 'native-result.json')
            native['argv'] = self.recorded['commands'][phase]['argv']
            native['cwd'] = str(self.native_root / 'source')
            native['instance']['servers'][0]['output_base'] = str(self.native_root / 'base')
            put(directory / 'native-result.json', native)
            bep = directory / 'bep.jsonl'
            bep.write_text(bep.read_text().replace(self.original.as_uri(), self.native_root.as_uri()))
            for name, argv in edits.behavior_commands(self.native_root / phase).items():
                put(directory / 'behavior' / (name + '-process.json'), {'argv': argv, 'returncode': 0})
            (directory / 'behavior/schema.stdout').write_text('File generated at ' + str(self.native_root / phase / 'behavior/schema.json') + '\n')
        shutdown = edits.read(self.original / 'final-shutdown/native-result.json')
        shutdown['argv'] = self.recorded['commands']['baseline']['shutdown_argv']
        put(self.original / 'final-shutdown/native-result.json', shutdown)
        self.fixture.fixture.reseal(self.result)
        for source, relative in fixtures.capture.common.run_files(self.original, (*edits.PHASES, 'final-shutdown', 'inventories')):
            target = self.directory / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
        provenance = self.directory / 'provenance'
        (provenance / 'edited-source').mkdir(parents=True)
        shutil.copyfile(self.fixture.base['inventory'], provenance / 'original-source-inventory.json')
        shutil.copyfile(self.original / 'source/source.go', provenance / 'edited-source/source.go')
        self.index = {'files': {'provenance/original-source-inventory.json': {'sha256': edits.sha(provenance / 'original-source-inventory.json')}}}

    def replay(self):
        return record.replay_pass(edits, self.directory, self.manifest, self.result, self.recorded, self.index)

    def reseal_capture(self):
        run = self.directory / 'run'
        put(run / 'evidence.json', edits.evidence_files(run))
        self.result['evidence_sha256'] = edits.sha(run / 'evidence.json')

    def test_retained_raw_replay_needs_no_original_build_cache_source_or_executable(self):
        shutil.rmtree(self.original / 'source')
        with mock.patch.object(edits.subprocess, 'run', side_effect=AssertionError('no subprocess')):
            self.assertEqual(len(self.replay()), 3)
        self.assertFalse(self.native_root.exists())

    def test_resealed_executable_or_behavior_substitution_is_detected(self):
        path = self.directory / 'run/edited/executables/normalize_cmd'
        path.write_bytes(b'forged executable')
        self.reseal_capture()
        with self.assertRaisesRegex(ValueError, 'retained executable'):
            self.replay()

    def test_resealed_native_binary_or_source_view_substitution_is_detected(self):
        path = self.directory / 'run/edited/native-result.json'
        value = edits.read(path)
        value['instance']['binary_sha256'] = 'f' * 64
        put(path, value)
        self.reseal_capture()
        with self.assertRaisesRegex(ValueError, 'Native command/source/binary'):
            self.replay()

    def test_resealed_shared_source_inventory_change_is_not_exact_patch(self):
        path = self.directory / 'run/inventories/final.json'
        value = edits.read(path)
        value['stable']['mode'] = 0o500
        put(path, value)
        self.reseal_capture()
        with self.assertRaisesRegex(ValueError, 'source delta'):
            self.replay()

    def test_summary_cannot_change_exact_differential_or_lifecycle(self):
        self.result['differential'] = {'fabricated': True}
        with self.assertRaisesRegex(ValueError, 'differential'):
            self.replay()
        self.result['differential'] = self.fixture.result['differential']
        self.result['lifecycle']['wall_seconds'] = float('nan')
        with self.assertRaisesRegex(ValueError, 'lifecycle'):
            self.replay()


if __name__ == '__main__':
    unittest.main()
