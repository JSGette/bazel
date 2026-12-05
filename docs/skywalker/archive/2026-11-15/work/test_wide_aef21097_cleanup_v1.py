"""Pure path/alias/receipt-write mutations in temporary roots; no real cleanup or status."""
from copy import deepcopy
import io
import json
import os
from pathlib import Path
import stat
import tempfile
import unittest
from unittest import mock

import cleanup_wide_aef21097_survey_v1 as cleanup
import record_wide_aef21097_cleanup_v1 as record


class ArchiveTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve() / 'candidate_action_paging_zero'
        (self.root / 'base/server').mkdir(parents=True)
        self.patcher = mock.patch.object(cleanup, 'ROOT', self.root)
        self.patcher.start()
        self.addCleanup(self.patcher.stop)

    def test_fixed_allowlist_excludes_raw_evidence_and_every_other_cohort(self):
        self.assertEqual(cleanup.CHILDREN, ('base', 'user', 'repo-cache', 'repo-contents', 'disk-cache', 'tmp'))
        original = Path('/home/jgett/skywalker-m3-wide-20261114/aef21097-survey-v1/candidate_action_paging_zero')
        targets = [original / name for name in cleanup.CHILDREN]
        self.assertEqual(len(set(targets)), 6)
        for name in ('result.json', 'manifest.json', 'execution.json', 'shutdown', 'wide-three-behavior'):
            self.assertFalse(any((original / name).is_relative_to(path) for path in targets))
        self.assertFalse(any(cleanup.EVIDENCE == path or cleanup.EVIDENCE.is_relative_to(path) for path in targets))
        self.assertNotIn('normalizer', str(cleanup.NAMESPACE))

    def test_regular_diagnostic_records_exact_bytes_mode_and_identity(self):
        path = self.root / 'base/server/jvm.out'
        path.write_bytes(b'original native log')
        row = cleanup.diagnostic_metadata(path)
        self.assertEqual(row['bytes'], path.stat().st_size)
        self.assertEqual(row['sha256'], cleanup.sha(path))
        self.assertEqual(row['original_mode'], stat.S_IMODE(path.stat().st_mode))
        self.assertIsNone(row['source_symlink_target'])
        self.assertEqual(row['resolved_source'], str(path))
        record.archive_metadata({**row, 'archive_mode': row['original_mode']})

    @unittest.skipUnless(os.name == 'posix', 'POSIX symlink fixture')
    def test_known_java_alias_records_link_but_archive_can_be_regular_copy(self):
        alias = self.root / 'base/java.log'
        target = alias.parent / cleanup.KNOWN_ALIASES['base/java.log']
        target.write_bytes(b'native java log')
        alias.symlink_to(target.name)
        row = cleanup.diagnostic_metadata(alias)
        self.assertEqual(row['source_symlink_target'], target.name)
        self.assertEqual(row['resolved_source'], str(target))
        copied = self.root.parent / 'archived-java.log'
        with alias.open('rb') as source, copied.open('xb') as output:
            output.write(source.read())
        self.assertFalse(copied.is_symlink())
        self.assertEqual(cleanup.sha(copied), row['sha256'])
        record.archive_metadata({**row, 'archive_mode': stat.S_IMODE(copied.stat().st_mode)})

    @unittest.skipUnless(os.name == 'posix', 'POSIX symlink fixture')
    def test_unpinned_alias_and_known_alias_redirection_are_rejected(self):
        target = self.root / 'base/server/jvm.out'
        target.write_bytes(b'native')
        alias = self.root / 'base/other.log'
        alias.symlink_to('server/jvm.out')
        with self.assertRaisesRegex(RuntimeError, 'alias'):
            cleanup.diagnostic_metadata(alias)
        known = self.root / 'base/java.log'
        known.symlink_to('server/jvm.out')
        with self.assertRaisesRegex(RuntimeError, 'alias'):
            cleanup.diagnostic_metadata(known)

    @unittest.skipUnless(os.name == 'posix', 'POSIX symlink fixture')
    def test_known_alias_cannot_escape_through_second_link(self):
        external = self.root.parent / 'not-owned.log'
        external.write_bytes(b'outside')
        target = self.root / 'base' / cleanup.KNOWN_ALIASES['base/java.log']
        target.symlink_to(external)
        alias = self.root / 'base/java.log'
        alias.symlink_to(target.name)
        with self.assertRaisesRegex(RuntimeError, 'escaped'):
            cleanup.diagnostic_metadata(alias)

    def test_receipt_alias_metadata_is_exact_and_does_not_open_deleted_source(self):
        relative = 'base/java.log'
        source = self.root / relative
        target = cleanup.KNOWN_ALIASES[relative]
        row = {'relative': relative, 'source': str(source), 'source_symlink_target': target,
               'resolved_source': str(source.parent / target), 'original_mode': 0o644, 'archive_mode': 0o600}
        self.assertFalse(source.exists())
        with mock.patch.object(Path, 'resolve', side_effect=AssertionError('deleted source must not resolve')):
            record.archive_metadata(row)
            for field, value in (('source_symlink_target', 'other.log'),
                                 ('resolved_source', str(self.root.parent / 'outside')),
                                 ('source', str(self.root.parent / 'outside')),
                                 ('relative', '../base/java.log'), ('original_mode', True)):
                with self.subTest(field=field), self.assertRaises(ValueError):
                    record.archive_metadata({**row, field: value})

    def test_evidence_membership_rejects_unindexed_and_changed_bytes(self):
        directory = self.root / 'retained'
        directory.mkdir()
        path = directory / 'proof.json'
        path.write_bytes(b'original')
        pins = {path.name: cleanup.sha(path)}
        cleanup.verify_members(directory, pins)
        path.write_bytes(b'changed')
        with self.assertRaisesRegex(RuntimeError, 'member changed'):
            cleanup.verify_members(directory, pins)
        path.write_bytes(b'original')
        (directory / 'extra').write_bytes(b'unindexed')
        with self.assertRaisesRegex(RuntimeError, 'membership'):
            cleanup.verify_members(directory, pins)

    def test_mount_guard_rejects_target_and_descendant_but_not_parent(self):
        target = Path('/owned/cache space')
        for location in ('/owned/cache\\040space', '/owned/cache\\040space/nested'):
            with mock.patch.object(Path, 'read_text', return_value='1 0 0:1 / ' + location + ' rw - bind x rw\n'):
                with self.assertRaisesRegex(RuntimeError, 'Mounted'):
                    cleanup.reject_mounts((target,))
        with mock.patch.object(Path, 'read_text', return_value='1 0 0:1 / /owned rw - ext4 x rw\n'):
            cleanup.reject_mounts((target,))


class StatusTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.status_path = self.root / 'status.json'
        self.original = {'status': 'COMPLETE_SCOPED_RUNFILES_CENSUS_PASS', 'qualification': 'M3_HOLD',
                         'runfiles_shape_survey': {'summary': {'complete': 23}}, 'performance_claim': False}
        self.status = {'milestones': {'M0': 'INCOMPLETE', 'M3': 'INCOMPLETE'}, 'source': 'newer-source',
                       'packaged_binary': 'untouched', 'latest_evidence': {'unrelated': 'old'},
                       'post_checkpoint_prototypes': {'other': {'status': 'old'},
                           'wide_runfiles_shape_survey_attempts': {record.NAME: self.original}}}
        self.status_path.write_text(json.dumps(self.status))
        self.addition = {'status': 'COMPLETE', 'receipt_sha256': 'a' * 64, 'removed': ['six fixture roots']}
        self.patches = [mock.patch.object(cleanup, 'STATUS_ENTRY_SHA', record.canonical_sha(self.original)),
                        mock.patch.object(record.proof, 'STATUS', self.status_path)]
        for patcher in self.patches:
            patcher.start()
            self.addCleanup(patcher.stop)

    def invoke(self, *args, check=None):
        check = check or mock.Mock()
        with mock.patch.object(record.sys, 'platform', 'linux'), mock.patch.object(
                record.sys, 'argv', ['recorder', '--receipt-sha256', 'a' * 64, *args]), \
                mock.patch.object(record, 'validate', return_value=(self.addition, check)), \
                mock.patch('sys.stdout', new_callable=io.StringIO) as output:
            record.main()
        return json.loads(output.getvalue())

    def test_merge_changes_only_exact_entry_field_and_preserves_inputs(self):
        before = deepcopy(self.status)
        merged = record.merged_status(self.status, self.addition)
        self.assertEqual(self.status, before)
        self.assertEqual(record.merged_status(merged, self.addition), merged)
        del merged['post_checkpoint_prototypes']['wide_runfiles_shape_survey_attempts'][record.NAME]['cache_cleanup']
        self.assertEqual(merged, before)
        self.original['qualification'] = 'M3_PASS'
        with self.assertRaisesRegex(ValueError, 'census entry changed'):
            record.merged_status(self.status, self.addition)

    def test_conflicting_existing_receipt_is_rejected(self):
        already = record.merged_status(self.status, self.addition)
        with self.assertRaisesRegex(ValueError, 'receipt differs'):
            record.merged_status(already, {**self.addition, 'receipt_sha256': 'b' * 64})

    def test_main_default_read_only_and_explicit_record_only_touches_temporary_status(self):
        before = self.status_path.read_bytes()
        self.assertFalse(self.invoke()['status_written'])
        self.assertEqual(self.status_path.read_bytes(), before)
        self.assertTrue(self.invoke('--record')['status_written'])
        self.assertEqual(json.loads(self.status_path.read_bytes()), record.merged_status(self.status, self.addition))

    def test_main_cas_rejects_concurrent_writer_and_removes_temporary(self):
        concurrent = {**self.status, 'concurrent': 'preserve me'}
        check = mock.Mock()
        check.fence.side_effect = lambda: self.status_path.write_text(json.dumps(concurrent))
        with self.assertRaisesRegex(ValueError, 'Status changed'):
            self.invoke('--record', check=check)
        self.assertEqual(json.loads(self.status_path.read_bytes()), concurrent)
        self.assertEqual(list(self.root.glob('.SkyWalker-status-*.tmp')), [])

    def test_main_failed_evidence_fence_preserves_status(self):
        before = self.status_path.read_bytes()
        check = mock.Mock()
        check.fence.side_effect = ValueError('evidence drift')
        with self.assertRaisesRegex(ValueError, 'evidence drift'):
            self.invoke('--record', check=check)
        self.assertEqual(self.status_path.read_bytes(), before)
        self.assertEqual(list(self.root.glob('.SkyWalker-status-*.tmp')), [])

    def test_explicit_receipt_digest_required_before_any_filesystem_reads(self):
        with mock.patch.object(record.retained.Evidence, 'pin', side_effect=AssertionError('unexpected read')):
            for digest in (None, 'short', 'A' * 64):
                with self.subTest(digest=digest), self.assertRaisesRegex(ValueError, 'receipt SHA'):
                    record.validate(digest, self.status)


if __name__ == '__main__':
    unittest.main()
