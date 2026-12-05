"""Pure negative checks for the prelaunch recovery's scope and registration binding."""
from copy import deepcopy
from pathlib import Path
import json
import unittest
import record_wide_runfiles_paging_v2 as record


class RecoveryTest(unittest.TestCase):
    def test_actual_receipt_and_every_protected_field(self):
        root = Path(__file__).resolve().parent / 'results/skywalker-m3-wide-three/c2dd9018-runfiles-paging-v1'
        receipt = json.loads((root / 'prelaunch-mount-recovery.json').read_text())
        registration = json.loads((root / 'frozen/registration.json').read_text())
        command = json.loads((root / 'frozen/candidate_action_paging_zero-prepared.json').read_text())['commands'][0]
        bundle = record.prep.sha(root / 'frozen/bundle-sha256.json')
        record.validate_recovery(receipt, bundle, registration, command)
        changes = {'status': 'PASS', 'bundle_sha256': 'bad', 'namespace': '/different',
                   'source_inventory_sha256': 'bad', 'source_snapshot_reverified': False,
                   'namespace_still_absent': False, 'resource_admission_still_absent': False,
                   'registered_result_still_absent': False, 'frozen_bundle_unchanged': False,
                   'native_workload_started_on_failed_attempt': True,
                   'performance_claim': True, 'qualification': 'M3_PASS'}
        for key, value in changes.items():
            mutated = deepcopy(receipt)
            mutated[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                record.validate_recovery(mutated, bundle, registration, command)


if __name__ == '__main__':
    unittest.main()
