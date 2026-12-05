"""Pure status/acceptance checks, without native jobs or real status mutation."""
from copy import deepcopy
import unittest
import record_executor_admission_checkpoint as record


def fixture():
    return {'latest_source_revision': record.BASE_REVISION, 'source_state': 'prior',
            'post_checkpoint_prototypes': {
                'runfiles_admission_profiles': {'source_revision': record.BASE_REVISION},
                'wide_runfiles_paging_attempts': {record.WIDE: {
                    'capture_sha256': record.WIDE_CAPTURE_SHA,
                    'status': 'WIDE_RUNFILES_PAGING_CAPABILITY_FAILED'}}},
            'latest_evidence': {'other': 'unchanged'}, 'validation_totals': {'old': 5},
            'milestones': {'M0': 'HOLD', 'M3': 'HOLD'}, 'revision': 'packaged',
            'latest_validation_binary': {'revision': 'prior-binary'}, 'deliverable_artifacts': {}}


def entry():
    return {'source_revision': 'new-source', 'snapshot': 'paging228',
            'native_passed_cases': 6066, 'native_skipped_cases': 32, 'native_unique_cases': 6098,
            'provenance': {'commit': 'new-proof'}, 'native_runs': [{'summary': 'new-summary'}]}


class CheckpointTest(unittest.TestCase):
    def test_required_assertions_cannot_be_missing_or_skipped(self):
        record.validate_required(record.REQUIRED, set())
        for identity in record.REQUIRED:
            with self.subTest(identity=identity), self.assertRaises(ValueError):
                record.validate_required(record.REQUIRED - {identity}, set())
            with self.assertRaises(ValueError):
                record.validate_required(record.REQUIRED, {identity})

    def test_amendment_preserves_prior_failure_milestones_binary_and_deliverables(self):
        status = fixture()
        before = deepcopy(status)
        result = record.amended(status, entry())
        self.assertEqual(status, before)
        for key in ('revision', 'milestones', 'latest_validation_binary', 'deliverable_artifacts'):
            self.assertEqual(result[key], before[key])
        for key, value in before['post_checkpoint_prototypes'].items():
            self.assertEqual(result['post_checkpoint_prototypes'][key], value)
        self.assertEqual(result['latest_source_revision'], 'new-source')
        self.assertEqual(record.amended(result, entry()), result)

    def test_newer_source_or_missing_failure_cannot_be_overwritten(self):
        for change in ('source', 'prior', 'failure', 'existing'):
            status = fixture()
            if change == 'source':
                status['latest_source_revision'] = 'another-source'
            elif change == 'prior':
                status['post_checkpoint_prototypes']['runfiles_admission_profiles']['source_revision'] = 'wrong'
            elif change == 'failure':
                status['post_checkpoint_prototypes']['wide_runfiles_paging_attempts'][record.WIDE]['status'] = 'PASS'
            else:
                status['post_checkpoint_prototypes'][record.ENTRY] = {'changed': True}
            with self.subTest(change=change), self.assertRaises(ValueError):
                record.amended(status, entry())


if __name__ == '__main__':
    unittest.main()
