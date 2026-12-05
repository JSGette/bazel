"""Reject incomplete, forged and out-of-order finite native campaign evidence."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from capture_m2_native_campaign import HEADER, allowed_output, assess_junit, assess_rows


def encode(value):
    return (json.dumps(value, separators=(',', ':')) + '\n').encode()


def row(seed):
    return {'seed': seed, 'evaluations': 2, 'keeps_edges': seed % 2 == 0,
            'workers': 1 + ((seed >> 2) & 1), 'rewinds': int(seed % 4 == 0),
            'receipts': 9, 'cursor_drops': 1, 'hydration_scope': 'gated-readiness',
            'hydrations': 1, 'active_scopes': 0, 'active_leases': 0, 'nodes': 28,
            'shape_sha256': hashlib.sha256(str(seed).encode()).hexdigest()}


class CaptureTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / 'campaign.jsonl'

    def assess(self, *records):
        self.path.write_bytes(b''.join(encode(record) for record in records))
        return assess_rows(self.path)

    def complete(self):
        rows = b''.join(encode(row(seed)) for seed in range(10000))
        footer = {'status': 'FINITE_NATIVE_CAMPAIGN_PASS', 'completed_cases': 10000,
                  'completed_evaluations': 20000, 'seed_rows_sha256': hashlib.sha256(rows).hexdigest(),
                  'M2_complete': False, 'performance_claim': False}
        self.path.write_bytes(encode(HEADER) + rows + encode(footer))
        return footer

    def test_full_fixed_campaign_replays(self):
        self.complete()
        result = assess_rows(self.path)
        self.assertEqual(('PASS', 10000, 20000, 5000, 2500), tuple(result[name] for name in
                         ('status', 'completed_cases', 'completed_evaluations', 'edgeless_cases', 'rewind_cases')))
        self.assertFalse(result['M2_complete'])

    def test_failed_seed_prefix_remains_incomplete(self):
        result = self.assess(HEADER, row(0))
        self.assertEqual(('INCOMPLETE', 1), (result['status'], result['completed_cases']))

    def test_short_campaign_cannot_forge_pass(self):
        with self.assertRaisesRegex(ValueError, 'incomplete fixed campaign'):
            self.assess(HEADER, row(0), {'status': 'FINITE_NATIVE_CAMPAIGN_PASS'})

    def test_duplicate_or_skipped_seed_rejected(self):
        for seed in (0, 2):
            with self.subTest(seed=seed), self.assertRaisesRegex(ValueError, 'mismatched seed'):
                self.assess(HEADER, row(0), row(seed))

    def test_resource_and_lifetime_oracle_rejected(self):
        for field, value in [('nodes', 49), ('active_leases', 1), ('active_scopes', 1),
                             ('rewinds', 0), ('receipts', 8), ('workers', 3), ('evaluations', True)]:
            changed = row(0)
            changed[field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.assess(HEADER, changed)

    def test_header_bounds_cannot_change(self):
        changed = dict(HEADER, expected_cases=9999)
        with self.assertRaisesRegex(ValueError, 'header mismatch'):
            self.assess(changed, row(0))

    def test_digest_tampering_rejected(self):
        self.complete()
        data = self.path.read_bytes().replace(row(0)['shape_sha256'].encode(), b'a' * 64, 1)
        self.path.write_bytes(data)
        with self.assertRaisesRegex(ValueError, 'footer mismatch'):
            assess_rows(self.path)

    def test_footer_cannot_hide_extra_rows(self):
        self.complete()
        with self.path.open('ab') as stream:
            stream.write(encode(row(0)))
        with self.assertRaisesRegex(ValueError, 'data after campaign footer'):
            assess_rows(self.path)

    def test_duplicate_fields_and_incomplete_framing_rejected(self):
        self.path.write_bytes(encode(HEADER) + b'{"seed":0,"seed":1}\n')
        with self.assertRaisesRegex(ValueError, 'duplicate JSON field'):
            assess_rows(self.path)
        self.path.write_bytes(encode(HEADER) + encode(row(0)).rstrip(b'\n'))
        with self.assertRaisesRegex(ValueError, 'row framing'):
            assess_rows(self.path)

    def test_archive_names_and_sizes_are_bounded(self):
        allowed_output('native-invocation-campaign.jsonl', 100)
        allowed_output('failed-seed-1-request-0.receipts', 4096)
        for name, size in [('../escape', 1), ('/escape', 1), ('nested/record', 1),
                           ('failed-seed-1-request-0.receipts', 4097),
                           ('native-invocation-campaign.jsonl', 12 * 1024 * 1024)]:
            with self.subTest(name=name, size=size), self.assertRaises(ValueError):
                allowed_output(name, size)

    def test_previous_junit_cannot_validate_a_compile_failure(self):
        self.path.write_text('<testsuites><testsuite name="com.google.devtools.build.skyframe.'
                             'InvocationDependencyCampaignTest" timestamp="2026-11-15T00:00:00Z">'
                             '<testcase name="tenThousandSeededNativeGraphAndRequestOrders" />'
                             '</testsuite></testsuites>')
        timestamp = 1794700800 * 1_000_000_000
        self.assertTrue(assess_junit(self.path, {'started_unix_ns': timestamp - 1_000_000_000,
                                               'finished_unix_ns': timestamp + 1_000_000_000}))
        with self.assertRaisesRegex(ValueError, 'stale JUnit evidence'):
            assess_junit(self.path, {'started_unix_ns': timestamp + 2_000_000_000,
                                    'finished_unix_ns': timestamp + 3_000_000_000})


if __name__ == '__main__':
    unittest.main()
