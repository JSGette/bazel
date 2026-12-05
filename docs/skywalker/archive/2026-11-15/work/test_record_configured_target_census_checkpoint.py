from copy import deepcopy
import unittest
import record_configured_target_census_checkpoint as record


class CheckpointTest(unittest.TestCase):
    def test_required_native_assertions_cannot_be_missing_or_skipped(self):
        record.validate_required(record.REQUIRED, set())
        for identity in record.REQUIRED:
            with self.subTest(identity=identity), self.assertRaises(ValueError):
                record.validate_required(record.REQUIRED - {identity}, set())
            with self.assertRaises(ValueError):
                record.validate_required(record.REQUIRED, {identity})

    def test_status_preserves_all_other_evidence_and_gates(self):
        status = {'latest_source_revision': record.BASE_REVISION,
                  'post_checkpoint_prototypes': {'action_pager_executor_admission': {
                      'source_revision': record.BASE_REVISION}, 'wide_failure': {'status': 'FAILED'}},
                  'latest_evidence': {}, 'validation_totals': {}, 'milestones': {'M3': 'HOLD'},
                  'revision': 'packaged', 'latest_validation_binary': {'revision': 'prior'}}
        entry = {'source_revision': 'new', 'snapshot': 'paging229', 'native_passed_cases': 6076,
                 'native_skipped_cases': 32, 'native_unique_cases': 6108,
                 'provenance': {'commit': 'new-proof'}, 'native_runs': [{'summary': 'new-summary'}]}
        before = deepcopy(status)
        updated = record.amended(status, entry)
        self.assertEqual(status, before)
        for name in ('milestones', 'revision', 'latest_validation_binary'):
            self.assertEqual(updated[name], before[name])
        for name, value in before['post_checkpoint_prototypes'].items():
            self.assertEqual(updated['post_checkpoint_prototypes'][name], value)
        self.assertEqual(record.amended(updated, entry), updated)
        for mutate in ('source', 'prior', 'existing'):
            changed = deepcopy(before)
            if mutate == 'source':
                changed['latest_source_revision'] = 'other'
            elif mutate == 'prior':
                changed['post_checkpoint_prototypes']['action_pager_executor_admission']['source_revision'] = 'wrong'
            else:
                changed['post_checkpoint_prototypes'][record.ENTRY] = {'different': True}
            with self.subTest(mutate=mutate), self.assertRaises(ValueError):
                record.amended(changed, entry)


if __name__ == '__main__':
    unittest.main()
