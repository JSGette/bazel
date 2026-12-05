"""Pure diagnostic-parser checks; no Bazel, cache, filesystem fixture or workload access."""
import copy
import importlib.util
import json
from pathlib import Path
import sys
import unittest

sys.dont_write_bytecode = True
path = Path(__file__).with_name('capture_m3_289f7ffe_diagnostics_v1.py')
spec = importlib.util.spec_from_file_location('diagnostic_capture', path)
capture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(capture)


def record(sequence=1):
    return {'type': 'record', 'sequence': sequence, 'key_function': 'ACTION_EXECUTION',
            'key_class': 'OwnerKey', 'key_label': '//pkg:target', 'action_label': '//pkg:target',
            'configuration': 'abc', 'action_index': 0, 'mnemonic': 'TestAction',
            'value_class': 'NativeValue', 'rich_class': None, 'file_outputs': 1, 'tree_outputs': 0,
            'samples': [{'kind': 'file', 'artifact_class': 'Artifact', 'metadata_class': 'Metadata'}],
            'truncated': False}


def console(records, omitted=0):
    summary = {'type': 'summary', 'records': len(records), 'omitted': omitted, 'limit': 64}
    return '\n'.join('INFO: ' + capture.PREFIX + json.dumps(row, separators=(',', ':'))
                     for row in [*records, summary])


class ParserTest(unittest.TestCase):
    def test_seven_out_of_order_unique_sequences_are_valid(self):
        parsed = capture.parse_diagnostics(console([record(i) for i in [2, 1, 4, 3, 7, 5, 6]]))
        self.assertEqual(parsed['summary']['records'], 7)
        self.assertEqual(parsed['truncated_record_sequences'], [])

    def test_zero_records_is_valid_and_does_not_assume_seven(self):
        self.assertEqual(capture.parse_diagnostics(console([]))['summary']['records'], 0)

    def test_cap_and_omissions_are_accounted(self):
        parsed = capture.parse_diagnostics(console([record(i) for i in range(1, 65)], 37))
        self.assertEqual(parsed['summary']['records'] + parsed['summary']['omitted'], 101)

    def test_duplicate_sequence_rejected(self):
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([record(), record()]))

    def test_omission_before_cap_rejected(self):
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([record()], 1))

    def test_missing_summary_and_duplicate_json_fields_rejected(self):
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(capture.PREFIX + json.dumps(record()))
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([]).replace('"records":0', '"records":0,"records":0'))

    def test_sample_truncation_exactly_accounted(self):
        item = record()
        item['file_outputs'] = 9
        item['samples'] = [copy.deepcopy(item['samples'][0]) for _ in range(8)]
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))
        item['truncated'] = True
        parsed = capture.parse_diagnostics(console([item]))
        self.assertEqual(parsed['omitted_output_samples'], 1)
        self.assertEqual(parsed['truncated_record_sequences'], [1])

    def test_encoded_quota_includes_java_unicode_escapes(self):
        item = record()
        item['mnemonic'] = '\n' * 17
        self.assertEqual(capture.encoded_size(item['mnemonic']), 102)
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_summary_cannot_precede_records(self):
        lines = console([record()]).splitlines()
        with self.assertRaises(ValueError):
            capture.parse_diagnostics('\n'.join(reversed(lines)))


if __name__ == '__main__':
    unittest.main()
