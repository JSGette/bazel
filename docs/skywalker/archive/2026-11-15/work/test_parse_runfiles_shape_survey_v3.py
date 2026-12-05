"""Fault-injection replay tests; no native process or filesystem payload access."""
import json
import unittest

import parse_runfiles_shape_survey_v3 as survey


def record(sequence=1):
    row = dict.fromkeys(survey.COUNTERS, 0)
    row.update(survey.QUOTAS)
    row.update(dict.fromkeys(survey.COMPLETENESS, True))
    row.update(type='record', sequence=sequence, repository='', package='native', target='runfiles',
               files_total=1, files_visited=1, unique_objects=3, examined_edges=2, maximum_depth=1,
               paths_visited=1, path_characters_examined=8, maximum_path_characters=8,
               maximum_path_segments=2, text_truncated=False, truncated=False, stop='none',
               scope='Per-record typed structure, no heap or closure qualification', classes=[
        {'index': 0, 'name': 'RunfilesArtifactValue', 'native_loader': True, 'unique': 1, 'metadata_entries': 0},
        {'index': 1, 'name': 'SourceArtifact', 'native_loader': True, 'unique': 1, 'metadata_entries': 0},
        {'index': 2, 'name': 'RegularFileArtifactValue', 'native_loader': True, 'unique': 1, 'metadata_entries': 1},
    ])
    return row


def summary(rows, **overrides):
    row = dict.fromkeys(survey.SUMMARY_COUNTERS, 0)
    row.update(type='summary', scope='Completion observations only', record_limit=64,
               records=len(rows), eligible=len(rows), complete=sum(not r['truncated'] for r in rows),
               truncated=sum(r['truncated'] for r in rows))
    row.update(overrides)
    return row


def lines(rows, final=None):
    final = summary(rows) if final is None else final
    return ['unrelated native output\n', *[survey.PREFIX + json.dumps(row, separators=(',', ':')) + '\n'
                                         for row in [*rows, final]]]


class SurveyReplayTest(unittest.TestCase):
    def test_complete_and_concurrent_order(self):
        parsed = survey.parse_survey(lines([record(2), record(1)]))
        self.assertEqual(parsed['status'], 'COMPLETE_SCOPED_CENSUS')
        self.assertEqual([r['sequence'] for r in parsed['records']], [1, 2])
        self.assertFalse(parsed['whole_object_closure'])
        self.assertFalse(parsed['paging_coverage'])
        self.assertFalse(parsed['heap_qualification'])

    def test_each_skip_is_accounted_and_incomplete(self):
        for field in ('budget_skipped', 'concurrency_skipped', 'record_limit_skipped'):
            with self.subTest(field=field):
                rows = [record(i + 1) for i in range(64)] if field == 'record_limit_skipped' else [record()]
                parsed = survey.parse_survey(lines(rows, summary(rows, eligible=len(rows) + 2, **{field: 2})))
                self.assertEqual(parsed['status'], 'INCOMPLETE_SCOPED_CENSUS')

    def test_empty_summary_does_not_claim_observed_coverage(self):
        self.assertEqual(survey.parse_survey(lines([]))['status'], 'INCOMPLETE_SCOPED_CENSUS')

    def test_stored_and_opaque_boundaries_remain_incomplete(self):
        row = record()
        row.update(stored_sets=1, opaque_boundaries=1, topology_complete=False,
                   paths_complete=False, truncated=True)
        self.assertEqual(survey.parse_survey(lines([row]))['status'], 'INCOMPLETE_SCOPED_CENSUS')

    def test_deep_late_alias_reports_depth_above_active_stack_limit(self):
        row = record()
        row.update(maximum_depth=400, stop='depth', topology_complete=False,
                   paths_complete=False, truncated=True)
        self.assertEqual(survey.parse_survey(lines([row]))['records'][0]['maximum_depth'], 400)

    def test_partial_class_census_is_explicit(self):
        row = record()
        row.update(class_census_complete=False, truncated=True)
        row['classes'].pop()
        self.assertEqual(survey.parse_survey(lines([row]))['status'], 'INCOMPLETE_SCOPED_CENSUS')

    def test_equal_class_names_are_not_merged_across_loader_identities(self):
        row = record()
        row['classes'][0].update(name='foreign.Same', native_loader=False)
        row['classes'][1].update(name='foreign.Same', native_loader=False)
        self.assertEqual(len(survey.parse_survey(lines([row]))['records'][0]['classes']), 3)

    def test_text_truncation_prevents_complete_census(self):
        row = record()
        row.update(text_truncated=True, truncated=True)
        self.assertEqual(survey.parse_survey(lines([row]))['status'], 'INCOMPLETE_SCOPED_CENSUS')

    def test_field_and_quota_faults_fail_closed(self):
        mutations = [
            lambda r: r.update(sequence=True), lambda r: r.update(unique_objects=16385),
            lambda r: r.update(examined_edges=131073), lambda r: r.update(path_characters_examined=(2 << 20) + 1),
            lambda r: r.update(object_limit=32768), lambda r: r.update(files_total=2),
            lambda r: r.update(files_visited=2), lambda r: r.update(cycles=1),
            lambda r: r.update(custom_suppliers=1), lambda r: r.update(opaque_boundaries=1),
            lambda r: r.update(maximum_depth=257), lambda r: r.update(stop='unknown'),
            lambda r: r.update(topology_complete=False), lambda r: r.update(text_truncated=True),
            lambda r: r.update(unregistered=0), lambda r: r['classes'][0].update(unique=2),
            lambda r: r['classes'][2].update(metadata_entries=0), lambda r: r['classes'][0].update(index=1),
            lambda r: r['classes'][0].update(native_loader=1), lambda r: r.update(repository='x' * 97),
            lambda r: r.update(target='\U0001f600' * 17),
        ]
        for index, mutate in enumerate(mutations):
            with self.subTest(index=index):
                row = record()
                mutate(row)
                with self.assertRaises(ValueError):
                    survey.parse_survey(lines([row]))

    def test_summary_faults_fail_closed(self):
        rows = [record()]
        for patch in ({'records': 2}, {'complete': 0}, {'truncated': 1}, {'eligible': 2},
                      {'record_limit': 65}, {'eligible': True}, {'record_limit_skipped': 1, 'eligible': 2}):
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                survey.parse_survey(lines(rows, summary(rows, **patch)))

    def test_missing_duplicate_sequence_or_summary_rejected(self):
        malformed = [lines([record(2)]), lines([record(), record()]), lines([record()])[:-1],
                     lines([record()]) + [survey.PREFIX + json.dumps(summary([]))],
                     lines([]) + [survey.PREFIX + json.dumps(record())]]
        for data in malformed:
            with self.subTest(data=data), self.assertRaises(ValueError):
                survey.parse_survey(data)

    def test_duplicate_json_and_nonfinite_and_oversized_wire_rejected(self):
        malformed = [survey.PREFIX + '{"type":"record","type":"record"}',
                     survey.PREFIX + '{"type":"summary","eligible":NaN}',
                     survey.PREFIX + ' ' * 16384 + '{}']
        for line in malformed:
            with self.subTest(line=line[:80]), self.assertRaises(ValueError):
                survey.parse_survey([line])


if __name__ == '__main__':
    unittest.main()
