from copy import deepcopy
import json
from pathlib import Path
import unittest
import prepare_wide_configured_target_census_v1 as prep


def baseline():
    here = Path(__file__).resolve().parent
    candidate = here / 'provenance/v5-prepared.json'
    if not candidate.exists():
        candidate = here / 'results/skywalker-m3-wide-three/f862b1ba-v5/frozen/candidate_action_paging_zero-prepared.json'
    return json.loads(candidate.read_text())


class PreparationTest(unittest.TestCase):
    def test_only_the_four_exact_flags_may_change(self):
        old = baseline()['commands']
        candidate = deepcopy(old)
        prep.add_paging_flags(candidate)
        prep.verify_command_changes(old, candidate, [])
        self.assertEqual(len(prep.PAGING_FLAGS), 4)
        self.assertEqual(prep.PAGING_FLAGS[-1], '--experimental_skywalker_configured_target_census')
        self.assertEqual(old, baseline()['commands'])

    def test_missing_duplicate_reordered_or_unregistered_changes_reject(self):
        old = baseline()['commands']
        correct = deepcopy(old)
        prep.add_paging_flags(correct)
        changes = [lambda argv: argv.remove(prep.PAGING_FLAGS[0]),
                   lambda argv: argv.append(prep.PAGING_FLAGS[0]),
                   lambda argv: argv.insert(1, '--experimental_skywalker_configured_target_census=false'),
                   lambda argv: argv.__setitem__(argv.index('--jobs=4'), '--jobs=8'),
                   lambda argv: argv.reverse()]
        for change in changes:
            mutated = deepcopy(correct)
            change(mutated[0]['argv'])
            with self.subTest(change=change), self.assertRaises(ValueError):
                prep.verify_command_changes(old, mutated, [])

    def test_namespace_and_binary_are_exact_reversible_substitutions(self):
        original = baseline()
        changes = [(original['binary'], '/home/jgett/test-validation-binary'),
                   (str(Path(original['run_root']).parent), '/home/jgett/skywalker-m3-wide-20261114/test-census')]
        copied = prep.relocate(deepcopy(original['commands']), changes)
        prep.add_paging_flags(copied)
        prep.verify_command_changes(original['commands'], copied, changes)
        copied[0]['environment']['GOMAXPROCS'] = '2'
        with self.assertRaises(ValueError):
            prep.verify_command_changes(original['commands'], copied, changes)

    def test_protocol_keeps_cold_restoration_qualification_separate(self):
        protocol = prep.paging_protocol()
        self.assertEqual(protocol['cold_restoration_goal_pages'], 23)
        self.assertTrue(protocol['cold_restoration_qualification_is_separate'])
        self.assertFalse(protocol['heap_qualification'])
        self.assertFalse(protocol['performance_claim'])
        self.assertEqual(protocol['qualification'], 'M3_HOLD')
        self.assertEqual(protocol['expected_published_pages'], 23)


if __name__ == '__main__':
    unittest.main()
