"""Pure diagnostic-parser checks; no Bazel, cache, filesystem fixture or workload access."""
import copy
import importlib.util
import json
from pathlib import Path
import sys
import unittest

sys.dont_write_bytecode = True
path = Path(__file__).with_name('parse_action_payload_diagnostics_v2.py')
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


def set_description():
    return {'storage': False, 'empty': False, 'singleton': True, 'depth': 1,
            'order': 'STABLE_ORDER', 'owner_class': None, 'index': 0, 'top_slots': 1}


def inner_record(files=2, trees=1, filesets=1, sampled=None, native=True, default=True):
    item = record()
    item['rich_class'] = capture.RUNFILES_VALUE_CLASS
    pairs = [(kind, index) for index in range(max(files, trees, filesets))
             for kind, size in (('file', files), ('tree', trees), ('fileset', filesets))
             if index < size]
    if sampled is not None:
        pairs = pairs[:sampled]
    inner = {'kind': 'runfiles', 'files': files, 'trees': trees, 'filesets': filesets,
             'parallel_counts_match': True,
             'tree_class': capture.RUNFILES_TREE_CLASS if native else 'CustomTree',
             'native_tree': native,
             'samples': [{'kind': kind, 'index': index, 'artifact_class': 'Artifact',
                          'metadata_class': 'Metadata', 'owner_class': 'Owner',
                          'owner_state': 'generated'} for kind, index in pairs],
             'sampled': len(pairs), 'unsampled': files + trees + filesets - len(pairs),
             'truncated': files + trees + filesets != len(pairs)}
    if native:
        inner.update({'exec_path_chars': 42, 'build_links': True, 'mapping_cache_enabled': False,
                      'symlink_mode': 'CREATE', 'repo_manifest_class': None,
                      'origin_root_type': 'OUTPUT', 'origin_root_exec_chars': 12,
                      'default_supplier': default, 'workspace_chars': 10})
        if default:
            inner.update({'conflict_policy': 'WARN',
                          'sets': {'artifacts': set_description(), 'symlinks': set_description(),
                                   'root_symlinks': set_description(), 'cached': None},
                          'cache_relation': 'absent', 'cache_union_check': 'not_performed'})
    item['inner'] = inner
    item['truncated'] = inner['truncated']
    return item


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

    def test_optional_inner_preserved_with_native_custom_tree_and_custom_supplier_shapes(self):
        for native, default in ((True, True), (True, False), (False, False)):
            with self.subTest(native=native, default=default):
                item = inner_record(native=native, default=default)
                parsed = capture.parse_diagnostics(console([item]))
                self.assertEqual(parsed['records'][0]['payload']['inner'], item['inner'])
                self.assertEqual(parsed['omitted_inner_samples'], 0)

    def test_round_robin_prefix_skips_exhausted_kinds(self):
        item = inner_record(files=3, trees=1, filesets=2, sampled=5)
        parsed = capture.parse_diagnostics(console([item]))
        samples = parsed['records'][0]['payload']['inner']['samples']
        self.assertEqual([(sample['kind'], sample['index']) for sample in samples],
                         [('file', 0), ('tree', 0), ('fileset', 0), ('file', 1), ('fileset', 1)])
        self.assertEqual(parsed['omitted_inner_samples'], 1)

    def test_parallel_count_mismatch_retains_prefix_and_missing_metadata_sentinel(self):
        item = inner_record()
        item['inner']['parallel_counts_match'] = False
        item['inner']['samples'][1]['metadata_class'] = '<missing>'
        capture.parse_diagnostics(console([item]))

    def test_inner_and_outer_share_eight_slots_with_early_outer_omission(self):
        item = inner_record(files=8, trees=0, filesets=0)
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))
        item['samples'] = []
        item['truncated'] = True
        parsed = capture.parse_diagnostics(console([item]))
        self.assertEqual(parsed['omitted_output_samples'], 1)
        self.assertEqual(parsed['omitted_inner_samples'], 0)
        item['truncated'] = False
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_outer_sampling_without_inner_retains_exact_legacy_cardinality(self):
        item = record()
        item['samples'] = []
        item['truncated'] = True
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_outer_with_inner_requires_file_then_tree_prefix(self):
        item = inner_record(files=0, trees=0, filesets=0)
        item['file_outputs'] = 2
        item['tree_outputs'] = 1
        item['truncated'] = True
        capture.parse_diagnostics(console([item]))
        item['samples'].append({'kind': 'tree', 'artifact_class': 'Artifact', 'metadata_class': 'Metadata'})
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_inner_round_robin_skips_and_wrong_indexes_are_rejected(self):
        for edit in ('kind', 'index', 'swap'):
            with self.subTest(edit=edit):
                item = inner_record()
                if edit == 'swap':
                    item['inner']['samples'][:2] = reversed(item['inner']['samples'][:2])
                else:
                    item['inner']['samples'][0][edit] = 'tree' if edit == 'kind' else 1
                with self.assertRaises(ValueError):
                    capture.parse_diagnostics(console([item]))

    def test_inner_count_and_truncation_accounting_is_exact(self):
        edits = ({'sampled': 0}, {'unsampled': 0}, {'files': True}, {'trees': -1},
                 {'filesets': 2**31}, {'truncated': False}, {'parallel_counts_match': 1})
        for values in edits:
            with self.subTest(values=values):
                item = inner_record(files=4, trees=1, filesets=1, sampled=3)
                item['inner'].update(values)
                with self.assertRaises(ValueError):
                    capture.parse_diagnostics(console([item]))
        item = inner_record(sampled=1)
        item['truncated'] = False
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_large_declared_inner_counts_are_accounted_without_enumerating_them(self):
        item = inner_record(files=0, trees=0, filesets=0)
        maximum = 2**31 - 1
        item['inner'].update({'files': maximum, 'trees': maximum, 'filesets': maximum,
                              'unsampled': 3 * maximum, 'truncated': True})
        item['truncated'] = True
        parsed = capture.parse_diagnostics(console([item]))
        self.assertEqual(parsed['omitted_inner_samples'], 3 * maximum)

    def test_unknown_and_missing_inner_fields_are_rejected_at_each_level(self):
        for level in ('record', 'inner', 'sets', 'descriptor', 'sample'):
            for mutation in ('extra', 'missing'):
                with self.subTest(level=level, mutation=mutation):
                    item = inner_record()
                    objects = {'record': item, 'inner': item['inner'], 'sets': item['inner']['sets'],
                               'descriptor': item['inner']['sets']['artifacts'],
                               'sample': item['inner']['samples'][0]}
                    target = objects[level]
                    if mutation == 'extra':
                        target['unknown'] = 0
                    else:
                        del target[next(iter(target))]
                    with self.assertRaises(ValueError):
                        capture.parse_diagnostics(console([item]))

    def test_inner_field_applicability_and_value_class_are_exact(self):
        for changes in ({'native_tree': False}, {'default_supplier': False}):
            item = inner_record()
            item['inner'].update(changes)
            with self.assertRaises(ValueError):
                capture.parse_diagnostics(console([item]))
        item = inner_record()
        item['rich_class'] = 'OtherRichValue'
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_native_tree_flag_matches_exact_class_in_both_directions(self):
        item = inner_record()
        item['inner']['tree_class'] = 'SubclassOfRunfilesTree'
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))
        item = inner_record(native=False, default=False)
        item['inner']['tree_class'] = capture.RUNFILES_TREE_CLASS
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_storage_descriptor_requires_null_top_slots_and_keeps_no_cache_claim(self):
        item = inner_record()
        descriptor = item['inner']['sets']['artifacts']
        descriptor['storage'] = True
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))
        descriptor['top_slots'] = None
        capture.parse_diagnostics(console([item]))
        descriptor['storage'] = False
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))
        descriptor['storage'] = True
        item['inner']['cache_union_check'] = 'passed'
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_cache_relation_and_descriptor_presence_must_agree(self):
        item = inner_record()
        item['inner']['cache_relation'] = 'same_as_artifacts'
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))
        item['inner']['sets']['cached'] = set_description()
        capture.parse_diagnostics(console([item]))
        item['inner']['cache_relation'] = 'distinct'
        capture.parse_diagnostics(console([item]))
        item['inner']['cache_relation'] = 'absent'
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))

    def test_native_enum_values_null_root_pair_and_escaped_quotas_are_checked(self):
        for name, value in (('symlink_mode', 'OTHER'), ('conflict_policy', 'OTHER'),
                            ('origin_root_type', 'OTHER'), ('tree_class', '\n' * 17)):
            item = inner_record()
            item['inner'][name] = value
            with self.assertRaises(ValueError):
                capture.parse_diagnostics(console([item]))
        item = inner_record()
        item['inner']['origin_root_type'] = None
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(console([item]))
        item['inner']['origin_root_exec_chars'] = None
        capture.parse_diagnostics(console([item]))
        for name in ('artifact_class', 'metadata_class', 'owner_class'):
            item = inner_record()
            item['inner']['samples'][0][name] = '\n' * 17
            with self.assertRaises(ValueError):
                capture.parse_diagnostics(console([item]))

    def test_record_ascii_bound_includes_inner_section(self):
        lines = console([inner_record()]).splitlines()
        record_length = len(lines[0].split('INFO: ', 1)[1])
        self.assertLess(record_length, 4096)
        lines[0] += ' ' * (4096 - record_length)
        capture.parse_diagnostics('\n'.join(lines))
        lines[0] += ' '
        with self.assertRaises(ValueError):
            capture.parse_diagnostics('\n'.join(lines))

    def test_duplicate_inner_json_fields_and_unknown_owner_states_are_rejected(self):
        item = inner_record()
        text = console([item]).replace('"sampled":4', '"sampled":4,"sampled":4')
        with self.assertRaises(ValueError):
            capture.parse_diagnostics(text)
        for invalid in ('unknown', [], None):
            item['inner']['samples'][0]['owner_state'] = invalid
            with self.assertRaises(ValueError):
                capture.parse_diagnostics(console([item]))


if __name__ == '__main__':
    unittest.main()
