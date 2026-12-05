"""Pure checkpoint acceptance mutations; no recorder main or status writes."""
from copy import deepcopy
import json
from pathlib import Path
import tempfile
import unittest

import record_command_disk_action_checkpoint as record


class RequiredAssertionsTest(unittest.TestCase):
    def test_all_required_methods_and_parameter_variants_must_execute(self):
        cases = set(record.REQUIRED_EXECUTED)
        record.validate_required_execution(cases, set())
        for case in cases:
            with self.subTest(case=case), self.assertRaisesRegex(ValueError, 'did not execute'):
                record.validate_required_execution(cases, {case})
            with self.subTest(missing=case), self.assertRaisesRegex(ValueError, 'did not execute'):
                record.validate_required_execution(cases - {case}, set())

    def test_unrelated_passes_do_not_replace_critical_assertions(self):
        with self.assertRaises(ValueError):
            record.validate_required_execution({('other.Class', 'passingTest')}, set())


class PreservedCaptureTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / 'preserved'
        self.target = self.root / 'lib/fixture/Test'
        self.target.mkdir(parents=True)
        self.xml = self.target / 'test.xml'
        self.xml.write_text('<testsuite><testcase classname="fixture.Test" name="failed">'
                            '<failure>first</failure><error>teardown</error></testcase>'
                            '<testcase classname="fixture.Test" name="passed"/></testsuite>')
        (self.target / 'test.log').write_text('preserved native failure')
        self.summary = {'snapshot': self.root.name,
            'output_base': record.proof.VALIDATION_STATE + '/output-base', 'targets': [{
                'target': 'lib/fixture/Test', 'status': 'FAIL', 'testcases': 2,
                'failed_testcases': 1, 'failure_elements': 2, 'files': {}}]}
        self.expected = {'lib/fixture/Test': (2, 1, 2)}
        self.failures = {('fixture.Test', 'failed'): 2}
        self.reseal()

    def reseal(self):
        row = self.summary['targets'][0]
        row['files'] = {path.name: record.proof.digest(path) for path in self.target.iterdir() if path.is_file()}
        path = self.root / 'summary.json'
        path.write_text(json.dumps(self.summary))
        self.sha = record.proof.digest(path)

    def verify(self):
        record.validate_preserved_capture(self.root, self.sha, self.expected, self.failures)

    def test_valid_failed_case_keeps_two_error_elements_distinct(self):
        self.verify()

    def test_changed_member_or_unindexed_file_is_rejected(self):
        (self.target / 'test.log').write_text('changed failure')
        with self.assertRaisesRegex(ValueError, 'member changed'):
            self.verify()
        self.reseal()
        (self.target / 'extra.xml').write_text('<testsuite/>')
        with self.assertRaisesRegex(ValueError, 'membership'):
            self.verify()

    def test_resealed_summary_cannot_invent_test_or_failure_counts(self):
        self.summary['targets'][0]['failed_testcases'] = 0
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'counts/status'):
            self.verify()

    def test_resealed_xml_cannot_swap_failed_identity_or_drop_teardown_error(self):
        original = self.xml.read_text()
        self.xml.write_text(original.replace('name="failed"', 'name="other"'))
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'failed assertions'):
            self.verify()
        self.xml.write_text(original.replace('<error>teardown</error>', ''))
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'counts/status'):
            self.verify()

    def test_empty_store_target_set_cannot_vacuously_pass(self):
        self.summary['targets'] = []
        path = self.root / 'summary.json'
        path.write_text(json.dumps(self.summary))
        self.sha = record.proof.digest(path)
        with self.assertRaisesRegex(ValueError, 'target set'):
            self.verify()

    def test_resealed_skip_cannot_replace_native_execution(self):
        self.xml.write_text(self.xml.read_text().replace('name="passed"/>', 'name="passed"><skipped/></testcase>'))
        self.reseal()
        with self.assertRaisesRegex(ValueError, 'skipped'):
            self.verify()


if __name__ == '__main__':
    unittest.main()
