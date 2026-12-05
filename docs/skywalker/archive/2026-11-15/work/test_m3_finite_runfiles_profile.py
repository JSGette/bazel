"""Check the finite native cgo profile without running or preparing any build."""
import copy
import json
from pathlib import Path
import unittest

import prepare_m3_runfiles_diagnostics_v2 as prepare
import capture_m3_runfiles_diagnostics_v2 as capture


class FiniteProfileTest(unittest.TestCase):
    def setUp(self):
        self.original = json.loads((Path(__file__).resolve().parent /
            'results/skywalker-m3-tests/f862b1ba-v3/candidate_action_paging_zero.json').read_text())
        self.manifest = prepare.enable_finite_profile(self.original)
        self.protocol = {'finite_runfiles_profile': {
            'enabled': True, 'flags': list(prepare.FINITE_FLAGS), 'expected_retained_pages': 2,
            'maximum_pages': 16, 'maximum_partitions': 256, 'authority_bytes': 2 << 20,
            'root_budget_bytes': 192 << 20}}
        self.console = ('INFO: SkyWalker finite runfiles identity snapshot: '
                        'Snapshot[pages=2, livePartitions=35, attempts=0, budgetBytes=65536, closed=false]\n')
        self.counters = {'failures': 0, 'writeFailures': 0, 'readFailures': 0,
            'deserializations': 3, 'evictions': 5, 'encodedResidentTargetBytes': 0,
            'synchronousColdReads': 50, 'unsupportedValues': 0, 'pendingSerializationHandles': 0,
            'pendingCleanupKeys': 0, 'peakBufferBytes': (130 << 20) + 16384}

    def assess(self):
        return capture.finite_runfiles_profile(self.console, self.manifest, self.protocol, self.counters)

    def test_valid_finite_profile_keeps_broader_claims_open(self):
        result = self.assess()
        self.assertEqual(result['status'], 'FINITE_RUNFILES_ACTION_VALUES_PASS')
        self.assertFalse(result['whole_heap_claim'])
        self.assertFalse(result['M3_complete'])

    def test_profile_changes_only_two_registered_build_flags(self):
        restored = copy.deepcopy(self.manifest)
        argv = restored['commands'][0]['argv']
        at = argv.index('--')
        self.assertEqual(argv[at - 2:at], list(prepare.FINITE_FLAGS))
        self.assertEqual(argv[at + 1:], self.original['commands'][0]['argv'][
            self.original['commands'][0]['argv'].index('--') + 1:])
        del argv[at - 2:at]
        del restored['additional_flags'][-2:]
        self.assertEqual(restored, self.original)
        self.assertEqual(self.manifest['commands'][0]['shutdown_argv'],
                         self.original['commands'][0]['shutdown_argv'])

    def test_already_configured_profile_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'already configured'):
            prepare.enable_finite_profile(self.manifest)

    def test_flags_cannot_be_target_labels(self):
        broken = copy.deepcopy(self.original)
        broken['commands'][0]['argv'].extend(prepare.FINITE_FLAGS)
        broken['additional_flags'].extend(prepare.FINITE_FLAGS)
        with self.assertRaisesRegex(ValueError, 'finite profile command differs'):
            capture.finite_runfiles_profile(self.console, broken, self.protocol, self.counters)

    def test_missing_or_duplicate_separator_is_rejected_before_preparation(self):
        for duplicate in (False, True):
            broken = copy.deepcopy(self.original)
            argv = broken['commands'][0]['argv']
            if duplicate:
                argv.append('--')
            else:
                argv.remove('--')
            with self.subTest(duplicate=duplicate), self.assertRaisesRegex(ValueError, 'separator'):
                prepare.enable_finite_profile(broken)

    def test_registration_cannot_skip_activation_or_enlarge_limits(self):
        for field, value in [('enabled', False), ('expected_retained_pages', 1),
                             ('maximum_pages', 32), ('authority_bytes', 4 << 20)]:
            with self.subTest(field=field):
                previous = self.protocol['finite_runfiles_profile'][field]
                self.protocol['finite_runfiles_profile'][field] = value
                with self.assertRaises(ValueError):
                    self.assess()
                self.protocol['finite_runfiles_profile'][field] = previous

    def test_missing_or_repeated_activation_evidence_is_rejected(self):
        for console in ('', self.console * 2):
            with self.subTest(console=console), self.assertRaisesRegex(ValueError, 'missing or repeated'):
                capture.finite_runfiles_profile(console, self.manifest, self.protocol, self.counters)

    def test_unfinished_and_unaccounted_work_is_rejected(self):
        for field, value in [('unsupportedValues', 1), ('pendingSerializationHandles', 1),
                             ('pendingCleanupKeys', 1), ('peakBufferBytes', (192 << 20) + 1),
                             ('peakBufferBytes', 8 << 20), ('peakBufferBytes', (130 << 20) + 16383)]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                capture.finite_runfiles_profile(self.console, self.manifest, self.protocol,
                                                self.counters | {field: value})

    def test_native_ownership_and_work_limits_cannot_change(self):
        for before, after in [('pages=2', 'pages=1'), ('attempts=0', 'attempts=1'),
                              ('livePartitions=35', 'livePartitions=257'),
                              ('budgetBytes=65536', 'budgetBytes=2097153'), ('closed=false', 'closed=true')]:
            with self.subTest(field=before), self.assertRaises(ValueError):
                capture.finite_runfiles_profile(self.console.replace(before, after),
                                                self.manifest, self.protocol, self.counters)

    def test_command_cannot_override_the_registered_budget(self):
        self.manifest['commands'][0]['argv'].insert(-2, '--experimental_skywalker_paging_budget_bytes=402653184')
        with self.assertRaisesRegex(ValueError, 'conflicting'):
            self.assess()


if __name__ == '__main__':
    unittest.main()
