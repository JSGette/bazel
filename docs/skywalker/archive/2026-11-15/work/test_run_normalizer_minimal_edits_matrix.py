"""Pure launcher protocol/failure tests. Every subprocess is replaced by a fixture."""
import json
from pathlib import Path
import shutil
import tempfile
import types
import unittest
from unittest import mock

import run_normalizer_minimal_edits_matrix as launch

REAL_WORK = Path(__file__).resolve().parent


def put(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding='utf-8')


class MatrixTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.work = Path(temporary.name).resolve() / 'work'
        self.evidence = self.work / 'results/skywalker-m3-normalizer-minimal-edits' / launch.NAME
        self.frozen = self.evidence / 'frozen'
        shutil.copytree(REAL_WORK / 'results/skywalker-m3-normalizer-minimal-edits' / launch.NAME / 'frozen', self.frozen)
        manifest = launch.common.read(self.frozen / 'registration.json')
        manifest['namespace'] = str(self.work / 'never-executed-cases')
        put(self.frozen / 'registration.json', manifest)
        put(self.frozen / 'bundle-sha256.json', {'files': {
            path.relative_to(self.frozen).as_posix(): launch.common.sha(path)
            for path in self.frozen.rglob('*') if path.is_file() and path.name != 'bundle-sha256.json'}})
        for name in launch.HELPERS:
            shutil.copyfile(REAL_WORK / name, self.work / name)
        for patcher in (mock.patch.object(launch, 'WORK', self.work),
                        mock.patch.object(launch, 'BUNDLE', launch.common.sha(self.frozen / 'bundle-sha256.json')),
                        mock.patch.object(launch, 'REGISTRATION', launch.common.sha(self.frozen / 'registration.json')),
                        mock.patch.object(launch.sys, 'platform', 'linux')):
            patcher.start()
            self.addCleanup(patcher.stop)
        self.calls = []

    def execute(self, argv):
        self.calls.append(argv)
        if 'seal-upstream' in argv:
            put(self.evidence / 'upstream-oracle.json', {'synthetic': 'launcher test only'})
        return types.SimpleNamespace(returncode=0)

    def run_fixture(self, execute=None):
        with mock.patch.object(launch.subprocess, 'run', side_effect=execute or self.execute), mock.patch('builtins.print'):
            return launch.run(self.evidence, launch.BUNDLE)

    def test_exact_serial_order_attempts_capture_and_new_seal_are_registered_before_execution(self):
        def execute(argv):
            matrix = launch.common.read(self.evidence / 'matrix-v1.json')
            self.assertEqual(matrix['order'], launch.ORDER)
            if 'seal-upstream' in argv:
                self.assertTrue((self.evidence / 'upstream-seal-attempt.json').is_file())
            elif '--case' in argv:
                case = argv[argv.index('--case') + 1]
                attempt = launch.common.read(self.evidence / (case + '-attempt.json'))
                self.assertIn(argv, (attempt['argv'], attempt['capture_argv']))
            return self.execute(argv)
        result = self.run_fixture(execute)
        self.assertEqual(result['status'], launch.PASS)
        self.assertEqual(result['completed_cases'], launch.ORDER)
        self.assertEqual(len(self.calls), 13)
        self.assertIn('seal-upstream', self.calls[4])
        run_calls = [argv for argv in self.calls if 'run' in argv]
        self.assertEqual([argv[argv.index('--case') + 1] for argv in run_calls], launch.ORDER)
        for index, argv in enumerate(run_calls):
            self.assertEqual('--upstream-oracle-sha256' in argv, index >= 2)
            if index >= 2:
                self.assertEqual(argv[-1], result['upstream_oracle_sha256'])
        with self.assertRaisesRegex(ValueError, 'already attempted'):
            self.run_fixture()

    def test_failed_native_is_captured_once_and_no_later_case_runs(self):
        def execute(argv):
            self.execute(argv)
            return types.SimpleNamespace(returncode=1 if 'run' in argv else 0)
        result = self.run_fixture(execute)
        self.assertEqual(result['status'], 'FAILED_OR_INCOMPLETE')
        self.assertEqual(len(self.calls), 2)
        self.assertEqual(result['completed_cases'], [])
        command = launch.common.read(self.evidence / 'local-upstream-command.json')
        self.assertEqual((command['runner_returncode'], command['capture_returncode']), (1, 0))

    def test_helper_drift_after_runner_stops_before_capture_and_preserves_attempt(self):
        def execute(argv):
            self.execute(argv)
            (self.work / 'capture_normalizer_minimal_edits.py').write_text('changed after admission')
            return types.SimpleNamespace(returncode=0)
        result = self.run_fixture(execute)
        self.assertEqual(len(self.calls), 1)
        self.assertEqual(result['status'], 'FAILED_OR_INCOMPLETE')
        row = launch.common.read(self.evidence / 'local-upstream-command.json')
        self.assertIsNone(row['capture_returncode'])
        self.assertIn('helper changed', row['error'])

    def test_drift_after_capture_cannot_publish_matrix_pass(self):
        def execute(argv):
            self.execute(argv)
            if 'run' not in argv:
                (self.work / 'prepare_normalizer_minimal_edits.py').write_text('late helper drift')
            return types.SimpleNamespace(returncode=0)
        result = self.run_fixture(execute)
        self.assertEqual(result['completed_cases'], [])
        self.assertIn('helper changed', result['error'])
        self.assertEqual(len(self.calls), 2)

    def test_failed_seal_stops_before_first_candidate(self):
        def execute(argv):
            self.execute(argv)
            return types.SimpleNamespace(returncode=1 if 'seal-upstream' in argv else 0)
        result = self.run_fixture(execute)
        self.assertEqual(len(self.calls), 5)
        self.assertEqual(result['completed_cases'], launch.ORDER[:2])
        self.assertEqual(launch.common.read(self.evidence / 'upstream-seal-command.json')['returncode'], 1)
        self.assertFalse((self.evidence / 'local-candidate-attempt.json').exists())

    def test_sealed_oracle_drift_between_candidates_stops_immediately(self):
        def execute(argv):
            self.execute(argv)
            if '--case' in argv and argv[argv.index('--case') + 1] == 'local-candidate':
                put(self.evidence / 'upstream-oracle.json', {'forged': True})
            return types.SimpleNamespace(returncode=0)
        result = self.run_fixture(execute)
        self.assertEqual(result['completed_cases'], launch.ORDER[:2])
        self.assertEqual(len(self.calls), 6)
        self.assertIn('Upstream seal changed', result['error'])

    def test_preexisting_attempt_or_stale_bundle_rejected_before_launch(self):
        with mock.patch.object(launch.subprocess, 'run', side_effect=AssertionError('must not execute')):
            with self.assertRaisesRegex(ValueError, 'Exact prepared'):
                launch.run(self.evidence, 'f' * 64)
            put(self.evidence / 'shared-candidate-attempt.json', {'interrupted': True})
            with self.assertRaisesRegex(ValueError, 'Case already attempted'):
                launch.run(self.evidence, launch.BUNDLE)
        self.assertFalse((self.evidence / 'matrix-v1.json').exists())


if __name__ == '__main__':
    unittest.main()
