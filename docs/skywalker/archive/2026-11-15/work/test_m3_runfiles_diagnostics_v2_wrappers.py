"""Pure wrapper checks; never prepare evidence, launch a workload, or capture a run."""
import ast
import copy
import importlib.util
import json
from pathlib import Path
import sys
import unittest

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parent


def module(name):
    spec = importlib.util.spec_from_file_location(name, ROOT / (name + '.py'))
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


PREPARE = module('prepare_m3_runfiles_diagnostics_v2')
CAPTURE = module('capture_m3_runfiles_diagnostics_v2')


class WrappersTest(unittest.TestCase):
    def counters(self):
        return {'failures': 0, 'writeFailures': 0, 'readFailures': 0,
                'deserializations': 3, 'evictions': 5,
                'encodedResidentTargetBytes': 0, 'synchronousColdReads': 50}

    def test_valid_zero_target_telemetry(self):
        CAPTURE.validate_pager_counters(self.counters())

    def test_negative_or_noninteger_counter_rejects_even_if_not_a_gate_field(self):
        for value in (-1, True, 0.5, '0', None, 2**63):
            with self.subTest(value=value):
                counters = self.counters() | {'newCounter': value}
                with self.assertRaises(ValueError):
                    CAPTURE.validate_pager_counters(counters)

    def test_all_failure_families_are_zero_including_future_counters(self):
        for key in ('failures', 'writeFailures', 'readFailures', 'newCodecFailures'):
            with self.subTest(key=key):
                with self.assertRaises(ValueError):
                    CAPTURE.validate_pager_counters(self.counters() | {key: 1})
        CAPTURE.validate_pager_counters(self.counters() | {'newCodecFailures': 0})

    def test_missing_failure_total_rejects(self):
        counters = self.counters()
        del counters['failures']
        with self.assertRaises(ValueError):
            CAPTURE.validate_pager_counters(counters)

    def test_eviction_and_hydration_must_both_be_positive(self):
        for key in ('deserializations', 'evictions'):
            with self.subTest(key=key):
                with self.assertRaises(ValueError):
                    CAPTURE.validate_pager_counters(self.counters() | {key: 0})
                counters = self.counters()
                del counters[key]
                with self.assertRaises(ValueError):
                    CAPTURE.validate_pager_counters(counters)

    def test_resident_target_must_be_explicitly_zero(self):
        with self.assertRaises(ValueError):
            CAPTURE.validate_pager_counters(self.counters() | {'encodedResidentTargetBytes': 1})
        counters = self.counters()
        del counters['encodedResidentTargetBytes']
        with self.assertRaises(ValueError):
            CAPTURE.validate_pager_counters(counters)

    def test_v3_command_round_trip_preserves_all_resources_and_oracle_configuration(self):
        path = ROOT / 'results/skywalker-m3-tests/f862b1ba-v3/candidate_action_paging_zero.json'
        original = json.loads(path.read_text())
        old = original['commands'][0]
        new_binary = '/new-binary/skywalker'
        new_namespace = '/fresh-never-created-diagnostic-root'
        rewritten = PREPARE.replace_strings(copy.deepcopy(old), [
            (original['binary'], new_binary), (PREPARE.OLD_NAMESPACE, new_namespace)])
        restored = PREPARE.replace_strings(rewritten, [
            (new_binary, original['binary']), (new_namespace, PREPARE.OLD_NAMESPACE)])
        self.assertEqual(restored, old)
        self.assertEqual(rewritten['cwd'], old['cwd'])
        self.assertEqual(rewritten['inventory_sha256'], old['inventory_sha256'])
        self.assertEqual(len(rewritten['argv']), len(old['argv']))

    def test_retained_capture_oracles_are_structurally_identical(self):
        def functions(name):
            tree = ast.parse((ROOT / name).read_text())
            return {node.name: ast.dump(node, include_attributes=False)
                    for node in ast.walk(tree) if isinstance(node, ast.FunctionDef)}
        old = functions('capture_m3_289f7ffe_diagnostics_v1.py')
        new = functions('capture_m3_runfiles_diagnostics_v2.py')
        for name in ('request_trace', 'preserve', 'preserve_tests', 'lifecycle',
                     'output_comparison', 'check'):
            with self.subTest(name=name):
                self.assertEqual(old[name], new[name])

    def test_wrapper_sources_compile_without_execution(self):
        for name in ('prepare_m3_runfiles_diagnostics_v2.py',
                     'capture_m3_runfiles_diagnostics_v2.py'):
            compile((ROOT / name).read_text(), name, 'exec')


if __name__ == '__main__':
    unittest.main()
