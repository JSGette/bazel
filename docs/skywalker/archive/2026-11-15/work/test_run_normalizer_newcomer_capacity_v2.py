"""Pure protocol tests: real file/hash/bundle checks, never a native invocation.

The subprocess boundary alone is mocked. Fixture-only pinned constants and the
owned namespace are rebound to a temporary directory; no real evidence is changed.
"""
from copy import deepcopy
import json
from pathlib import Path
import shutil
from types import SimpleNamespace
import unittest
from unittest import mock
import tempfile

import run_normalizer_newcomer_capacity_v2 as runner


WORK = Path(__file__).resolve().parent
CASES = [f"{arm}-{mode}" for arm in
         ("upstream", "candidate", "candidate_action_paging_zero")
         for mode in ("minimal", "toplevel")]


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, sort_keys=True) + "\n", encoding="utf-8")


def seal(root):
    path = root / "bundle-sha256.json"
    write(path, {"files": {p.relative_to(root).as_posix(): runner.common.sha(p)
                           for p in sorted(root.rglob("*")) if p.is_file() and p != path}})
    return runner.common.sha(path)


class Fixture:
    def __init__(self, root):
        self.work = root / "work"
        self.namespace = root / "owned"
        self.work.mkdir()
        for name in runner.HELPERS:
            shutil.copyfile(WORK / name, self.work / name)
        # The old matrix has its own unchanged helper, not the new recovery runner.
        (self.work / "old-matrix.py").write_bytes(b"# immutable fixture matrix helper\n")
        self.old, self.new = runner.locations(self.work)
        self.binary = root / "never-executed-binary"
        self.binary.write_bytes(b"synthetic binary bytes; never execute\n")
        self.artifact = root / "never-executed-output"
        self.artifact.write_bytes(b"synthetic normalizer bytes; never execute\n")
        self.executable_sha = runner.common.sha(self.artifact)
        self.registrations, self.bundles = {}, {}
        for evidence, name in ((self.old, runner.OLD_NAME), (self.new, runner.NEW_NAME)):
            frozen = evidence / "frozen"
            frozen.mkdir(parents=True)
            proof = frozen / "candidate-binary.json"
            write(proof, {"revision": "fixture-revision", "binary": str(self.binary),
                          "binary_sha256": runner.common.sha(self.binary)})
            manifest = {"namespace": str(self.namespace / name), "cases": CASES,
                        "candidate": {"binary": str(self.binary),
                                      "binary_sha256": runner.common.sha(self.binary),
                                      "revision": "fixture-revision", "provenance": runner.pin(proof)},
                        "seed_bundle": {"path": "/immutable/seed", "sha256": "seed-pin"},
                        "runtime_files": {"fixture.py": "runtime-pin"},
                        "base_command": {"argv": ["build", "//fixture:normalize_cmd"]},
                        "qualification": "M3_HOLD", "performance_claim": False}
            write(frozen / "registration.json", manifest)
            (frozen / "m3_normalizer_newcomer.py").write_bytes(b"# fixture runtime; never execute\n")
            self.registrations[name] = runner.common.sha(frozen / "registration.json")
            self.bundles[name] = seal(frozen)
        old_helpers = {name: runner.pin(self.work / name)
                       for name in ("old-matrix.py", *runner.HELPERS[1:])}
        self.matrix_path = self.old / "matrix-from-0.json"
        write(self.matrix_path, {"cases": CASES, "attempts_each": 1,
              "bundle_sha256": self.bundles[runner.OLD_NAME],
              "registration_sha256": self.registrations[runner.OLD_NAME], "helpers": old_helpers})
        self.matrix_sha = runner.common.sha(self.matrix_path)
        for case in CASES:
            write(self.old / (case + "-command.json"), {
                "case": case, "matrix_registration_sha256": self.matrix_sha,
                "argv": runner.runtime_command(self.old, self.registrations[runner.OLD_NAME], case),
                "runner_returncode": 1 if case == runner.CASE else 0,
                "capture_returncode": 1 if case == runner.CASE else 0})
            if case != runner.CASE:
                self.capture(self.old, case, self.bundles[runner.OLD_NAME])
        self.observation_path = self.old / "prelaunch-capacity-observation.json"
        write(self.observation_path, {
            "case": runner.CASE, "status": "PRELAUNCH_CAPACITY_GUARD_REJECTED",
            "command_sha256": runner.common.sha(self.old / (runner.CASE + "-command.json")),
            "matrix_sha256": self.matrix_sha,
            "runtime_sha256": runner.common.sha(self.old / "frozen/m3_normalizer_newcomer.py"),
            "native_invocation_started": False, "case_root_absent_when_recorded": True,
            "capture_root_absent_when_recorded": True})
        self.pins = {
            "NAMESPACE": self.namespace, "EXECUTABLE_SHA": self.executable_sha,
            "OLD_BUNDLE": self.bundles[runner.OLD_NAME], "NEW_BUNDLE": self.bundles[runner.NEW_NAME],
            "OLD_REGISTRATION": self.registrations[runner.OLD_NAME],
            "NEW_REGISTRATION": self.registrations[runner.NEW_NAME],
            "OLD_MATRIX": self.matrix_sha, "OBSERVATION": runner.common.sha(self.observation_path)}
        self.calls = []

    def capture(self, evidence, case, bundle):
        directory = evidence / (case + "-capture")
        directory.mkdir()
        for name in runner.HELPERS[1:]:
            shutil.copyfile(self.work / name, directory / name)
        (directory / "registration").mkdir()
        shutil.copyfile(evidence / "frozen/registration.json", directory / "registration/registration.json")
        shutil.copyfile(self.artifact, directory / "normalizer")
        write(directory / "assessment.json", {
            "case": case, "status": "NORMALIZER_NEWCOMER_CAPABILITY_PASS",
            "performance_claim": False, "qualification": "M3_HOLD",
            "frozen_bundle_sha256": bundle,
            "artifacts": {"newcomer": {"sha256": self.executable_sha}}})
        self.reseal_capture(directory)

    @staticmethod
    def reseal_capture(directory):
        write(directory / "capture.json", {
            "assessment_sha256": runner.common.sha(directory / "assessment.json"),
            "files": {p.relative_to(directory).as_posix(): {
                "bytes": p.stat().st_size, "sha256": runner.common.sha(p)}
                for p in directory.rglob("*")
                if p.is_file() and p.name not in ("capture.json", "assessment.json")}})

    def register(self):
        self.plan = runner.register(self.work)
        self.plan_path = self.new / "recovery-registration.json"
        self.plan_sha = runner.common.sha(self.plan_path)
        return self.plan

    def subprocess(self, command, *, stdout, stderr):
        self.calls.append(command)
        stdout.write("synthetic subprocess observation; no workload executed\n")
        if len(self.calls) == 2:
            self.capture(self.new, runner.CASE, runner.NEW_BUNDLE)
        return SimpleNamespace(returncode=0)

    def run(self, effect=None):
        with mock.patch.object(runner.subprocess, "run", side_effect=effect or self.subprocess):
            return runner.execute(self.work, self.plan_sha)


class CapacityRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.fixture = Fixture(Path(self.temporary.name))
        patch = mock.patch.multiple(runner, **self.fixture.pins)
        patch.start()
        self.addCleanup(patch.stop)

    def test_success_runs_only_missing_cell_and_preserves_partial_original_scope(self):
        f = self.fixture
        plan = f.register()
        self.assertEqual(len(plan["previous"]["passed"]), 5)
        self.assertFalse(plan["previous"]["original_matrix_promoted"])
        self.assertIn("no raw stderr", plan["previous"]["admission_evidence_kind"])
        result = f.run()
        self.assertEqual(result["status"], "REGISTERED_NEWCOMER_SINGLE_CELL_PASS")
        self.assertEqual(f.calls, [plan["argv"], plan["capture_argv"]])
        self.assertEqual(result["qualification"], "M3_HOLD")
        self.assertFalse(result["performance_claim"])
        self.assertEqual(set(result["logs"]), {"runner", "capture"})
        self.assertEqual(runner.common.read(f.new / "recovery-result.json"), result)
        self.assertEqual(runner.common.sha(f.matrix_path), f.matrix_sha)
        self.assertEqual(runner.common.sha(f.observation_path), runner.OBSERVATION)
        self.assertFalse((f.namespace / runner.OLD_NAME / runner.CASE).exists())

    def test_compatibility_allows_only_namespace_and_identical_proof_path(self):
        f = self.fixture
        old = runner.common.read(f.old / "frozen/registration.json")
        new = runner.common.read(f.new / "frozen/registration.json")
        runner.compatible(old, new)
        changes = [
            lambda value: value["seed_bundle"].update(sha256="other-seed"),
            lambda value: value["candidate"].update(binary_sha256="other-binary"),
            lambda value: value["candidate"]["provenance"].update(sha256="other-proof"),
            lambda value: value["runtime_files"].update({"fixture.py": "other-runtime"}),
            lambda value: value["base_command"]["argv"].append("--remote_cache=other"),
            lambda value: value.update(namespace=str(f.namespace / "other")),
            lambda value: value.update(performance_claim=True),
        ]
        for change in changes:
            with self.subTest(change=changes.index(change)):
                mutated = deepcopy(new)
                change(mutated)
                with self.assertRaises(ValueError):
                    runner.compatible(old, mutated)

    def test_changed_proof_path_is_rejected_even_when_its_bytes_match(self):
        f = self.fixture
        source = f.new / "frozen/candidate-binary.json"
        alternate = f.new / "frozen/alternate-proof.json"
        shutil.copyfile(source, alternate)
        registration = f.new / "frozen/registration.json"
        value = runner.common.read(registration)
        value["candidate"]["provenance"]["path"] = str(alternate)
        write(registration, value)
        with mock.patch.multiple(runner, NEW_REGISTRATION=runner.common.sha(registration),
                                 NEW_BUNDLE=seal(f.new / "frozen")):
            with self.assertRaisesRegex(ValueError, "candidate proof path"):
                runner.register(f.work)

    def test_actual_binary_mutation_rejected(self):
        f = self.fixture
        f.binary.write_bytes(b"changed binary\n")
        with self.assertRaisesRegex(ValueError, "candidate binary changed"):
            runner.register(f.work)

    def test_original_observation_bytes_cannot_be_resealed_by_the_attempt(self):
        f = self.fixture
        value = runner.common.read(f.observation_path)
        value["native_invocation_started"] = True
        write(f.observation_path, value)
        with self.assertRaisesRegex(ValueError, "admission observation changed"):
            runner.register(f.work)

    def test_original_failed_command_argv_and_return_codes_are_checked(self):
        f = self.fixture
        path = f.old / (runner.CASE + "-command.json")
        original = runner.common.read(path)
        changes = [lambda row: row["argv"].append("--check"),
                   lambda row: row.update(runner_returncode=0),
                   lambda row: row.update(capture_returncode=0),
                   lambda row: row.update(matrix_registration_sha256="stale")]
        for change in changes:
            with self.subTest(change=changes.index(change)):
                row = deepcopy(original)
                change(row)
                write(path, row)
                with self.assertRaises(ValueError):
                    runner.register(f.work)
        write(path, original)

    def test_absence_of_old_failed_root_and_capture_is_mandatory(self):
        f = self.fixture
        for path in (f.namespace / runner.OLD_NAME / runner.CASE, f.old / (runner.CASE + "-capture")):
            with self.subTest(path=path):
                path.mkdir(parents=True)
                with self.assertRaisesRegex(ValueError, "no longer absent"):
                    runner.register(f.work)
                path.rmdir()

    def test_prior_helper_mutation_rejected_before_registration(self):
        f = self.fixture
        with (f.work / "capture_normalizer_newcomer.py").open("a", encoding="utf-8") as stream:
            stream.write("\n# changed helper\n")
        with self.assertRaisesRegex(ValueError, "pinned evidence changed"):
            runner.register(f.work)

    def test_prior_capture_bytes_and_resealed_helper_mutation_rejected(self):
        f = self.fixture
        directory = f.old / (CASES[0] + "-capture")
        path = directory / "capture_normalizer_newcomer.py"
        path.write_bytes(path.read_bytes() + b"\n# changed captured helper\n")
        with self.assertRaisesRegex(ValueError, "captured evidence changed"):
            runner.register(f.work)
        f.reseal_capture(directory)
        with self.assertRaisesRegex(ValueError, "capture helper changed"):
            runner.register(f.work)

    def test_registration_and_attempt_are_exclusive_even_without_a_case_root(self):
        f = self.fixture
        f.register()
        with self.assertRaises(FileExistsError):
            runner.register(f.work)
        def failed_launch(command, **kwargs):
            f.calls.append(command)
            raise OSError("synthetic pre-spawn failure")
        result = f.run(failed_launch)
        self.assertEqual(result["status"], "RECOVERY_ATTEMPT_FAILED")
        self.assertIn("synthetic pre-spawn failure", result["error"])
        self.assertFalse((f.namespace / runner.NEW_NAME).exists())
        with self.assertRaises(FileExistsError), mock.patch.object(runner.subprocess, "run") as launch:
            runner.execute(f.work, f.plan_sha)
        launch.assert_not_called()
        self.assertEqual(len(f.calls), 1)

    def test_modified_plan_argv_is_rejected_even_with_new_plan_hash(self):
        f = self.fixture
        f.register()
        plan = runner.common.read(f.plan_path)
        plan["argv"].append("--check")
        write(f.plan_path, plan)
        with mock.patch.object(runner.subprocess, "run") as launch:
            with self.assertRaisesRegex(ValueError, "recovery registration changed"):
                runner.execute(f.work, runner.common.sha(f.plan_path))
        launch.assert_not_called()
        self.assertFalse((f.new / "recovery-attempt.json").exists())

    def test_runner_nonzero_still_captures_then_records_failure(self):
        f = self.fixture
        f.register()
        def fail(command, **kwargs):
            result = f.subprocess(command, **kwargs)
            return SimpleNamespace(returncode=1) if len(f.calls) == 1 else result
        result = f.run(fail)
        self.assertEqual(len(f.calls), 2)
        self.assertEqual(result["runner_returncode"], 1)
        self.assertEqual(result["capture_returncode"], 0)
        self.assertEqual(result["status"], "RECOVERY_ATTEMPT_FAILED")
        self.assertIn("recovery cell failed", result["error"])

    def test_capture_nonzero_is_not_a_passing_recovery(self):
        f = self.fixture
        f.register()
        def fail(command, **kwargs):
            result = f.subprocess(command, **kwargs)
            return SimpleNamespace(returncode=1) if len(f.calls) == 2 else result
        result = f.run(fail)
        self.assertEqual(result["capture_returncode"], 1)
        self.assertEqual(result["status"], "RECOVERY_ATTEMPT_FAILED")

    def test_helper_drift_after_runner_blocks_capture_and_failure_is_sealed(self):
        f = self.fixture
        f.register()
        def drift(command, **kwargs):
            result = f.subprocess(command, **kwargs)
            with (f.work / runner.HELPERS[0]).open("a", encoding="utf-8") as stream:
                stream.write("\n# drift during runner\n")
            return result
        result = f.run(drift)
        self.assertEqual(len(f.calls), 1)
        self.assertIsNone(result["capture_returncode"])
        self.assertEqual(result["status"], "RECOVERY_ATTEMPT_FAILED")
        self.assertIn("pinned evidence changed", result["final_pin_error"])
        self.assertTrue((f.new / "recovery-attempt.json").exists())

    def test_helper_drift_during_capture_cannot_produce_success(self):
        f = self.fixture
        f.register()
        def drift(command, **kwargs):
            result = f.subprocess(command, **kwargs)
            if len(f.calls) == 2:
                with (f.work / runner.HELPERS[0]).open("a", encoding="utf-8") as stream:
                    stream.write("\n# drift during capture\n")
            return result
        result = f.run(drift)
        self.assertEqual(len(f.calls), 2)
        self.assertEqual(result["status"], "RECOVERY_ATTEMPT_FAILED")
        self.assertIn("final_pin_error", result)

    def test_final_plan_byte_drift_downgrades_otherwise_passing_capture(self):
        f = self.fixture
        f.register()
        def drift(command, **kwargs):
            result = f.subprocess(command, **kwargs)
            if len(f.calls) == 2:
                # Semantic JSON is unchanged; only the explicit final byte pin catches this.
                with f.plan_path.open("a", encoding="utf-8") as stream:
                    stream.write("\n")
            return result
        result = f.run(drift)
        self.assertEqual(result["status"], "RECOVERY_ATTEMPT_FAILED")
        self.assertIn("finalization", result["final_pin_error"])

    def test_new_capture_wrong_executable_rejected_even_with_coordinated_index(self):
        f = self.fixture
        f.register()
        def wrong(command, **kwargs):
            result = f.subprocess(command, **kwargs)
            if len(f.calls) == 2:
                directory = f.new / (runner.CASE + "-capture")
                path = directory / "assessment.json"
                row = runner.common.read(path)
                row["artifacts"]["newcomer"]["sha256"] = "wrong-normalizer"
                write(path, row)
                f.reseal_capture(directory)
            return result
        result = f.run(wrong)
        self.assertEqual(result["status"], "RECOVERY_ATTEMPT_FAILED")
        self.assertIn("exact passing evidence", result["error"])

    def test_registration_helper_closure_cannot_drop_a_pin(self):
        f = self.fixture
        plan = f.register()
        plan["helpers"].pop(runner.HELPERS[0])
        with self.assertRaisesRegex(ValueError, "helper closure"):
            runner.verify_pins(f.work, plan)

    def test_completed_receipt_replays_readonly_without_invoking_capture(self):
        f = self.fixture
        plan = f.register()
        result = f.run()
        with mock.patch.object(runner.subprocess, "run") as launch:
            self.assertEqual(runner.verified_result(f.work), (plan, result))
        launch.assert_not_called()

    def test_receipt_replay_rejects_attempt_result_log_and_capture_pin_mutations(self):
        f = self.fixture
        f.register()
        f.run()
        attempt = f.new / "recovery-attempt.json"
        result = f.new / "recovery-result.json"
        changes = [
            (attempt, lambda row: row.update(attempt=2)),
            (attempt, lambda row: row.update(recovery_registration_sha256="stale")),
            (result, lambda row: row.update(runner_returncode=1)),
            (result, lambda row: row.update(final_pin_error="drift")),
            (result, lambda row: row["logs"].pop("runner")),
            (result, lambda row: row["logs"]["runner"].update(sha256="wrong-log")),
            (result, lambda row: row["logs"]["capture"].update(path="other-log")),
            (result, lambda row: row["capture"].update(sha256="wrong-capture")),
            (result, lambda row: row["assessment"].update(sha256="wrong-assessment")),
        ]
        for index, (path, change) in enumerate(changes):
            with self.subTest(change=index):
                original = runner.common.read(path)
                mutated = deepcopy(original)
                change(mutated)
                write(path, mutated)
                with self.assertRaises(ValueError):
                    runner.verified_result(f.work)
                write(path, original)

    def test_receipt_replay_rejects_any_additional_registered_case_root_or_capture(self):
        f = self.fixture
        f.register()
        f.run()
        for case in CASES[:-1]:
            for path in (f.namespace / runner.NEW_NAME / case, f.new / (case + "-capture")):
                with self.subTest(path=path):
                    path.mkdir(parents=True)
                    with self.assertRaisesRegex(ValueError, "additional native cases"):
                        runner.verified_result(f.work)
                    path.rmdir()

    def test_failed_receipt_remains_failed_in_readonly_replay(self):
        f = self.fixture
        plan = f.register()
        def fail(command, **kwargs):
            result = f.subprocess(command, **kwargs)
            return SimpleNamespace(returncode=1) if len(f.calls) == 2 else result
        result = f.run(fail)
        actual_plan, actual_result = runner.verified_result(f.work)
        self.assertEqual(actual_plan, plan)
        self.assertEqual(actual_result, result)
        self.assertEqual(actual_result["status"], "RECOVERY_ATTEMPT_FAILED")
        self.assertFalse(actual_plan["previous"]["original_matrix_promoted"])


if __name__ == "__main__":
    unittest.main()
