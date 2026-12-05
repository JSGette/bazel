"""Isolated provenance fixtures; no native process, real evidence, or benchmark is touched."""
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest import mock

import verify_wide_diagnostic_binding as binding


def dump(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, sort_keys=True))


def fixture(base):
    evidence, root = base / "evidence", base / "runs" / binding.ARM
    frozen, capture = evidence / "frozen", evidence / (binding.ARM + "-capture")
    frozen.mkdir(parents=True)
    root.mkdir(parents=True)
    binary = base / "validation-binary"
    binary.write_bytes(b"never executed")
    inventory = base / "workload-inventory.json"
    dump(inventory, {})
    commit = {"revision": "revision", "tree": "tree", "snapshot": "snapshot", "snapshot_manifest_sha256": "s" * 64}
    verification = {"revision": "revision", "substantive_source_mismatches": []}
    dump(base / "commit.json", commit)
    dump(base / "verification.json", verification)
    (base / "build.log").write_bytes(b"retained build log")
    record = dict(commit, binary=str(binary), binary_sha256=binding.digest(binary), binary_bytes=binary.stat().st_size)
    for field, path in (("build_log", base / "build.log"), ("commit_proof", base / "commit.json"),
                        ("source_verification", base / "verification.json")):
        record[field], record[field + "_sha256"] = str(path), binding.digest(path)
    dump(frozen / "provenance/candidate-binary.json", record)
    protocol = {"scope": "fixture"}
    dump(frozen / "protocol-registration.json", protocol)
    dump(frozen / "skywalker/docs/skywalker/benchmark-contract.json", {})
    for filename in binding.HELPERS.values():
        path = frozen / "skywalker/scripts/skywalker" / filename
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("# never imported or executed\n")
    (frozen / "capture_wide_diagnostics_v1.py").write_text("# fixture only\n")
    command = {"argv": [str(binary), "build"], "shutdown_argv": [str(binary), "shutdown"],
               "environment": {"TMPDIR": str(root / "tmp")}, "inventory": str(inventory),
               "inventory_sha256": binding.digest(inventory)}
    prepared = {"arm": binding.ARM, "status": "PREPARED_NOT_EXECUTED", "commands": [command],
        "run_root": str(root), "qualification": "M3_HOLD", "performance_claim": False,
        "capability_protocol": protocol, "protocol_sha256": binding.digest(frozen / "protocol-registration.json"),
        "contract_sha256": binding.digest(frozen / "skywalker/docs/skywalker/benchmark-contract.json"),
        "binary": str(binary), "binary_sha256": record["binary_sha256"], "build_timeout_seconds": 3600,
        "candidate_provenance_sha256": binding.digest(frozen / "provenance/candidate-binary.json"),
        "candidate_commit": "revision"}
    dump(frozen / (binding.ARM + "-prepared.json"), prepared)
    registration = {"arm": binding.ARM, "status": "PREPARED_NOT_EXECUTED", "namespace": str(root.parent),
        "qualification": "M3_HOLD", "performance_claim": False, "source_revision": "revision",
        "source_snapshot": "snapshot", "binary_record_sha256": prepared["candidate_provenance_sha256"]}
    dump(frozen / "registration.json", registration)
    targets, upstream, producers = {}, {}, {}
    for index in range(3):
        label, output = "//fixture:target%d" % index, "bazel-out/bin/executable%d" % index
        path = root / "base/execroot/_main" / output
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(bytes([index]) * 10)
        digest = binding.digest(path)
        targets[label] = {"argv": [str(path), "version"], "binary_sha256": digest, "status": "PASS",
            "returncode": 0, "binary_unchanged": True, "owned_home_tmp_cwd_unchanged": True}
        upstream[label] = {"file": "executables/" + path.name, "sha256": digest, "bytes": 10}
        producers[label] = {"output": output, "uncached_link_producers": 1,
            "output_digest": {"hash": digest, "hashFunctionName": "SHA-256", "sizeBytes": "10"}}
    dump(frozen / "provenance/v5-upstream-assessment.json", {"executables": upstream})
    members = {path.relative_to(frozen).as_posix(): binding.digest(path)
               for path in frozen.rglob("*") if path.is_file()}
    dump(frozen / "bundle-sha256.json", {"files": members})
    bundle_sha = binding.digest(frozen / "bundle-sha256.json")
    run = {"prepared": prepared, "registered": command, "binary_sha256": record["binary_sha256"],
        "build_timeout_seconds": 3600, "environment": command["environment"]}
    run.update({field: members["skywalker/scripts/skywalker/" + filename] for field, filename in binding.HELPERS.items()})
    dump(root / "manifest.json", run)
    oracle = {"status": "PASS", "targets": targets, "producer": {"targets": producers}, "all_executables_unchanged": True}
    result = {"argv": command["argv"], "status": "CAPABILITY_PROBE_PASS", "returncode": 0, "timed_out": False,
        "shutdown_returncode": 0, "inputs_unchanged": True, "binary_unchanged": True,
        "bep": {"complete": True, "success": True}, "output_oracle": oracle}
    dump(root / "result.json", result)
    dump(root / "shutdown/result.json", {"argv": command["shutdown_argv"], "returncode": 0, "timed_out": False})
    dump(root / "wide-three-behavior/result.json", oracle)
    dump(root / "sources-before.json", {})
    dump(root / "sources-after.json", {})
    registered = {"arm": binding.ARM, "status": "REGISTERED_CAPABILITY_PASS", "runner_returncode": 0,
        "frozen_bundle_unchanged": True, "workload_status": result["status"],
        "workload_result_sha256": binding.digest(root / "result.json"), "activation": {"status": "PASS"}}
    admission = {"arm": binding.ARM, "bundle_sha256": bundle_sha,
        "manifest_sha256": members[binding.ARM + "-prepared.json"], "free_disk_bytes": 40 * 1024**3,
        "memory_available_bytes": 6 * 1024**3, "concurrent_native_build_clients_observed": [],
        "qualification": "M3_HOLD", "performance_claim": False}
    files = {"run/" + path.relative_to(root).as_posix(): path for path in root.rglob("*.json")}
    for suffix, data in (("registered-result.json", registered), ("resource-admission.json", admission)):
        name = binding.ARM + "-" + suffix
        dump(evidence / name, data)
        files[name] = evidence / name
    for row in targets.values():
        path = Path(row["argv"][0])
        files["executables/" + path.name] = path
    captured = {}
    for name, source in files.items():
        target = capture / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        captured[name] = {"source": str(source), "sha256": binding.digest(target), "bytes": target.stat().st_size}
    assessment = {"status": "EXACT_OUTPUTS_AND_BOUNDED_DIAGNOSTICS_PASS", "arm": binding.ARM,
        "bundle_sha256": bundle_sha, "source_revision": "revision", "source_snapshot": "snapshot",
        "registered_status": registered["status"], "returncode": 0, "activation": registered["activation"],
        "output_oracle": oracle, "exact_output_equality": True, "executables": upstream,
        "upstream_assessment_sha256": members["provenance/v5-upstream-assessment.json"],
        "qualification": "M3_HOLD", "performance_claim": False}
    dump(capture / "assessment.json", assessment)
    dump(capture / "capture.json", {"files": captured, "assessment_sha256": binding.digest(capture / "assessment.json"),
                                    "script_sha256": members["capture_wide_diagnostics_v1.py"]})
    return evidence, bundle_sha


def alter_member(evidence, name, mutate):
    capture = evidence / (binding.ARM + "-capture")
    index = binding.read(capture / "capture.json")
    path = capture / name
    data = binding.read(path)
    mutate(data)
    dump(path, data)
    dump(Path(index["files"][name]["source"]), data)
    index["files"][name].update(sha256=binding.digest(path), bytes=path.stat().st_size)
    dump(capture / "capture.json", index)


class BindingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name).resolve()
        self.evidence, self.sha = fixture(self.base)
        patcher = mock.patch.object(binding, "no_live_owner", return_value=[])
        patcher.start()
        self.addCleanup(patcher.stop)

    def check(self):
        return binding.assess(self.evidence, self.sha)

    def test_exact_fixture_binds_without_writing(self):
        result = self.check()
        self.assertEqual(result["status"], "RUN_BINDING_PASS")
        self.assertEqual(result["bundle_sha256"], self.sha)
        self.assertFalse(result["performance_claim"])
        self.assertFalse((self.evidence / "run-binding.json").exists())

    def test_self_consistent_stale_run_manifest_rejected(self):
        alter_member(self.evidence, "run/manifest.json", lambda row: row["prepared"].update(run_root="/old-run"))
        with self.assertRaisesRegex(ValueError, "different registration"):
            self.check()

    def test_wrong_helper_and_shutdown_are_rejected(self):
        original = binding.read(self.evidence / (binding.ARM + "-capture/run/manifest.json"))
        alter_member(self.evidence, "run/manifest.json", lambda row: row.update(runner_sha256="0" * 64))
        with self.assertRaisesRegex(ValueError, "run helper differs"):
            self.check()
        alter_member(self.evidence, "run/manifest.json", lambda row: row.update(original))
        alter_member(self.evidence, "run/shutdown/result.json", lambda row: row.update(argv=["/old-binary", "shutdown"]))
        with self.assertRaisesRegex(ValueError, "shutdown argv differs"):
            self.check()

    def test_stale_resource_admission_rejected(self):
        alter_member(self.evidence, binding.ARM + "-resource-admission.json", lambda row: row.update(bundle_sha256="0" * 64))
        with self.assertRaisesRegex(ValueError, "resource admission"):
            self.check()

    def test_unbound_result_and_changed_source_proof_rejected(self):
        path = self.base / "commit.json"
        original = path.read_bytes()
        path.write_bytes(original + b"\n")
        with self.assertRaisesRegex(ValueError, "binary source proof changed"):
            self.check()
        path.write_bytes(original)
        alter_member(self.evidence, binding.ARM + "-registered-result.json", lambda row: row.update(workload_result_sha256="0" * 64))
        with self.assertRaisesRegex(ValueError, "registered result differs"):
            self.check()

    def test_copied_source_attribution_rejected_even_when_bytes_match(self):
        capture = self.evidence / (binding.ARM + "-capture")
        index = binding.read(capture / "capture.json")
        index["files"]["executables/executable0"]["source"] = "/stale/run/executable0"
        dump(capture / "capture.json", index)
        with self.assertRaisesRegex(ValueError, "copied source belongs to another run"):
            self.check()

    def test_capture_corruption_and_unregistered_file_rejected(self):
        capture = self.evidence / (binding.ARM + "-capture")
        path = capture / "executables/executable0"
        original = path.read_bytes()
        path.write_bytes(b"corrupted")
        with self.assertRaisesRegex(ValueError, "captured bytes changed"):
            self.check()
        path.write_bytes(original)
        (capture / "unregistered").write_bytes(b"extra")
        with self.assertRaisesRegex(ValueError, "capture membership differs"):
            self.check()

    def test_exclusive_record_refuses_overwrite(self):
        result = self.check()
        with mock.patch.object(binding.sys, "argv", ["verifier", str(self.evidence)]), \
             mock.patch.object(binding.sys, "platform", "linux"), \
             mock.patch.object(binding, "assess", return_value=result), mock.patch("builtins.print"):
            binding.main()
            with self.assertRaisesRegex(ValueError, "already exists"):
                binding.main()
        self.assertEqual(binding.read(self.evidence / "run-binding.json"), result)


if __name__ == "__main__":
    unittest.main()
