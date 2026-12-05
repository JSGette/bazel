"""Pure raw-evidence mutation checks; no native build or produced executable runs."""
import copy
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import types
import unittest
from unittest import mock

import capture_normalizer_edits as capture
import test_prepare_normalizer_edits as prepare_fixtures

RUNTIME = Path(__file__).resolve().parent / 'skywalker/scripts/skywalker'
# Test fixtures use the actual reviewed runner, not a reimplementation of its oracles.
sys.path.insert(0, str(RUNTIME))
try:
    import m3_normalizer_edits as edits
    import test_m3_normalizer_edits as edit_fixtures
finally:
    sys.path.pop(0)


def put(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding='utf-8')


class LoaderTest(unittest.TestCase):
    def test_frozen_source_loader_does_not_use_ambient_reuse_module_or_bytecode(self):
        with tempfile.TemporaryDirectory() as temporary:
            frozen = Path(temporary).resolve()
            for name in edits.FILES:
                shutil.copyfile(RUNTIME / name, frozen / name)
            poison = types.ModuleType('m3_normalizer_reuse')
            poison.require = lambda *args: (_ for _ in ()).throw(AssertionError('ambient module used'))
            with mock.patch.dict(sys.modules, {'m3_normalizer_reuse': poison}):
                loaded = capture.load_runtime(frozen)
                self.assertIs(sys.modules['m3_normalizer_reuse'], poison)
                self.assertIsNot(loaded.reuse, poison)
                self.assertEqual(Path(loaded.reuse.__file__), frozen / 'm3_normalizer_reuse.py')
                self.assertEqual(loaded.runtime_hashes(), edits.runtime_hashes())
                self.assertEqual(Path(loaded.helpers().benchmark.__file__), frozen / 'benchmark.py')


class RegistrationBindingTest(unittest.TestCase):
    def setUp(self):
        self.fixture = prepare_fixtures.PreparationTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.work = self.fixture.work
        self.frozen = self.work / 'frozen'
        self.frozen.mkdir()
        for name in edits.FILES:
            shutil.copyfile(RUNTIME / name, self.frozen / name)
        self.runtime = capture.load_runtime(self.frozen)
        self.reuse = self.work / 'reuse'
        self.reuse.mkdir()
        for name in capture.prep.REUSE_FILES:
            shutil.copyfile(RUNTIME / name, self.reuse / name)
        put(self.reuse / 'bundle-sha256.json', {'files': {
            name: edits.sha(self.reuse / name) for name in capture.prep.REUSE_FILES}})
        reuse_binding = {'path': str(self.reuse), 'sha256': edits.sha(self.reuse / 'bundle-sha256.json')}
        self.binary = self.fixture.binary
        shutil.copyfile(self.fixture.record, self.frozen / 'candidate-binary.json')
        provenance = self.frozen / 'provenance'
        provenance.mkdir()
        proof_inputs = {}
        for field in ('build_log', 'commit_proof', 'source_verification'):
            source = Path(self.binary[field])
            target = provenance / (field + source.suffix)
            shutil.copyfile(source, target)
            proof_inputs[field] = {'original_path': str(source),
                'frozen_path': target.relative_to(self.frozen).as_posix(), 'sha256': edits.sha(target)}
        shutil.copyfile(self.work / 'build-snapshots/paging999/candidate-snapshot.json',
                        provenance / 'candidate-snapshot.json')
        pins = self.runtime.runtime_hashes()
        review = {'status': 'REVIEWED_FOR_FREEZE', 'files': {name: pins[name] for name in capture.prep.NEW_FILES}}
        put(provenance / 'reviewed-runtime.json', review)
        self.base = {'cwd': '/registered/readonly/source', 'source_revision': edits.reuse.SOURCE_REVISION,
                     'git_tree': edits.reuse.SOURCE_TREE}
        self.original = {'binary': self.binary['binary'], 'binary_sha256': self.binary['binary_sha256']}
        self.behavior = {'normalizer': {'description': 'Switch profile'}, 'schema': {'fixture': True}}
        self.manifest = self.runtime.read(self.frozen / 'm3-normalizer-edits-v1-template.json')
        self.manifest.update(runtime_files=pins, patches=self.runtime.PATCHES, base_command=self.base,
                             baseline_behavior=self.behavior, upstream=self.original,
                             seed_bundle={'path': str(self.work / 'seed'), 'sha256': 'd' * 64},
                             candidate={field: self.binary[field] for field in ('revision', 'binary', 'binary_sha256')})
        record_sha = edits.sha(self.frozen / 'candidate-binary.json')
        self.manifest['candidate']['provenance'] = {'path': str(self.frozen / 'candidate-binary.json'), 'sha256': record_sha}
        put(self.frozen / 'registration.json', self.manifest)
        self.prepared = {'status': 'REGISTERED_NOT_EXECUTED', 'registration_sha256': edits.sha(self.frozen / 'registration.json'),
            'runtime_files': pins, 'runtime_review_sha256': edits.sha(provenance / 'reviewed-runtime.json'),
            'reuse_bundle': reuse_binding, 'binary_record_sha256': record_sha, 'binary_snapshot': 'paging999',
            'binary_revision': self.binary['revision'], 'proof_inputs': proof_inputs}
        put(self.frozen / 'preparation.json', self.prepared)
        # Immutable-seed verification is an unchanged v1 helper and is independently exercised
        # by its suite. This bounded fixture supplies its authenticated return value; all new
        # registration/build/source/binary bindings below execute their real code.
        for patcher in (mock.patch.object(capture.prep, 'REUSE', self.reuse),
                        mock.patch.object(capture.prep, 'REUSE_SHA', reuse_binding['sha256']),
                        mock.patch.object(self.runtime, 'seed_context', return_value=(self.work, self.original, self.base, {}, None)),
                        mock.patch.object(self.runtime, 'baseline_behavior', return_value=self.behavior)):
            patcher.start()
            self.addCleanup(patcher.stop)

    def verify(self):
        return capture.verify_registration(self.frozen, self.runtime)

    def rebind(self):
        put(self.frozen / 'registration.json', self.manifest)
        self.prepared['registration_sha256'] = edits.sha(self.frozen / 'registration.json')
        put(self.frozen / 'preparation.json', self.prepared)

    def test_complete_registration_requires_exact_reviewed_runtime_and_binary_proofs(self):
        self.assertEqual(self.verify()[0], self.manifest)
        self.manifest['runtime_files']['m3_normalizer_edits.py'] = 'f' * 64
        self.prepared['runtime_files'] = self.manifest['runtime_files']
        self.rebind()
        with self.assertRaisesRegex(ValueError, 'Runtime/registration'):
            self.verify()

    def test_rehashed_registration_cannot_substitute_source_command_or_binary_provenance(self):
        original = copy.deepcopy(self.manifest)
        for field in ('base_command', 'candidate'):
            self.manifest = copy.deepcopy(original)
            if field == 'base_command':
                self.manifest[field]['cwd'] = '/unregistered/source'
            else:
                self.manifest[field]['provenance']['path'] = '/unregistered/binary-proof.json'
            self.rebind()
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.verify()

    def test_changed_build_proof_or_source_manifest_fails_even_with_refreshed_copy_digest(self):
        path = self.frozen / self.prepared['proof_inputs']['commit_proof']['frozen_path']
        value = edits.read(path)
        value['revision'] = 'c' * 40
        put(path, value)
        changed = edits.sha(path)
        self.prepared['proof_inputs']['commit_proof']['sha256'] = changed
        self.binary['commit_proof_sha256'] = changed
        put(self.frozen / 'candidate-binary.json', self.binary)
        changed_record = edits.sha(self.frozen / 'candidate-binary.json')
        self.manifest['candidate']['provenance']['sha256'] = changed_record
        self.prepared['binary_record_sha256'] = changed_record
        self.rebind()
        with self.assertRaisesRegex(ValueError, 'Build/commit/mirror'):
            self.verify()

    def test_frozen_proof_path_cannot_escape_bundle(self):
        self.prepared['proof_inputs']['commit_proof']['frozen_path'] = '../commit.json'
        self.rebind()
        with self.assertRaisesRegex(ValueError, 'Frozen binary proof'):
            self.verify()


@unittest.skipUnless(os.name == 'posix', 'exact native mode/source identity fixture is POSIX-only')
class CaptureMutationTest(unittest.TestCase):
    def setUp(self):
        self.fixture = edit_fixtures.EditsTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.root = self.fixture.root
        patch = dict(edits.PATCHES['local'], path='source.go', before='old', after='new semantic value',
                     base_bytes=3, edited_bytes=18,
                     base_sha256=edits.hashlib.sha256(b'old').hexdigest(),
                     edited_sha256=edits.hashlib.sha256(b'new semantic value').hexdigest())
        patcher = mock.patch.dict(edits.PATCHES, {'local': patch})
        patcher.start()
        self.addCleanup(patcher.stop)
        self.result = self.fixture.complete_case()
        self.recorded = edits.read(self.root / 'manifest.json')
        self.manifest = self.recorded['manifest']
        self.base = self.manifest['base_command']
        self.frozen = self.root / 'frozen'
        self.frozen.mkdir()
        before = edits.read(self.root / 'inventories/baseline.json')
        inventory = {name: {'kind': row['kind'], 'mode_before_readonly': row['mode'] | 0o222,
                            **({'bytes': row['size'], 'sha256': row['sha256']} if row['kind'] == 'file' else {})}
                     for name, row in before.items()}
        inventory_path = self.root / 'original-inventory.json'
        put(inventory_path, inventory)
        self.base.update(inventory=str(inventory_path), inventory_sha256=edits.sha(inventory_path))
        put(self.frozen / 'registration.json', self.manifest)
        self.recorded.update(registration={'path': str(self.frozen / 'registration.json'),
                                          'sha256': edits.sha(self.frozen / 'registration.json')},
                             commands={name: edits.phase_command(self.base, self.root, 'upstream', name, '/fake/bazel')
                                       for name in edits.PHASES})
        put(self.root / 'manifest.json', self.recorded)
        source = self.root / 'source'
        source.mkdir()
        (source / 'source.go').write_bytes(b'new semantic value')
        (source / 'source.go').chmod(0o444)
        (source / 'stable').mkdir()
        (source / 'stable').chmod(0o555)
        source_id = edits.helpers().workload_cache.identity(source)
        put(self.root / 'inventories/source-view.json', source_id)
        for phase in edits.PHASES:
            put(self.root / phase / 'source-view.json', source_id)
        shutdown_path = self.root / 'final-shutdown/native-result.json'
        shutdown = edits.read(shutdown_path)
        shutdown['instance'] = {'binary_sha256': 'a' * 64}
        shutdown['accounting_errors'] = []
        put(shutdown_path, shutdown)
        self.result.update(manifest_sha256=edits.manifest_digest(self.manifest),
                           qualification='M3_HOLD', performance_claim=False,
                           checks_passed=True, cleanup_passed=True,
                           lifecycle={'wall_seconds': 1, 'harness_process_cpu_seconds': 0.25},
                           costs=[{'operation': 'fixture', 'start_ns': 0, 'end_ns': 500_000_000, 'seconds': 0.5}])
        self.fixture.reseal(self.result)

    def assess(self):
        return capture.assess(self.root, 'local-upstream', self.manifest, self.base, self.frozen, edits)

    def mutate(self, relative, operation):
        path = self.root / relative
        value = edits.read(path)
        operation(value)
        put(path, value)
        self.fixture.reseal(self.result)

    def test_actual_case_replay_checks_source_and_retains_all_six_stage_binaries_without_execution(self):
        with mock.patch.object(edits.subprocess, 'run', side_effect=AssertionError('must not execute behavior')):
            self.assertEqual(self.assess(), self.result)
        files = capture.common.run_files(self.root, (*edits.PHASES, 'final-shutdown', 'inventories'))
        relative = {path.as_posix() for _, path in files}
        for phase in edits.PHASES:
            for basename in edits.BASENAMES.values():
                self.assertIn('run/' + phase + '/executables/' + basename, relative)
        self.assertFalse((self.root / 'base').exists())  # No dependency on a mutable/live output base.

    def test_coordinated_resealed_inventory_change_still_fails_registered_source_binding(self):
        for name in ('baseline', 'edited', 'final'):
            path = self.root / 'inventories' / (name + '.json')
            value = edits.read(path)
            value['stable']['mode'] = 0o500
            put(path, value)
        (self.root / 'source/stable').chmod(0o500)
        self.fixture.reseal(self.result)
        self.assertEqual(edits.verify_case(self.root), self.result)
        with self.assertRaisesRegex(ValueError, 'registered readonly source'):
            self.assess()

    def test_modified_pinned_original_inventory_cannot_authenticate_staged_copy(self):
        path = Path(self.base['inventory'])
        value = edits.read(path)
        value['stable']['mode_before_readonly'] = 0o700
        put(path, value)
        with self.assertRaisesRegex(ValueError, 'source inventory changed'):
            self.assess()

    def test_final_owned_source_bytes_and_directory_identity_are_checked(self):
        path = self.root / 'source/source.go'
        path.chmod(0o644)
        path.write_bytes(b'changed after the completed build')
        path.chmod(0o444)
        with self.assertRaisesRegex(ValueError, 'Owned final source bytes'):
            self.assess()
        path.chmod(0o644)
        path.write_bytes(b'new semantic value')
        path.chmod(0o444)
        source_id = edits.read(self.root / 'inventories/source-view.json')
        source_id['inode'] += 1
        put(self.root / 'inventories/source-view.json', source_id)
        for phase in edits.PHASES:
            put(self.root / phase / 'source-view.json', source_id)
        self.fixture.reseal(self.result)
        with self.assertRaisesRegex(ValueError, 'directory was replaced'):
            self.assess()

    def test_registered_command_and_registration_path_must_match(self):
        original = copy.deepcopy(self.recorded)
        for change in ('registration', 'command'):
            bad = copy.deepcopy(original)
            if change == 'registration':
                bad['registration']['path'] = '/other/registration.json'
            else:
                bad['commands']['edited']['cwd'] = '/other/source'
            put(self.root / 'manifest.json', bad)
            self.fixture.reseal(self.result)
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.assess()

    def test_shutdown_binary_accounting_and_lifecycle_envelope_are_not_summary_only(self):
        path = self.root / 'final-shutdown/native-result.json'
        original = edits.read(path)
        for change in ('binary', 'accounting'):
            bad = copy.deepcopy(original)
            if change == 'binary':
                bad['instance']['binary_sha256'] = 'b' * 64
            else:
                bad['accounting_errors'] = ['incomplete process inventory']
            put(path, bad)
            self.fixture.reseal(self.result)
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, 'Shutdown process'):
                self.assess()
        put(path, original)
        for value in (-1, float('inf'), True, 0.1):
            self.result['lifecycle']['wall_seconds'] = value
            self.fixture.reseal(self.result)
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.assess()

    def test_resealed_corrupt_retained_binary_or_missing_profile_cannot_pass(self):
        path = self.root / 'edited/executables/normalize_cmd'
        original = path.read_bytes()
        path.write_bytes(b'corrupt retained output')
        self.fixture.reseal(self.result)
        with self.assertRaisesRegex(ValueError, 'retained executable'):
            self.assess()
        path.write_bytes(original)
        (self.root / 'edited/profile.json.gz').unlink()
        self.fixture.reseal(self.result)
        with self.assertRaisesRegex(ValueError, 'native profile'):
            self.assess()

    def test_failed_case_is_preserved_as_failure_without_partial_pass_inference(self):
        self.result.update(status='FAILED_OR_INCOMPLETE', checks_passed=False, error='native failure')
        self.fixture.reseal(self.result)
        (self.root / 'edited/executables/normalize_cmd').unlink()
        self.assertEqual(self.assess()['status'], 'FAILED_OR_INCOMPLETE')


if __name__ == '__main__':
    unittest.main()
