"""Pure lexical/replay regressions plus the original 17 recorder tests against v2."""
import hashlib
import json
import os
from pathlib import Path
import types
import unittest
from unittest import mock

import record_normalizer_edits_v2 as record


def original_tests_against_v2():
    """Reuse unchanged test source without replacing any imported production module."""
    path = Path(__file__).with_name('test_record_normalizer_edits.py')
    source = path.read_text(encoding='utf-8')
    original_import = 'import record_normalizer_edits as record'
    if source.count(original_import) != 1:
        raise ValueError('Original recorder test import changed')
    source = source.replace(original_import, 'import record_normalizer_edits_v2 as record')
    module = types.ModuleType('original_record_normalizer_edits_tests_against_v2')
    module.__file__ = str(path)
    exec(compile(source, str(path), 'exec'), module.__dict__)
    return module


LEGACY = original_tests_against_v2()


class InventoryKeyTest(unittest.TestCase):
    def test_preserved_original_recorder_bytes(self):
        path = Path(__file__).with_name('record_normalizer_edits.py')
        self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(),
                         '7d975e8e7496d30bddb216adecd1bc39760e1bd6bf8d73e0ebb3baf8a78b1020')

    def test_normal_posix_keys_are_preserved_exactly(self):
        for name in ('BUILD.bazel', 'pkg/.hidden', 'a.b/c..d', 'unicodé/文件.go',
                     'space in name/file.go', 'deep/' * 80 + 'leaf'):
            with self.subTest(name=name):
                self.assertEqual(record.validate_inventory_key(name), name)

    def test_escape_absolute_nul_and_non_normalized_keys_are_rejected(self):
        for name in ('', '.', '..', '/', '/absolute', '//server/share', '../escape',
                     'pkg/../escape', './pkg', 'pkg/.', 'pkg//file', 'pkg/',
                     'pkg/./file', 'pkg\0file', 'C:/absolute', 'C:relative',
                     'pkg\\file', '\\\\server\\share'):
            with self.subTest(name=repr(name)), self.assertRaisesRegex(ValueError, 'inventory key'):
                record.validate_inventory_key(name)

    def test_only_string_dictionary_keys_are_accepted(self):
        for name in (None, 0, True, b'pkg/file', Path('pkg/file'), ['pkg/file']):
            with self.subTest(name=repr(name)), self.assertRaisesRegex(ValueError, 'inventory key'):
                record.validate_inventory_key(name)

    def test_validation_never_resolves_or_probes_a_filesystem(self):
        with (mock.patch.object(Path, 'resolve', side_effect=AssertionError('No resolve')),
              mock.patch.object(Path, 'stat', side_effect=AssertionError('No stat')),
              mock.patch.object(Path, 'open', side_effect=AssertionError('No open')),
              mock.patch.object(record.proof, 'child', side_effect=AssertionError('No evidence lookup'))):
            for number in range(1000):
                name = f'not/a/captured/file/{number}/BUILD.bazel'
                self.assertEqual(record.validate_inventory_key(name), name)


@unittest.skipUnless(os.name == 'posix', 'Exact native source mode fixture is POSIX-only')
class InventoryReplayTest(unittest.TestCase):
    def setUp(self):
        self.fixture = LEGACY.RetainedReplayTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)

    def test_full_retained_replay_does_not_resolve_inventory_dictionary_keys(self):
        # These paths are fictional: only captured inventory JSON is opened. All other raw
        # evidence, output, command, source-delta, shutdown and cost checks still execute.
        with mock.patch.object(record.proof, 'child', side_effect=AssertionError('No key lookup')):
            self.assertEqual(len(self.fixture.replay()), 3)

    def test_coordinated_resealed_unsafe_inventory_still_fails(self):
        fixture = self.fixture
        edits = LEGACY.edits
        original = fixture.directory / 'provenance/original-source-inventory.json'
        before = edits.read(original)
        before['../escape'] = before.pop('stable')
        original.write_text(json.dumps(before), encoding='utf-8')
        digest = edits.sha(original)
        fixture.index['files']['provenance/original-source-inventory.json']['sha256'] = digest
        fixture.manifest['base_command']['inventory_sha256'] = digest
        fixture.recorded['commands'] = {
            phase: edits.phase_command(fixture.manifest['base_command'], fixture.native_root,
                                       'upstream', phase, '/fake/bazel')
            for phase in edits.PHASES}
        fixture.result['manifest_sha256'] = edits.manifest_digest(fixture.manifest)
        for phase in ('baseline', 'edited', 'final'):
            path = fixture.directory / 'run/inventories' / (phase + '.json')
            inventory = edits.read(path)
            inventory['../escape'] = inventory.pop('stable')
            path.write_text(json.dumps(inventory), encoding='utf-8')
        fixture.reseal_capture()
        with self.assertRaisesRegex(ValueError, 'Unsafe source inventory key'):
            fixture.replay()


def load_tests(loader, tests, pattern):
    tests.addTests(loader.loadTestsFromModule(LEGACY))
    return tests


if __name__ == '__main__':
    unittest.main()
