"""Pure receipt/capture mutations in temporary roots; never run cleanup or workloads."""
from copy import deepcopy
import io
import json
import os
from pathlib import Path
import stat
import tempfile
import unittest
from unittest import mock

import record_normalizer_edits_cleanup_v1 as record

cleanup = record.cleanup


def put(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding='utf-8')


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(value)


class ReceiptTest(unittest.TestCase):
    """Use actual Evidence, recovery, byte, membership and status-merge validation."""

    def patch(self, obj, name, value):
        patcher = mock.patch.object(obj, name, value)
        patcher.start()
        self.addCleanup(patcher.stop)

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.work = Path(temporary.name).resolve() / 'work'
        self.evidence = self.work / 'results/edits/d7265b43-v1'
        self.namespace = self.work / 'native/d7265b43-v1'
        self.directory = self.evidence / 'cache-cleanup-v1'
        self.directory.mkdir(parents=True)
        self.status_path = self.work.parent / 'outputs/SkyWalker-status.json'
        for obj, name, value in (
                (record.proof, 'WORK', self.work), (record.proof, 'STATUS', self.status_path),
                (cleanup, 'WORK', self.work), (cleanup, 'EVIDENCE', self.evidence),
                (cleanup, 'NAMESPACE', self.namespace), (cleanup, 'DEST', self.directory)):
            self.patch(obj, name, value)
        # Replace immutable test inputs, not any verification implementation.
        helpers = {}
        for name in cleanup.HELPER_PINS:
            write(self.work / name, ('synthetic pinned ' + name).encode())
            helpers[name] = cleanup.sha(self.work / name)
        helper = self.work / 'cleanup_normalizer_edits_d726_v1.py'
        write(helper, b'synthetic reviewed cleanup')
        self.patch(record, 'HELPER_SHA', cleanup.sha(helper))
        self.patch(cleanup, 'HELPER_PINS', helpers)
        frozen = self.evidence / 'frozen'
        put(frozen / 'registration.json', {'namespace': str(self.namespace), 'fixture': True})
        put(frozen / 'bundle-sha256.json', {'files': {
            'registration.json': cleanup.sha(frozen / 'registration.json')}})
        put(self.evidence / 'matrix-v1.json', {'fixture': 'six-case matrix'})
        self.patch(cleanup, 'BUNDLE_SHA', cleanup.sha(frozen / 'bundle-sha256.json'))
        self.patch(cleanup, 'REGISTRATION_SHA', cleanup.sha(frozen / 'registration.json'))
        self.patch(cleanup, 'MATRIX_SHA', cleanup.sha(self.evidence / 'matrix-v1.json'))
        put(self.evidence / 'upstream-oracle.json', {'fixture': 'sealed upstream'})
        put(self.evidence / 'upstream-seal-command.json', {'returncode': 0})
        self.make_recovery()
        self.entry = {'status': 'FINITE_TOPLEVEL_EDIT_MATRIX_PASS', 'passed_cases': 6,
                      'required_cases': 6, 'qualification': 'M3_HOLD', 'performance_claim': False,
                      'cases': []}
        for field, path in (
                ('registration', frozen / 'registration.json'), ('bundle', frozen / 'bundle-sha256.json'),
                ('matrix', self.evidence / 'matrix-v1.json'),
                ('upstream_oracle', self.evidence / 'upstream-oracle.json'),
                ('upstream_seal_command', self.evidence / 'upstream-seal-command.json')):
            self.entry[field] = cleanup.binding(path)
        sealed = {}
        for case in cleanup.CASES:
            self.entry['cases'].append(self.make_capture(case, sealed))
        self.status = {'source_checkpoint': {'revision': 'source-newer-than-binary'},
                       'packaged_binary': {'revision': 'untouched'},
                       'milestones': {'M0': 'INCOMPLETE', 'M3': 'INCOMPLETE'},
                       'post_checkpoint_prototypes': {
                           cleanup.KEY: self.entry, 'unrelated': {'status': 'PRESERVED'}},
                       'latest_evidence': {'untouched': 'old-link'}}
        targets = list(map(str, cleanup.fixed_targets()))
        self.plan = {'status': 'VERIFIED_PLAN', 'targets': targets,
                     'target_identities': {path: [1, index + 1] for index, path in enumerate(targets)},
                     'allocated_bytes': {path: 4096 for path in targets}, 'allocated_total': 4096 * 36,
                     'helper_sha256': record.HELPER_SHA, 'dependencies': helpers,
                     'proofs': {'recorded_matrix': deepcopy(self.entry), 'cases': sealed,
                                'recording_recovery': cleanup.recording_recovery(),
                                'bundle_sha256': cleanup.BUNDLE_SHA, 'matrix_sha256': cleanup.MATRIX_SHA},
                     'additional_native_evidence': []}
        self.preserved = {'status': 'SEALED', 'files': []}
        for case in cleanup.CASES:
            self.add_archive(self.namespace / case / 'base/server/jvm.out',
                             case + '/base/server/jvm.out', (case + ' native log').encode())
        for name in cleanup.RECOVERY_PINS:
            source = self.evidence / 'recorder-recovery-v2' / name
            self.add_archive(source, 'recorder-recovery-v2/' + name, source.read_bytes())
        for number, path in enumerate(targets, 1):
            put(self.directory / f'removed-{number:03d}.json',
                {'path': path, 'owner_directory_modes_repaired': number % 3})
        self.receipt = {'status': 'COMPLETE', 'removed': targets,
                        'free_bytes_before': 1000, 'free_bytes_after': 1500, 'free_bytes_change': 500,
                        'measurement': 'Filesystem free-space delta, not attributed savings.'}
        self.seal()
        put(self.status_path, self.status)
        # These are forbidden live replays/destructive actions, not test doubles for validate.
        for obj, name in ((cleanup, 'verify_evidence'), (record.recording, 'build_entry'),
                          (cleanup.shutil, 'rmtree'), (cleanup.subprocess, 'run')):
            patcher = mock.patch.object(obj, name, side_effect=AssertionError('forbidden live operation'))
            patcher.start()
            self.addCleanup(patcher.stop)

    def make_recovery(self):
        root = self.evidence / 'recorder-recovery-v2'
        observed = {'status': 'IDENTIFIED_RECORDER_REPLACEMENT', 'pid': 2768501,
                    'process_start_ticks': 8691653,
                    'argv': ['python3', '-B', str(self.work / 'record_normalizer_edits.py'),
                             cleanup.NAME, '--matrix-sha256', cleanup.MATRIX_SHA],
                    'original_recorder_sha256': cleanup.HELPER_PINS['record_normalizer_edits.py'],
                    'replacement_recorder_sha256': cleanup.HELPER_PINS['record_normalizer_edits_v2.py'],
                    'native_invocations_repeated': False, 'status_before_sha256': 'a' * 64}
        put(root / 'identified-process.json', observed)
        put(root / 'interruption.json', {'status': 'RECORDER_INTERRUPTED_BEFORE_STATUS_WRITE',
            'process_signalled': True, 'pidfd_exit_observed': True, 'native_invocations_repeated': False,
            'identified_process_sha256': cleanup.sha(root / 'identified-process.json'),
            'status_after_sha256': 'a' * 64})
        write(root / 'original-recorder.py', (self.work / 'record_normalizer_edits.py').read_bytes())
        self.patch(cleanup, 'RECOVERY_PINS', {path.name: cleanup.sha(path) for path in root.iterdir()})

    def make_capture(self, case, sealed):
        root, capture = self.namespace / case, self.evidence / (case + '-capture')
        files, artifacts = {}, {}

        def captured(relative, payload):
            source = root / relative.removeprefix('run/')
            write(source, payload)
            target = capture / relative
            write(target, payload)
            files[relative] = {'source': str(source), 'sha256': cleanup.sha(target),
                               'bytes': len(payload), 'source_mode': stat.S_IMODE(source.stat().st_mode),
                               'source_symlink_target': None}

        captured('run/result.json', json.dumps({'case': case, 'status': 'NORMALIZER_EDIT_CAPABILITY_PASS'}).encode())
        captured('run/evidence.json', b'{"fixture":"retained raw evidence"}')
        for phase in cleanup.PHASES:
            artifacts[phase] = {}
            for name in ('normalize_cmd', 'schema_cmd'):
                relative = 'run/' + phase + '/executables/' + name
                captured(relative, (case + '/' + phase + '/' + name).encode())
                artifacts[phase][name] = {'file': relative, 'sha256': files[relative]['sha256'],
                                          'bytes': files[relative]['bytes']}
        put(capture / 'assessment.json', {'case': case, 'status': 'NORMALIZER_EDIT_CAPABILITY_PASS',
            'qualification': 'M3_HOLD', 'performance_claim': False, 'artifacts': artifacts})
        put(capture / 'capture.json', {'assessment_sha256': cleanup.sha(capture / 'assessment.json'), 'files': files})
        put(self.evidence / (case + '-command.json'), {'case': case, 'runner_returncode': 0})
        row = {'case': case, 'accepted_pass': True, 'status': 'NORMALIZER_EDIT_CAPABILITY_PASS',
               'runner_returncode': 0, 'capture_returncode': 0, 'artifacts': artifacts}
        for field, path in (('capture', capture / 'capture.json'), ('assessment', capture / 'assessment.json'),
                            ('result', capture / 'run/result.json'), ('evidence', capture / 'run/evidence.json'),
                            ('command', self.evidence / (case + '-command.json'))):
            row[field] = cleanup.binding(path)
        sealed[case] = {'capture_sha256': cleanup.sha(capture / 'capture.json'),
                        'assessment_sha256': cleanup.sha(capture / 'assessment.json'),
                        'result_sha256': cleanup.sha(root / 'result.json'), 'files': len(files),
                        'bytes': sum(value['bytes'] for value in files.values()), 'artifacts': artifacts}
        return row

    def add_archive(self, source, relative, payload):
        path = self.directory / 'native-evidence' / relative
        write(path, payload)
        row = {'source': str(source), 'relative': relative, 'bytes': len(payload),
               'sha256': cleanup.sha(path), 'original_mode': 0o644,
               'source_symlink_target': None, 'resolved_source': str(source)}
        self.plan['additional_native_evidence'].append(row)
        self.preserved['files'].append({**row, 'archive_relative': 'native-evidence/' + relative,
                                        'archive_mode': stat.S_IMODE(path.stat().st_mode)})

    def seal(self):
        put(self.directory / 'plan.json', self.plan)
        put(self.directory / 'preservation.json', self.preserved)
        self.receipt.update(plan_sha256=cleanup.sha(self.directory / 'plan.json'),
                            preservation_sha256=cleanup.sha(self.directory / 'preservation.json'))
        put(self.directory / 'receipt.json', self.receipt)
        self.receipt_sha = cleanup.sha(self.directory / 'receipt.json')

    def validate(self):
        return record.validate(self.receipt_sha, self.status)

    def add_captured_deleted_alias(self):
        case = cleanup.CASES[0]
        root, capture = self.namespace / case, self.evidence / (case + '-capture')
        source = root / 'base/java.log'
        relative = 'run/base/java.log'
        payload = b'captured native log alias bytes'
        captured = capture / relative
        write(captured, payload)  # A capture/archive is always regular bytes, never a symlink.
        index = cleanup.read(capture / 'capture.json')
        index['files'][relative] = {
            'source': str(source), 'source_symlink_target': 'java.actual.log',
            'bytes': len(payload), 'sha256': cleanup.sha(captured), 'source_mode': 0o644}
        put(capture / 'capture.json', index)
        self.entry['cases'][0]['capture'] = cleanup.binding(capture / 'capture.json')
        sealed = self.plan['proofs']['cases'][case]
        sealed['capture_sha256'] = cleanup.sha(capture / 'capture.json')
        sealed['files'] += 1
        sealed['bytes'] += len(payload)
        self.plan['proofs']['recorded_matrix'] = deepcopy(self.entry)
        self.add_archive(source, case + '/base/java.log', payload)
        for row in (self.plan['additional_native_evidence'][-1], self.preserved['files'][-1]):
            row['source_symlink_target'] = 'java.actual.log'
            row['resolved_source'] = str(root / 'base/java.actual.log')
        self.seal()
        return source, self.directory / self.preserved['files'][-1]['archive_relative']

    def invoke(self, *extra):
        with mock.patch.object(record.sys, 'platform', 'linux'), mock.patch.object(
                record.sys, 'argv', ['recorder', '--receipt-sha256', self.receipt_sha, *extra]), \
                mock.patch('sys.stdout', new_callable=io.StringIO) as output:
            record.main()
        return json.loads(output.getvalue())

    def test_complete_36_receipts_recovery_and_retained_captures_validate(self):
        original = deepcopy(self.status)
        additions, check = self.validate()
        self.assertEqual(self.status, original)
        saved = additions['cache_cleanup']
        self.assertEqual(saved['removed_directories'], 36)
        self.assertEqual(saved['retained_stage_executables'], 36)
        self.assertEqual(saved['retained_capture_files'], 48)
        self.assertEqual(saved['additional_archive_files'], 9)
        self.assertEqual(len(check.absent), 36)
        self.assertEqual(set(additions['recording_recovery']['cleanup_archives']), set(cleanup.RECOVERY_PINS))
        self.assertFalse(additions['recording_recovery']['native_invocations_repeated'])
        check.fence()

    @unittest.skipUnless(os.name == 'posix', 'Archived native alias paths use POSIX semantics')
    def test_deleted_captured_alias_uses_regular_archive_with_exact_original_metadata(self):
        source, archive = self.add_captured_deleted_alias()
        self.assertFalse(os.path.lexists(source))
        self.assertFalse(archive.is_symlink())
        additions, _ = self.validate()
        self.assertEqual(additions['cache_cleanup']['retained_capture_files'], 49)
        self.assertEqual(additions['cache_cleanup']['additional_archive_files'], 10)
        baseline_plan, baseline_preserved = deepcopy(self.plan), deepcopy(self.preserved)
        for field, value in (('source_symlink_target', 'java.other.log'),
                             ('resolved_source', str(source.parent / 'java.other.log')),
                             ('original_mode', 0o400)):
            self.plan, self.preserved = deepcopy(baseline_plan), deepcopy(baseline_preserved)
            self.plan['additional_native_evidence'][-1][field] = value
            self.preserved['files'][-1][field] = value
            self.seal()
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, 'alias escaped|exact regular archive'):
                self.validate()

    @unittest.skipUnless(os.name == 'posix', 'Archived native alias paths use POSIX semantics')
    def test_deleted_captured_alias_requires_its_own_archive_and_regular_copy(self):
        _, archive = self.add_captured_deleted_alias()
        # A second archived log with similar content does not substitute for this exact source.
        archive.unlink()
        self.preserved['files'].pop()
        self.plan['additional_native_evidence'].pop()
        self.seal()
        with self.assertRaisesRegex(ValueError, 'exact regular archive'):
            self.validate()

    def test_wrong_receipt_digest_is_rejected(self):
        for digest in ('f' * 64, 'missing', None):
            with self.subTest(digest=digest), self.assertRaises(ValueError):
                record.validate(digest, self.status)

    def test_rehashed_wrong_target_and_helper_dependencies_are_rejected(self):
        original_plan, original_receipt = deepcopy(self.plan), deepcopy(self.receipt)
        for mutation in ('target', 'helper', 'dependencies'):
            self.plan, self.receipt = deepcopy(original_plan), deepcopy(original_receipt)
            if mutation == 'target':
                self.plan['targets'][-1] = self.receipt['removed'][-1] = str(self.namespace / 'source')
            elif mutation == 'helper':
                self.plan['helper_sha256'] = 'f' * 64
            else:
                self.plan['dependencies']['record_normalizer_edits_v2.py'] = 'f' * 64
            self.seal()
            with self.subTest(mutation=mutation), self.assertRaisesRegex(ValueError, 'fixed cleanup'):
                self.validate()

    def test_missing_or_extra_removal_receipt_is_rejected(self):
        path = self.directory / 'removed-036.json'
        contents = path.read_bytes()
        path.unlink()
        with self.assertRaisesRegex(ValueError, 'Removal receipt set'):
            self.validate()
        write(path, contents)
        put(self.directory / 'removed-037.json', {'path': 'unregistered'})
        with self.assertRaisesRegex(ValueError, 'Removal receipt set'):
            self.validate()

    def test_recreated_directory_and_wrong_removal_record_are_rejected(self):
        target = cleanup.fixed_targets()[0]
        target.mkdir()
        with self.assertRaisesRegex(ValueError, 'recreated'):
            self.validate()
        target.rmdir()
        put(self.directory / 'removed-001.json', {'path': str(target), 'owner_directory_modes_repaired': True})
        with self.assertRaisesRegex(ValueError, 'removal proof'):
            self.validate()

    @unittest.skipUnless(os.name == 'posix', 'Dangling symlink creation needs POSIX')
    def test_dangling_symlink_is_not_accepted_as_removed(self):
        target = cleanup.fixed_targets()[0]
        target.symlink_to(target.parent / 'does-not-exist')
        with self.assertRaisesRegex(ValueError, 'recreated'):
            self.validate()

    def test_rehashed_allocation_or_free_space_lies_are_rejected(self):
        self.plan['allocated_total'] += 1
        self.seal()
        with self.assertRaisesRegex(ValueError, 'allocation/identity'):
            self.validate()
        self.plan['allocated_total'] -= 1
        self.receipt['free_bytes_change'] += 1
        self.seal()
        with self.assertRaisesRegex(ValueError, 'free-space arithmetic'):
            self.validate()

    def test_archive_bytes_or_claimed_mode_drift_is_rejected(self):
        row = self.preserved['files'][0]
        path = self.directory / row['archive_relative']
        original = path.read_bytes()
        path.write_bytes(b'changed archive')
        with self.assertRaisesRegex(ValueError, 'digest differs'):
            self.validate()
        path.write_bytes(original)
        row['archive_mode'] ^= 0o100
        self.seal()
        with self.assertRaisesRegex(ValueError, 'bytes or modes'):
            self.validate()

    def test_unindexed_archive_and_missing_recovery_copy_are_rejected(self):
        extra = self.directory / 'native-evidence/unindexed.log'
        write(extra, b'unindexed')
        with self.assertRaisesRegex(ValueError, 'archive membership'):
            self.validate()
        extra.unlink()
        self.preserved['files'].pop()
        self.plan['additional_native_evidence'].pop()
        self.seal()
        with self.assertRaisesRegex(ValueError, 'Recovery/native archive incomplete'):
            self.validate()

    def test_recovery_plan_mismatch_and_rehashed_exit_denial_are_rejected(self):
        original = deepcopy(self.plan['proofs']['recording_recovery'])
        self.plan['proofs']['recording_recovery']['original_pid'] += 1
        self.seal()
        with self.assertRaisesRegex(ValueError, 'recovery provenance'):
            self.validate()
        self.plan['proofs']['recording_recovery'] = original
        self.seal()
        path = self.evidence / 'recorder-recovery-v2/interruption.json'
        row = json.loads(path.read_bytes())
        row['pidfd_exit_observed'] = False
        put(path, row)
        cleanup.RECOVERY_PINS['interruption.json'] = cleanup.sha(path)
        with self.assertRaisesRegex(RuntimeError, 'interruption/status preservation'):
            self.validate()

    def test_captured_executable_or_retained_original_drift_is_rejected(self):
        case = cleanup.CASES[0]
        relative = 'baseline/executables/normalize_cmd'
        captured = self.evidence / (case + '-capture') / 'run' / relative
        original_bytes = captured.read_bytes()
        captured.write_bytes(b'wrong executable')
        with self.assertRaisesRegex(ValueError, 'digest differs'):
            self.validate()
        captured.write_bytes(original_bytes)
        write(self.namespace / case / relative, b'original changed')
        with self.assertRaisesRegex(ValueError, 'digest differs'):
            self.validate()

    def test_existing_capability_or_source_status_cannot_be_replaced(self):
        self.entry['qualification'] = 'M3_PASS'
        with self.assertRaisesRegex(RuntimeError, 'has not recorded'):
            self.validate()
        self.entry['qualification'] = 'M3_HOLD'
        self.entry['unexpected_replacement'] = True
        with self.assertRaisesRegex(ValueError, 'six-cell status differs'):
            self.validate()

    def test_evidence_fence_rejects_late_recreation_and_raw_byte_drift(self):
        _, check = self.validate()
        target = cleanup.fixed_targets()[0]
        target.mkdir()
        with self.assertRaisesRegex(ValueError, 'absent evidence appeared'):
            check.fence()
        target.rmdir()
        write(self.namespace / cleanup.CASES[0] / 'evidence.json', b'late edit')
        with self.assertRaisesRegex(ValueError, 'changed during recording'):
            check.fence()

    def test_merge_adds_only_two_fields_preserves_inputs_and_is_idempotent(self):
        additions, _ = self.validate()
        before = deepcopy(self.status)
        merged = record.merged_status(self.status, additions)
        self.assertEqual(self.status, before)
        self.assertEqual(record.merged_status(merged, additions), merged)
        self.assertEqual(record.without_cleanup(merged['post_checkpoint_prototypes'][cleanup.KEY]), self.entry)
        for name in additions:
            del merged['post_checkpoint_prototypes'][cleanup.KEY][name]
        self.assertEqual(merged, before)
        altered = deepcopy(additions)
        altered['cache_cleanup']['receipt_sha256'] = 'f' * 64
        already = record.merged_status(self.status, additions)
        with self.assertRaisesRegex(ValueError, 'recording differs'):
            record.merged_status(already, altered)
        with self.assertRaisesRegex(ValueError, 'Unexpected status additions'):
            record.merged_status(self.status, {**additions, 'milestones': 'PASS'})

    def test_main_defaults_read_only_and_explicit_record_preserves_other_status(self):
        before = self.status_path.read_bytes()
        self.assertFalse(self.invoke()['status_written'])
        self.assertEqual(self.status_path.read_bytes(), before)
        self.assertTrue(self.invoke('--record')['status_written'])
        saved = json.loads(self.status_path.read_bytes())
        entry = saved['post_checkpoint_prototypes'][cleanup.KEY]
        self.assertEqual(entry['cache_cleanup']['receipt_sha256'], self.receipt_sha)
        for name in ('cache_cleanup', 'recording_recovery'):
            del entry[name]
        self.assertEqual(saved, self.status)

    def test_main_status_compare_and_swap_preserves_concurrent_writer(self):
        fence = record.recording.Evidence.fence
        calls = 0
        concurrent = {**self.status, 'concurrent_writer': 'must survive'}

        def change_after_validation(check):
            nonlocal calls
            fence(check)
            calls += 1
            if calls == 2:
                put(self.status_path, concurrent)

        with mock.patch.object(record.recording.Evidence, 'fence', change_after_validation):
            with self.assertRaisesRegex(ValueError, 'Status changed during verification'):
                self.invoke('--record')
        self.assertEqual(json.loads(self.status_path.read_bytes()), concurrent)
        self.assertEqual(list(self.status_path.parent.glob('.SkyWalker-status-*.tmp')), [])


if __name__ == '__main__':
    unittest.main()
