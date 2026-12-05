import io
import unittest
import parse_runfiles_page_coverage_v1 as coverage


def page(number=1, restored=False):
    return (f'PageCoverage[pageId={number}, owner=ActionPublicationOwner['
            'runtimeEpoch=11111111-1111-1111-1111-111111111111, '
            f'generation={number}, nativeKey=Digest[hex={number:064x}]], '
            f'candidate=Digest[hex={number + 100:064x}], encodedBytes=1234, '
            f'firstRestored={str(restored).lower()}]')


class CoverageTest(unittest.TestCase):
    def test_exact_bounded_wide_rows_and_gap(self):
        text = '[' + ', '.join(page(i, i < 21) for i in range(1, 24)) + ']'
        rows = coverage.parse_console(io.StringIO('unrelated\nINFO: ' + coverage.PREFIX + text + '\n'))
        result = coverage.wide_observation(rows, {
            'current': {'pages': 23}, 'committedPublications': 23, 'firstRestoredPages': 20})
        self.assertEqual([r['page_id'] for r in result['unrestored_pages']], [21, 22, 23])
        self.assertFalse(result['cold_restore_coverage_complete'])
        with self.assertRaises(ValueError):
            coverage.wide_observation(rows, {
                'current': {'pages': 23}, 'committedPublications': 23, 'firstRestoredPages': 23})

    def test_rejects_truncation_duplicates_range_and_schema_changes(self):
        valid = '[' + page() + ']'
        changes = [valid[:-1], valid + 'x', valid.replace('pageId=1', 'pageId=01'),
                   valid.replace('pageId=1', 'pageId=0'),
                   valid.replace('pageId=1', 'pageId=9223372036854775808'),
                   valid.replace('encodedBytes=1234', 'encodedBytes=4194305'),
                   valid.replace('firstRestored=false', 'firstRestored=False'),
                   valid.replace('candidate=Digest', 'other=Digest'),
                   '[' + page() + ', ' + page() + ']', '[' + page(2) + ', ' + page(1) + ']',
                   '[' + ', '.join(page(i) for i in range(1, 34)) + ']',
                   valid[:-1] + ', ]']
        for text in changes:
            with self.subTest(text=text[:100]), self.assertRaises(ValueError):
                coverage.parse_record(text)

    def test_empty_graph_owner_and_event_guards(self):
        self.assertEqual(coverage.parse_record('[]'), [])
        graph = ('[PageCoverage[pageId=1, owner=GraphPublicationOwner[graph=GraphOwner['
                 'runtimeEpoch=11111111-1111-1111-1111-111111111111, '
                 'nodeIncarnation=2, valueGeneration=3]], candidate=Digest[hex=' + 'a' * 64
                 + '], encodedBytes=1, firstRestored=true]]')
        self.assertEqual(coverage.parse_record(graph)[0]['value_generation'], 3)
        for text in ('', coverage.PREFIX + '[]\n' + coverage.PREFIX + '[]\n',
                     'WARNING: ' + coverage.PREFIX + '[]\n', 'x' * (coverage.MAX_LINE + 1)):
            with self.subTest(text=text[:100]), self.assertRaises(ValueError):
                coverage.parse_console(io.StringIO(text))


if __name__ == '__main__':
    unittest.main()
