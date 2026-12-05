"""Capture-only fixtures: never execute a native command or registered cohort."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import capture_normalizer_f862_v3 as cold
import capture_normalizer_warm_f862_v1 as warm


class CaptureTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_stable_copy_preserves_bytes_and_does_not_overwrite(self):
        source, target = self.root / "source", self.root / "target"
        source.write_bytes(b"original evidence")
        row = cold.stable_copy(source, target)
        self.assertEqual(target.read_bytes(), source.read_bytes())
        self.assertEqual(row["sha256"], hashlib.sha256(source.read_bytes()).hexdigest())
        source.write_bytes(b"changed evidence")
        with self.assertRaises(FileExistsError):
            cold.stable_copy(source, target)
        self.assertEqual(target.read_bytes(), b"original evidence")

    def test_source_mutation_during_copy_is_detected(self):
        source, target = self.root / "source", self.root / "target"
        source.write_bytes(b"original evidence")
        original_copy = cold.shutil.copyfileobj
        def mutate(original, copied, length):
            original_copy(original, copied, length)
            source.write_bytes(b"new data")
        with mock.patch.object(cold.shutil, "copyfileobj", side_effect=mutate):
            with self.assertRaisesRegex(ValueError, "changed during capture"):
                cold.stable_copy(source, target)

    def test_frozen_bundle_missing_changed_and_extra_members_rejected(self):
        frozen = self.root / "frozen"
        frozen.mkdir()
        source = frozen / "member"
        source.write_bytes(b"frozen")
        cold.dump(frozen / "bundle-sha256.json", {"files": {"member": cold.sha(source)}})
        index_sha = cold.sha(frozen / "bundle-sha256.json")
        cold.verify_bundle(frozen, index_sha)
        for mutation in ("changed", "missing", "extra"):
            if mutation == "changed":
                source.write_bytes(b"changed")
            elif mutation == "missing":
                source.unlink()
            else:
                (frozen / "extra").write_bytes(b"extra")
            with self.assertRaises((ValueError, FileNotFoundError)):
                cold.verify_bundle(frozen, index_sha)
            source.write_bytes(b"frozen")
            (frozen / "extra").unlink(missing_ok=True)

    def test_missing_cold_completion_creates_no_capture(self):
        registration = self.root / "results/skywalker-m3-normalizer/f862b1ba-v3"
        frozen = registration / "frozen"
        frozen.mkdir(parents=True)
        native = self.root / "native"
        (native / "candidate").mkdir(parents=True)
        cold.dump(frozen / "candidate-prepared.json", {"run_root": str(native / "candidate")})
        with mock.patch.object(cold, "NAMESPACE", native), mock.patch.object(cold.sys, "platform", "linux"), \
             mock.patch.object(cold, "verify_bundle"):
            with self.assertRaises(FileNotFoundError):
                cold.capture("candidate", self.root)
        self.assertFalse((registration / "candidate-capture").exists())

    def warm_fixture(self):
        registration = self.root / "results/skywalker-m3-normalizer-warm/f862b1ba-v1"
        frozen = registration / "frozen"
        frozen.mkdir(parents=True)
        native = self.root / "native"
        root = native / "upstream-minimal"
        root.mkdir(parents=True)
        spec = {"workspace": "_main", "output": "bazel-out/bin/normalize_cmd",
            "sha256": hashlib.sha256(b"existing").hexdigest(), "logical_bytes": len(b"existing")}
        manifest = {"case": "upstream-minimal", "mode": "minimal", "run_root": str(root), "seed_artifact": spec}
        cold.dump(frozen / "upstream-minimal.json", manifest)
        cold.dump(root / "manifest.json", {"prepared": manifest})
        cold.dump(root / "result.json", {"case": manifest["case"], "status": "FAILED_OR_INCOMPLETE", "error": "fixture"})
        binary = root / "base/execroot/_main/bazel-out/bin/normalize_cmd"
        binary.parent.mkdir(parents=True)
        binary.write_bytes(b"existing")
        return registration, native, root, binary, manifest

    def test_warm_failure_without_physical_observation_never_reads_executable(self):
        registration, native, root, binary, _ = self.warm_fixture()
        original_sha = cold.sha
        def guard(path):
            self.assertNotEqual(Path(path), binary)
            return original_sha(path)
        with mock.patch.object(warm, "NAMESPACE", native), mock.patch.object(cold.sys, "platform", "linux"), \
             mock.patch.object(cold, "verify_bundle"), mock.patch.object(cold, "require_stopped"), \
             mock.patch.object(cold, "sha", side_effect=guard), mock.patch.object(cold, "preserve") as preserve:
            warm.capture("upstream-minimal", self.root)
        assessment = preserve.call_args.args[2]
        self.assertIsNone(assessment["artifact"])
        self.assertEqual(assessment["status"], "FAILED_OR_INCOMPLETE")
        self.assertNotIn(binary, [source for source, _ in preserve.call_args.args[1]])

    def test_warm_historical_absence_survives_later_materialized_artifact_capture(self):
        _, native, root, binary, _ = self.warm_fixture()
        (root / "initial").mkdir()
        observation = {"present": False, "kind": "absent", "logical_bytes": 0, "allocated_bytes": 0}
        cold.dump(root / "initial/physical-artifact-observation.json", observation)
        with mock.patch.object(warm, "NAMESPACE", native), mock.patch.object(cold.sys, "platform", "linux"), \
             mock.patch.object(cold, "verify_bundle"), mock.patch.object(cold, "require_stopped"), \
             mock.patch.object(cold, "preserve") as preserve:
            warm.capture("upstream-minimal", self.root)
        assessment = preserve.call_args.args[2]
        self.assertEqual(assessment["physical_observations"]["initial"], observation)
        self.assertTrue(assessment["artifact"]["matches_seed"])
        self.assertEqual(assessment["status"], "FAILED_OR_INCOMPLETE")
        self.assertIn(binary, [source for source, _ in preserve.call_args.args[1]])

    def test_inconsistent_warm_pass_is_rejected(self):
        _, native, root, _, _ = self.warm_fixture()
        result_path = root / "result.json"
        result_path.unlink()
        cold.dump(result_path, {"case": "upstream-minimal", "status": "TOPLEVEL_MATERIALIZATION_CAPABILITY_PASS",
            "checks_passed": False})
        with mock.patch.object(warm, "NAMESPACE", native), mock.patch.object(cold.sys, "platform", "linux"), \
             mock.patch.object(cold, "verify_bundle"), mock.patch.object(cold, "require_stopped"), \
             mock.patch.object(cold, "preserve") as preserve:
            with self.assertRaisesRegex(ValueError, "inconsistent warm pass"):
                warm.capture("upstream-minimal", self.root)
        preserve.assert_not_called()


if __name__ == "__main__":
    unittest.main()
