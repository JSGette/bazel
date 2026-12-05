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

import capture_normalizer_minimal_edits as capture
import test_prepare_normalizer_minimal_edits as prepare_fixtures

RUNTIME = Path(__file__).resolve().parent / 'skywalker/scripts/skywalker'
# Test fixtures use the actual reviewed runner, not a reimplementation of its oracles.
sys.path.insert(0, str(RUNTIME))
try:
    import m3_normalizer_minimal_edits as edits
    import test_m3_normalizer_minimal_edits as edit_fixtures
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
        for name in capture.prep.OLD_FILES:
            shutil.copyfile(RUNTIME / name, self.reuse / name)
        put(self.reuse / 'bundle-sha256.json', {'files': {
            name: edits.sha(self.reuse / name) for name in capture.prep.OLD_FILES}})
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
        self.artifact = {'workspace': '_main', 'output': 'bazel-out/k8-fastbuild/bin/' + edits.edits.PREFIX + 'normalize_cmd/normalize_cmd_/normalize_cmd', 'sha256': 'a' * 64, 'logical_bytes': 10}
        self.manifest = self.runtime.read(self.frozen / 'm3-normalizer-minimal-edits-v1-template.json')
        self.manifest.update(runtime_files=pins, patches=self.runtime.PATCHES, base_command=self.base,
                             baseline_behavior=self.behavior, upstream=self.original, seed_artifact=self.artifact,
                             seed_bundle={'path': str(self.work / 'seed'), 'sha256': 'd' * 64},
                             candidate={field: self.binary[field] for field in ('revision', 'binary', 'binary_sha256')})
        record_sha = edits.sha(self.frozen / 'candidate-binary.json')
        self.manifest['candidate']['provenance'] = {'path': str(self.frozen / 'candidate-binary.json'), 'sha256': record_sha}
        put(self.frozen / 'registration.json', self.manifest)
        self.prepared = {'status': 'REGISTERED_NOT_EXECUTED', 'registration_sha256': edits.sha(self.frozen / 'registration.json'),
            'runtime_files': pins, 'runtime_review_sha256': edits.sha(provenance / 'reviewed-runtime.json'),
            'historical_edits_bundle': reuse_binding,
            'explicit_binary_record': {'path': str(self.fixture.record), 'sha256': record_sha}, 'binary_record_sha256': record_sha, 'binary_snapshot': 'paging999',
            'binary_revision': self.binary['revision'], 'proof_inputs': proof_inputs}
        put(self.frozen / 'preparation.json', self.prepared)
        # Immutable-seed verification is an unchanged v1 helper and is independently exercised
        # by its suite. This bounded fixture supplies its authenticated return value; all new
        # registration/build/source/binary bindings below execute their real code.
        for patcher in (mock.patch.object(capture.prep, 'HISTORICAL', self.reuse),
                        mock.patch.object(capture.prep, 'HISTORICAL_SHA', reuse_binding['sha256']),
                        mock.patch.object(self.runtime, 'seed_context', return_value=(self.work, self.original, self.base, {'artifact': self.artifact}, None)),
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
        self.manifest['runtime_files']['m3_normalizer_minimal_edits.py'] = 'f' * 64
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
        self.prepared['explicit_binary_record']['sha256'] = changed_record
        self.rebind()
        with self.assertRaisesRegex(ValueError, 'Build/commit/mirror'):
            self.verify()

    def test_frozen_proof_path_cannot_escape_bundle(self):
        self.prepared['proof_inputs']['commit_proof']['frozen_path'] = '../commit.json'
        self.rebind()
        with self.assertRaisesRegex(ValueError, 'Frozen binary proof'):
            self.verify()

    def test_seed_artifact_or_historical_helper_substitution_fails(self):
        original = copy.deepcopy(self.manifest)
        self.manifest['seed_artifact'] = dict(self.artifact, logical_bytes=11)
        self.rebind()
        with self.assertRaisesRegex(ValueError, 'Seed source'):
            self.verify()
        self.manifest = original
        self.rebind()
        (self.reuse / capture.prep.OLD_FILES[0]).write_bytes(b'changed historical helper')
        with self.assertRaisesRegex(ValueError, 'seed member changed'):
            self.verify()


@unittest.skipUnless(os.name == 'posix', 'real source modes and owned path fixture require POSIX')
class CaptureMutationTest(unittest.TestCase):
    """Raw replay is real; the registration/loader have independent tests above.

    In the capture-copy smoke case only the already-checked registration context, loader,
    live-process scan and final copying are stubbed. No oracle or source/cache check is stubbed.
    """
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(dir=Path.home())
        self.addCleanup(self.temporary.cleanup)
        self.area = Path(self.temporary.name).resolve()
        self.fixture = edit_fixtures.MinimalEditsTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.namespace = self.area / 'cases'
        self.work = self.area / 'work'
        self.evidence = self.work / 'results/skywalker-m3-normalizer-minimal-edits/fixture'
        self.frozen = self.evidence / 'frozen'
        self.frozen.mkdir(parents=True)
        self.patches = {}
        self.source_bytes = {}
        for kind in edits.PATCHES:
            old, new = (kind + ' old\n').encode(), (kind + ' meaningful new\n').encode()
            self.source_bytes[kind] = (old, new)
            self.patches[kind] = dict(edits.PATCHES[kind], path=kind + '.go', before='old', after='meaningful new',
                base_bytes=len(old), edited_bytes=len(new), base_sha256=edit_fixtures.digest(old),
                edited_sha256=edit_fixtures.digest(new))
        patcher = mock.patch.dict(edits.PATCHES, self.patches)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.manifest = None
        self.results = {}
        self.make_case('local-upstream')

    def make_case(self, case, oracle=None):
        kind, arm = edits.case_parts(case)
        self.root = self.namespace / case
        self.fixture.root = self.root
        result = self.fixture.complete_case(kind, self.manifest, arm, oracle)
        recorded = edits.read(self.root / 'manifest.json')
        if self.manifest is None:
            self.manifest = recorded['manifest']
            self.manifest.update(namespace=str(self.namespace), runtime_files=edits.runtime_hashes(), cases=list(edits.CASES),
                candidate={'binary': '/fake/candidate', 'binary_sha256': 'b' * 64})
            for name in edits.FILES:
                shutil.copyfile(RUNTIME / name, self.frozen / name)
            source_inventory = self.frozen / 'original-source-inventory.json'
            shutil.copyfile(self.root / 'inventories/original-source.json', source_inventory)
            self.manifest['base_command']['inventory'] = str(source_inventory)
            put(self.frozen / 'registration.json', self.manifest)
            put(self.frozen / 'bundle-sha256.json', {'files': {
                path.name: edits.sha(path) for path in self.frozen.iterdir() if path.is_file()}})
        self.base = self.manifest['base_command']
        selected = self.manifest['upstream'] if arm == 'upstream' else self.manifest['candidate']
        commands = {name: edits.phase_command(self.base, self.root, arm, name, selected['binary']) for name in edits.PHASES}
        recorded.update(manifest=self.manifest, commands=commands,
            registration={'path': str(self.frozen / 'registration.json'), 'sha256': edits.sha(self.frozen / 'registration.json')})
        put(self.root / 'manifest.json', recorded)
        source = self.root / 'source'
        source.mkdir()
        for name, patch in self.patches.items():
            (source / patch['path']).write_bytes(self.source_bytes[name][name == kind])
            (source / patch['path']).chmod(0o444)
        source_id = edits.helpers().workload_cache.identity(source)
        put(self.root / 'inventories/source-view.json', source_id)
        for name in ('base', 'user', 'tmp', 'repo-cache', 'repo-contents', 'disk-cache'):
            (self.root / name).mkdir()
        cache_ids = edits.reuse.cache_identity(self.root)
        for phase in edits.PHASES:
            put(self.root / phase / 'source-view.json', source_id)
            put(self.root / phase / 'cache-identities.json', cache_ids)
        operations = ['admission', 'owned_source_copy', 'baseline_seed_copy']
        operations.extend(phase + suffix for phase in edits.PHASES for suffix in ('_native', '_oracles'))
        operations.append('shutdown_and_retirement_tail')
        result.update(manifest_sha256=edits.manifest_digest(self.manifest), qualification='M3_HOLD',
            performance_claim=False, checks_passed=True, cleanup_passed=True,
            lifecycle={'wall_seconds': 2, 'harness_process_cpu_seconds': 0.25},
            costs=[{'operation': name, 'start_ns': i * 100_000_000, 'end_ns': (i + 1) * 100_000_000, 'seconds': 0.1}
                   for i, name in enumerate(operations)])
        self.fixture.reseal(result)
        self.result = result
        self.results[case] = result
        return result

    def assess(self, case='local-upstream'):
        return capture.assess(self.namespace / case, case, self.manifest, self.base, self.frozen, edits)

    def mutate(self, relative, operation):
        path = self.root / relative
        value = edits.read(path)
        operation(value)
        put(path, value)
        self.fixture.reseal(self.result)

    def test_actual_capture_retains_six_later_binaries_and_no_baseline_read(self):
        with mock.patch.object(capture.prep, 'WORK', self.work), \
                mock.patch.object(capture, 'load_runtime', return_value=edits), \
                mock.patch.object(capture, 'verify_registration', return_value=(self.manifest, self.base, None, None)), \
                mock.patch.object(capture.common, 'require_stopped'), \
                mock.patch.object(capture.common, 'preserve') as preserve, \
                mock.patch.object(edits.edits.subprocess, 'run', side_effect=AssertionError('must not execute behavior')):
            capture.capture(self.evidence, edits.sha(self.frozen / 'bundle-sha256.json'), 'local-upstream')
        self.assertEqual(preserve.call_count, 1)
        _, files, assessment, _, _, _, _ = preserve.call_args.args
        self.assertEqual(assessment['status'], edits.PASS)
        paths = {path.as_posix() for _, path in files}
        for phase in edits.PHASES:
            for label, basename in edits.BASENAMES.items():
                output = 'run/' + phase + '/executables/' + basename
                self.assertEqual(output in paths, phase != edits.PHASES[0])
                self.assertEqual(assessment['artifacts'][phase][label]['file'],
                                 None if phase == edits.PHASES[0] else output)
        self.assertEqual(assessment['materialization'][edits.PHASES[0]]['categories'][edits.NORMALIZER], 'cached_absent')
        self.assertTrue(all(source.is_file() for source, _ in files))

    def test_six_successful_cases_require_fresh_two_upstream_seal(self):
        self.make_case('shared-upstream')
        oracle = self.area / 'upstream-oracle.json'
        edits.seal_upstream(self.manifest, oracle)
        binding = {'path': str(oracle), 'sha256': edits.sha(oracle)}
        for kind in edits.PATCHES:
            for arm in ('candidate', 'candidate_action_paging_zero'):
                case = kind + '-' + arm
                self.make_case(case, binding)
                self.assertEqual(self.assess(case)['status'], edits.PASS)
        for case in ('local-upstream', 'shared-upstream'):
            self.assertEqual(self.assess(case)['status'], edits.PASS)
        self.assertEqual(len(self.results), 6)

    def test_retrieval_cost_cannot_be_omitted_misnamed_overlapped_or_negative(self):
        original = copy.deepcopy(self.result['costs'])
        for fault in ('omitted', 'name', 'overlap', 'seconds'):
            costs = copy.deepcopy(original)
            index = next(i for i, row in enumerate(costs) if row['operation'] == edits.PHASES[1] + '_native')
            if fault == 'omitted':
                costs.pop(index)
            elif fault == 'name':
                costs[index]['operation'] = 'unclassified'
            elif fault == 'overlap':
                costs[index]['start_ns'] -= 1
            else:
                costs[index]['seconds'] = -1
            self.result['costs'] = costs
            self.fixture.reseal(self.result)
            with self.subTest(fault=fault), self.assertRaisesRegex(ValueError, 'charged preparation/retrieval'):
                self.assess()

    def test_resealed_false_minimal_absence_cannot_be_promoted(self):
        self.mutate(edits.PHASES[0] + '/after-artifact-lstat.json',
            lambda rows: rows[edits.NORMALIZER].update(allocated_bytes=4096))
        with self.assertRaisesRegex(ValueError, 'fake physical absence'):
            self.assess()

    def test_wrong_retrieval_daemon_and_behavior_process_binding_fail(self):
        path = self.root / edits.PHASES[1] / 'native-result.json'
        original = edits.read(path)
        self.mutate(edits.PHASES[1] + '/native-result.json',
            lambda row: row['instance']['servers'][0].update(start_ticks=999))
        with self.assertRaisesRegex(ValueError, 'daemon'):
            self.assess()
        put(path, original)
        self.mutate(edits.PHASES[1] + '/behavior/normalizer-process.json', lambda row: row.update(argv=['/unbound/executable']))
        with self.assertRaisesRegex(ValueError, 'behavior process evidence'):
            self.assess()

    def test_source_mutation_and_replaced_cache_directory_fail_capture(self):
        source = self.root / 'source/local.go'
        source.chmod(0o644)
        original = source.read_bytes()
        source.write_bytes(b'unregistered change')
        source.chmod(0o444)
        with self.assertRaisesRegex(ValueError, 'Owned final source bytes'):
            self.assess()
        source.chmod(0o644)
        source.write_bytes(original)
        source.chmod(0o444)
        old = self.root / 'disk-cache'
        old.rename(self.root / 'old-cache')
        old.mkdir()
        with self.assertRaisesRegex(ValueError, 'cache/output directories were replaced'):
            self.assess()

    def test_partial_failure_is_preserved_without_oracle_pass(self):
        self.result.update(status='FAILED_OR_INCOMPLETE', checks_passed=False, error='fixture native failure')
        self.fixture.reseal(self.result)
        with mock.patch.object(edits, 'verify_case', side_effect=AssertionError('must not replay partial as pass')):
            actual = self.assess()
        self.assertEqual(actual['status'], 'FAILED_OR_INCOMPLETE')
        self.result['status'] = edits.PASS
        self.fixture.reseal(self.result)
        with self.assertRaisesRegex(ValueError, 'Inconsistent passing result'):
            self.assess()


if __name__ == '__main__':
    unittest.main()


