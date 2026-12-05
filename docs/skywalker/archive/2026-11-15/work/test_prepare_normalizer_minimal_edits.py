"""Pure temporary-file preparation proofs; no actual registration or process executes."""
import copy
from contextlib import ExitStack
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import prepare_normalizer_minimal_edits as prep


class PreparationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.work = self.root / 'work'
        self.work.mkdir()
        self.addCleanup(mock.patch.stopall)
        mock.patch.object(prep, 'WORK', self.work).start()
        self.snapshot = 'paging999'
        source = self.work / 'build-snapshots/paging999/candidate-snapshot.json'
        self.put(source, {'snapshot': self.snapshot})
        executable = self.work / 'binary'
        executable.write_bytes(b'not executable: native processes never run in these tests')
        log = self.work / 'native-build.log'
        log.write_text('Build completed successfully')
        commit, mirror = self.work / 'commit.json', self.work / 'mirror.json'
        self.put(commit, {'revision': 'a' * 40, 'tree': 'b' * 40, 'snapshot': self.snapshot,
                          'snapshot_manifest_sha256': prep.sha(source)})
        self.put(mirror, {'revision': 'a' * 40, 'substantive_source_mismatches': []})
        self.binary = {'snapshot': self.snapshot, 'revision': 'a' * 40, 'tree': 'b' * 40,
            'binary': str(executable), 'binary_bytes': executable.stat().st_size, 'binary_sha256': prep.sha(executable),
            'snapshot_manifest_sha256': prep.sha(source)}
        for field, path in (('build_log', log), ('commit_proof', commit), ('source_verification', mirror)):
            self.binary.update({field: str(path), field + '_sha256': prep.sha(path)})
        self.record = self.work / 'results/skywalker-paging/paging999-binary.json'
        self.put(self.record, self.binary)

    def put(self, path, value):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(value), encoding='utf-8')

    def test_binary_proof_binds_build_commit_mirror_snapshot_and_executable(self):
        value, source = prep.binary_proof(self.record, self.snapshot)
        self.assertEqual(value, self.binary)
        self.assertEqual(prep.sha(source), self.binary['snapshot_manifest_sha256'])
        for field in ('binary_sha256', 'build_log_sha256', 'commit_proof_sha256',
                      'source_verification_sha256', 'snapshot_manifest_sha256'):
            bad = dict(self.binary, **{field: 'f' * 64})
            self.put(self.record, bad)
            with self.subTest(field=field), self.assertRaises(ValueError):
                prep.binary_proof(self.record, self.snapshot)

    def test_rehashed_but_inconsistent_commit_mirror_or_failed_build_is_rejected(self):
        for field, replacement in (('commit_proof', {'revision': 'c' * 40}),
                                   ('source_verification', {'substantive_source_mismatches': ['bad.java']}),
                                   ('build_log', 'Build failed')):
            binary = copy.deepcopy(self.binary)
            path = Path(binary[field])
            old = path.read_bytes()
            if isinstance(replacement, dict):
                self.put(path, dict(prep.read(path), **replacement))
            else:
                path.write_text(replacement)
            binary[field + '_sha256'] = prep.sha(path)
            self.put(self.record, binary)
            with self.subTest(field=field), self.assertRaises(ValueError):
                prep.binary_proof(self.record, self.snapshot)
            path.write_bytes(old)

    def test_explicit_binary_record_pin_fails_before_preparation(self):
        with mock.patch.object(prep, 'checked', side_effect=AssertionError('no process')):
            with self.assertRaisesRegex(ValueError, 'Explicit binary record pin'):
                prep.prepare(self.record, 'f' * 64, self.root / 'unused', self.root / 'namespace',
                             self.root / 'reviewed', 'f' * 64)
        self.assertFalse((self.root / 'unused').exists())

    def runtime_fixture(self):
        reuse = self.work / 'reuse'
        reuse.mkdir()
        runtime = self.work / 'skywalker/scripts/skywalker'
        runtime.mkdir(parents=True)
        for name in prep.OLD_FILES:
            (reuse / name).write_text('# immutable helper fixture ' + name)
        for name in prep.NEW_FILES:
            (runtime / name).write_text('# reviewed runner fixture ' + name)
        self.put(reuse / 'bundle-sha256.json', {'files': {name: prep.sha(reuse / name) for name in prep.OLD_FILES}})
        reviewed = self.work / 'reviewed.json'
        self.put(reviewed, {'status': 'REVIEWED_FOR_FREEZE',
                           'files': {name: prep.sha(runtime / name) for name in prep.NEW_FILES}})
        (self.work / 'prepare_normalizer_reuse.py').write_text('# frozen preparation dependency fixture')
        return reuse, runtime, reviewed

    @unittest.skipUnless(prep.sys.platform == 'linux', 'production namespace guard is Linux-only')
    def test_preparation_copies_pinned_bytes_and_only_runs_prepare_pure_tests_upstream_check(self):
        reuse, runtime, reviewed = self.runtime_fixture()
        evidence = self.work / 'results/skywalker-m3-normalizer-minimal-edits/fixture'
        namespace = Path('/home/jgett/skywalker-m3-normalizer-minimal-edits-never-run') / self.root.name
        calls = []

        def checked(argv, frozen, destination):
            calls.append(argv)
            destination.write_text('pure fixture, no process invoked')
            if 'prepare' in argv:
                pins = {name: prep.sha(frozen / name) for name in (*prep.OLD_FILES, *prep.NEW_FILES)}
                self.put(frozen / 'registration.json', {'runtime_files': pins, 'namespace': str(namespace),
                    'candidate': {'provenance': {'path': str(frozen / 'candidate-binary.json'),
                                                'sha256': prep.sha(frozen / 'candidate-binary.json')}},
                    'cases': ['local-upstream', 'shared-upstream']})

        with mock.patch.object(prep, 'HISTORICAL', reuse), mock.patch.object(prep, 'HISTORICAL_SHA', prep.sha(reuse / 'bundle-sha256.json')), \
                mock.patch.object(prep, 'checked', side_effect=checked):
            result = prep.prepare(self.record, prep.sha(self.record), evidence, namespace, reviewed, prep.sha(reviewed))
        self.assertEqual(result['status'], 'PREPARED_NOT_EXECUTED')
        self.assertFalse(namespace.exists())
        self.assertEqual(len(calls), 3)
        self.assertIn('prepare', calls[0])
        self.assertIn('unittest', calls[1])
        self.assertIn('test_m3_normalizer_edits', calls[1])
        self.assertIn('test_m3_normalizer_minimal_edits', calls[1])
        self.assertIn('test_m3_normalizer_reuse', calls[1])
        self.assertIn('--check', calls[2])
        self.assertEqual(calls[2][calls[2].index('--case') + 1], 'local-upstream')
        self.assertTrue(all('build' not in argv and '--upstream-oracle' not in argv for argv in calls))
        frozen = evidence / 'frozen'
        index = prep.read(frozen / 'bundle-sha256.json')['files']
        for name, digest in index.items():
            self.assertEqual(prep.sha(frozen / name), digest)
        for name in prep.NEW_FILES:
            self.assertEqual(prep.sha(frozen / name), prep.sha(runtime / name))
        prepared = prep.read(frozen / 'preparation.json')
        self.assertEqual(prepared['binary_record_sha256'], prep.sha(self.record))
        self.assertEqual(prepared['runtime_review_sha256'], prep.sha(reviewed))
        self.assertEqual(prepared['explicit_binary_record'], {'path': str(self.record), 'sha256': prep.sha(self.record)})
        with self.assertRaisesRegex(ValueError, 'unsafe or reused'):
            prep.prepare(self.record, prep.sha(self.record), evidence, namespace, reviewed, prep.sha(reviewed))

    @unittest.skipUnless(prep.sys.platform == 'linux', 'production namespace guard is Linux-only')
    def test_changed_review_or_helper_stops_before_any_frozen_destination_or_subprocess(self):
        reuse, runtime, reviewed = self.runtime_fixture()
        pin = prep.sha(reuse / 'bundle-sha256.json')
        namespace = Path('/home/jgett/skywalker-m3-normalizer-minimal-edits-never-run') / self.root.name
        evidence = self.work / 'results/skywalker-m3-normalizer-minimal-edits/fixture'
        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(prep, 'HISTORICAL', reuse))
            stack.enter_context(mock.patch.object(prep, 'HISTORICAL_SHA', pin))
            called = stack.enter_context(mock.patch.object(prep, 'checked', side_effect=AssertionError('must not run')))
            with self.assertRaisesRegex(ValueError, 'reviewed|Reviewed'):
                prep.prepare(self.record, prep.sha(self.record), evidence, namespace, reviewed, 'f' * 64)
            (runtime / prep.NEW_FILES[0]).write_text('changed after review')
            with self.assertRaisesRegex(ValueError, 'review'):
                prep.prepare(self.record, prep.sha(self.record), evidence, namespace, reviewed, prep.sha(reviewed))
            (reuse / prep.OLD_FILES[0]).write_text('changed historical dependency')
            with self.assertRaisesRegex(ValueError, 'dependency changed'):
                prep.prepare(self.record, prep.sha(self.record), evidence, namespace, reviewed, prep.sha(reviewed))
            self.assertFalse(evidence.exists())
            called.assert_not_called()


if __name__ == '__main__':
    unittest.main()
