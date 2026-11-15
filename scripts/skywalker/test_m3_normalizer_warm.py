"""Adversarial warm-cache fixtures; no Bazel or normalizer process is executed."""
import copy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import m3_normalizer_warm as warm


class WarmOracleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.phase = self.root / "initial"
        self.phase.mkdir()
        self.payload = b"fixture bytes, never executed"
        self.artifact = {"workspace": "_main", "output": "bazel-out/k8-fastbuild/bin/pkg/normalize_cmd",
            "sha256": hashlib.sha256(self.payload).hexdigest(), "logical_bytes": len(self.payload)}
        self.binary = warm.artifact_path(self.root, self.artifact)
        self.row = {"mnemonic": "GoLink", "targetLabel": warm.normalizer.LABEL, "cacheHit": True,
            "runner": "disk cache hit", "listedOutputs": [self.artifact["output"]], "exitCode": 0,
            "actualOutputs": [{"path": self.artifact["output"], "digest": {"hashFunctionName": "SHA-256",
                "hash": self.artifact["sha256"], "sizeBytes": str(len(self.payload))}}]}
        completed = {"targetCompleted": {"label": warm.normalizer.LABEL, "configuration": {"id": "config"}}}
        self.events = [
            {"id": {"pattern": {"pattern": [warm.normalizer.LABEL]}}, "expanded": {},
                "children": [{"targetConfigured": {"label": warm.normalizer.LABEL}}]},
            {"id": {"targetConfigured": {"label": warm.normalizer.LABEL}}, "configured": {}, "children": [completed]},
            {"id": completed, "completed": {"success": True,
                "outputGroup": [{"name": "default", "fileSets": [{"id": "root"}]}]}},
            {"id": {"namedSet": {"id": "root"}}, "namedSetOfFiles": {"files": [{
                "name": "pkg/normalize_cmd", "pathPrefix": ["bazel-out", "k8-fastbuild", "bin"],
                "digest": self.artifact["sha256"], "length": str(len(self.payload)), "uri": "bytestream://metadata-only"}]}},
            {"id": {"buildFinished": {}}, "finished": {"overallSuccess": True}, "lastMessage": True}]
        self.write_log([self.row])
        self.write_bep()

    def write_log(self, rows):
        path = self.phase / "execution.json"
        path.write_text("\n".join(json.dumps(row, indent=2, ensure_ascii=False) for row in rows), encoding="utf-8")
        return path

    def write_bep(self):
        path = self.phase / "bep.jsonl"
        path.write_text("\n".join(json.dumps(event) for event in self.events), encoding="utf-8")
        return path

    def producer(self, required=True):
        return warm.producer_evidence(self.phase / "execution.json", self.artifact, required)

    def materialize(self):
        self.binary.parent.mkdir(parents=True, exist_ok=True)
        self.binary.write_bytes(self.payload)

    def test_incremental_decoder_crosses_every_small_chunk_boundary(self):
        rows = [{"unicode": "\u2603", "nested": [{"x": "a" * 47}], "number": 123456789}, self.row]
        path = self.write_log(rows)
        for size in (1, 2, 3, 7, 31, 1024):
            with self.subTest(size=size):
                self.assertEqual(list(warm.records(path, size)), rows)

    def test_decoder_rejects_trailing_truncation_duplicate_keys_and_nonfinite(self):
        for suffix in ('{"unfinished":', 'garbage', '{"x":1,"x":2}', '{"x":NaN}'):
            with self.subTest(suffix=suffix):
                path = self.write_log([self.row])
                with path.open("a") as stream:
                    stream.write("\n" + suffix)
                with self.assertRaises(ValueError):
                    self.producer()

    def test_exact_cached_producer_and_order_independent_full_scan(self):
        other = {"mnemonic": "Other", "runner": "local", "exitCode": 0}
        for rows in ([other, self.row], [self.row, other]):
            self.write_log(rows)
            result = self.producer()
            self.assertEqual((result["logged_spawns"], result["cache_hits"], result["other_spawns"]), (2, 1, 1))

    def test_wrong_producer_owner_mnemonic_runner_or_cache_state_rejected(self):
        for key, value in (("targetLabel", "//other:label"), ("mnemonic", "GoCompilePkg"),
                           ("runner", "remote cache hit"), ("runner", "local"), ("cacheHit", False),
                           ("cacheHit", 1), ("exitCode", 1), ("status", "FAILED")):
            with self.subTest(key=key, value=value):
                row = copy.deepcopy(self.row)
                row[key] = value
                self.write_log([row])
                with self.assertRaises(ValueError):
                    self.producer()

    def test_missing_duplicate_and_unrelated_digest_rejected(self):
        for outputs in ([], self.row["actualOutputs"] * 2, [{"path": "wrong", "digest": {}}], [None]):
            with self.subTest(outputs=outputs):
                row = copy.deepcopy(self.row)
                row["actualOutputs"] = outputs
                self.write_log([row])
                with self.assertRaises(ValueError):
                    self.producer()

    def test_wrong_hash_function_digest_and_size_rejected(self):
        for key, value in (("hashFunctionName", "SHA-1"), ("hash", "b" * 64), ("sizeBytes", "01"),
                           ("sizeBytes", -1), ("sizeBytes", True), ("sizeBytes", len(self.payload) + 1)):
            with self.subTest(key=key, value=value):
                row = copy.deepcopy(self.row)
                row["actualOutputs"][0]["digest"][key] = value
                self.write_log([row])
                with self.assertRaises(ValueError):
                    self.producer()

    def test_duplicate_producer_missing_producer_and_failed_later_spawn_rejected(self):
        for rows in ([self.row, self.row], [], [self.row, {"runner": "local", "exitCode": 1}],
                     [self.row, []], [self.row, {"exitCode": False}]):
            self.write_log(rows)
            with self.assertRaises(ValueError):
                self.producer()

    def test_late_retrieval_allows_no_spawn_but_never_wrong_or_failed_spawn(self):
        self.write_log([])
        self.assertEqual(self.producer(False)["normalizer_disk_cache_links"], 0)
        for rows in ([dict(self.row, cacheHit=False)], [{"status": "FAIL"}], [self.row, self.row]):
            self.write_log(rows)
            with self.assertRaises(ValueError):
                self.producer(False)

    def test_minimal_observation_is_persisted_without_any_executable_read(self):
        with mock.patch.object(warm.benchmark, "sha", side_effect=AssertionError("no output hashing")), \
             mock.patch.object(warm.subprocess, "run", side_effect=AssertionError("no execution")):
            result = warm.inspect_phase(self.root, self.phase, self.artifact, "minimal")
        self.assertFalse(result["observation"]["present"])
        self.assertEqual(warm.read(self.phase / "physical-artifact-observation.json")["kind"], "absent")

    def test_minimal_present_file_fails_after_observation_before_hash(self):
        self.materialize()
        with mock.patch.object(warm.benchmark, "sha", side_effect=AssertionError("no hashing before observation")):
            with self.assertRaisesRegex(ValueError, "physically materialized"):
                warm.inspect_phase(self.root, self.phase, self.artifact, "minimal")
        self.assertTrue(warm.read(self.phase / "physical-artifact-observation.json")["present"])

    def test_toplevel_hash_occurs_after_immutable_observation(self):
        self.materialize()
        original = warm.benchmark.sha
        def checked(path):
            self.assertTrue((self.phase / "physical-artifact-observation.json").is_file())
            return original(path)
        with mock.patch.object(warm.benchmark, "sha", side_effect=checked):
            result = warm.inspect_phase(self.root, self.phase, self.artifact, "toplevel")
        self.assertEqual(result["observation"]["logical_bytes"], len(self.payload))
        with self.assertRaises(FileExistsError):
            warm.inspect_phase(self.root, self.phase, self.artifact, "toplevel")

    def test_toplevel_corrupt_equal_length_bytes_fail(self):
        self.materialize()
        self.binary.write_bytes(b"x" * len(self.payload))
        with self.assertRaisesRegex(ValueError, "bytes differ"):
            warm.inspect_phase(self.root, self.phase, self.artifact, "toplevel")

    def test_toplevel_missing_or_symlink_fails(self):
        with self.assertRaisesRegex(ValueError, "missing or wrong"):
            warm.inspect_phase(self.root, self.phase, self.artifact, "toplevel")
        (self.phase / "physical-artifact-observation.json").unlink()
        self.binary.parent.mkdir(parents=True)
        target = self.binary.parent / "actual"
        target.write_bytes(self.payload)
        self.binary.symlink_to(target)
        with self.assertRaisesRegex(ValueError, "missing or wrong"):
            warm.inspect_phase(self.root, self.phase, self.artifact, "toplevel")

    def test_output_and_workspace_paths_cannot_escape(self):
        for key, value in (("workspace", "../evil"), ("workspace", "a/b"), ("workspace", "/tmp"),
                           ("output", "bazel-out/../normalize_cmd"), ("output", "/tmp/normalize_cmd"),
                           ("output", "C:/x/normalize_cmd"), ("output", "bazel-out\\normalize_cmd"),
                           ("output", "bazel-out//normalize_cmd"), ("output", "other/normalize_cmd"),
                           ("sha256", "not-a-digest"), ("logical_bytes", True)):
            with self.subTest(key=key, value=value):
                with self.assertRaises(ValueError):
                    warm.artifact_path(self.root, dict(self.artifact, **{key: value}))

    def test_symlink_parent_escaping_output_base_is_rejected(self):
        (self.root / "base/execroot").mkdir(parents=True)
        (self.root / "base/execroot/_main").symlink_to(self.root, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, "escapes"):
            warm.observe_artifact(self.root, self.artifact)

    def test_logical_sparse_size_is_separate_from_allocated_blocks(self):
        self.binary.parent.mkdir(parents=True)
        with self.binary.open("wb") as stream:
            stream.seek(10 * 1024**2)
            stream.write(b"x")
        observation = warm.observe_artifact(self.root, self.artifact)
        self.assertEqual(observation["logical_bytes"], 10 * 1024**2 + 1)
        self.assertLess(observation["allocated_bytes"], observation["logical_bytes"])

    def test_bep_requires_reachable_default_output_digest(self):
        original = copy.deepcopy(self.events)
        for mutation in ("missing", "wrong_digest", "wrong_size", "wrong_path", "duplicate", "cycle", "unreachable"):
            with self.subTest(mutation=mutation):
                self.events = copy.deepcopy(original)
                node = self.events[3]["namedSetOfFiles"]
                if mutation == "missing":
                    self.events.pop(3)
                elif mutation == "cycle":
                    node["fileSets"] = [{"id": "root"}]
                elif mutation == "duplicate":
                    node["files"] *= 2
                elif mutation == "unreachable":
                    self.events[2]["completed"]["outputGroup"][0]["fileSets"] = []
                else:
                    key, value = {"wrong_digest": ("digest", "b" * 64), "wrong_size": ("length", "999"),
                                  "wrong_path": ("name", "other/normalize_cmd")}[mutation]
                    node["files"][0][key] = value
                with self.assertRaises(ValueError):
                    warm.bep_artifact(self.write_bep(), self.artifact)

    def test_failed_or_incomplete_bep_never_passes(self):
        self.events.pop()
        self.write_bep()
        with self.assertRaisesRegex(ValueError, "BEP"):
            warm.inspect_phase(self.root, self.phase, self.artifact, "minimal")


class CacheAndAdmissionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.cache = self.root / "cache"
        (self.cache / "cas/aa").mkdir(parents=True)
        (self.cache / "cas/aa/blob").write_bytes(b"cache payload")
        self.inventory = self.root / "inventory.jsonl"
        self.record = warm.capture_cache(self.cache, self.inventory)

    def verify(self, root=None, readonly=False):
        warm.verify_cache(root or self.cache, self.inventory, self.record["inventory_sha256"], readonly)

    def make_baseline(self):
        baseline = self.root / "baseline"
        warm.clone_cache(self.cache, baseline, self.inventory, self.record["inventory_sha256"], freeze=True)
        def writable():
            for directory, _, files in os.walk(baseline):
                Path(directory).chmod(0o755)
                for name in files:
                    (Path(directory) / name).chmod(0o644)
        self.addCleanup(writable)
        return baseline

    def test_baseline_is_readonly_clone_has_equal_bytes_without_hardlinks(self):
        baseline = self.make_baseline()
        clone = self.root / "clone"
        warm.clone_cache(baseline, clone, self.inventory, self.record["inventory_sha256"])
        self.verify(baseline, readonly=True)
        self.verify(clone)
        self.assertNotEqual((baseline / "cas/aa/blob").stat().st_ino, (clone / "cas/aa/blob").stat().st_ino)
        (clone / "cas/aa/blob").write_bytes(b"new content")
        self.verify(baseline, readonly=True)
        with self.assertRaises(ValueError):
            self.verify(clone)

    def test_modified_extra_missing_and_symlink_cache_entries_rejected(self):
        blob = self.cache / "cas/aa/blob"
        for mutation in ("modified", "extra", "missing", "symlink"):
            with self.subTest(mutation=mutation):
                if mutation == "modified":
                    blob.write_bytes(b"other payload")
                elif mutation == "extra":
                    (self.cache / "extra").write_bytes(b"extra")
                elif mutation == "missing":
                    blob.unlink()
                else:
                    blob.unlink()
                    blob.symlink_to(self.inventory)
                with self.assertRaises(ValueError):
                    self.verify()
                if blob.is_symlink():
                    blob.unlink()
                blob.write_bytes(b"cache payload")
                (self.cache / "extra").unlink(missing_ok=True)

    def test_writable_or_corrupted_inventory_cannot_be_cloned(self):
        with self.assertRaisesRegex(ValueError, "writable"):
            warm.clone_cache(self.cache, self.root / "clone", self.inventory, self.record["inventory_sha256"])
        self.assertFalse((self.root / "clone").exists())
        with self.inventory.open("a") as stream:
            stream.write('{}\n')
        with self.assertRaisesRegex(ValueError, "inventory changed"):
            self.verify()

    def test_cache_capture_rejects_directory_symlinks(self):
        (self.cache / "symlink").symlink_to(self.root, target_is_directory=True)
        with self.assertRaises(ValueError):
            list(warm.cache_entries(self.cache))

    def cold(self):
        root = "/cold/upstream"
        return {"binary": "/binary", "binary_sha256": "a" * 64, "commands": [{
            "argv": ["/binary", "--output_base=" + root + "/base", "build", "--jobs=1",
                "--repository_cache=" + root + "/repo-cache", "--repo_contents_cache=" + root + "/repo-contents",
                "--disk_cache=" + root + "/disk-cache", "--remote_download_outputs=minimal",
                "--build_event_json_file=" + root + "/bep.jsonl", "--execution_log_json_file=" + root + "/execution.json",
                "--profile=" + root + "/profile.json.gz", "--", warm.normalizer.LABEL],
            "shutdown_argv": ["/binary", "--output_base=" + root + "/base", "shutdown"],
            "environment": {"TMPDIR": root + "/tmp"}, "create_new_directories": [root + "/tmp"]}]}

    def manifest(self, mode):
        cold = self.cold()
        root = warm.NAMESPACE / ("upstream-" + mode)
        return {"case": "upstream-" + mode, "arm": "upstream", "mode": mode, "run_root": str(root),
            "initial": warm.phase_command(cold["commands"][0], root, mode, "initial"),
            "late_retrieval": warm.phase_command(cold["commands"][0], root, "toplevel", "late-retrieval") if mode == "minimal" else None,
            "binary": cold["binary"], "binary_sha256": cold["binary_sha256"], "status": "PREPARED_NOT_EXECUTED",
            "qualification": "M3_HOLD", "performance_claim": False,
            "seed_artifact": {"workspace": "_main", "output": "bazel-out/bin/normalize_cmd", "sha256": "a" * 64, "logical_bytes": 1}}

    def test_exact_owned_templates_reject_flag_cache_resource_and_late_drift(self):
        with mock.patch.object(warm, "NAMESPACE", self.root / "cases"):
            manifest = self.manifest("minimal")
            warm.validate_case(manifest, self.cold())
            for old, new in (("--jobs=1", "--jobs=2"), ("--disk_cache=", "--disk_cache=/shared"),
                             ("--remote_download_outputs=minimal", "--remote_download_outputs=toplevel"),
                             ("--repository_cache=", "--repository_cache=/shared")):
                mutation = copy.deepcopy(manifest)
                argv = mutation["initial"]["argv"]
                index = next(i for i,a in enumerate(argv) if a.startswith(old))
                argv[index] = new
                with self.assertRaises(ValueError):
                    warm.validate_case(mutation, self.cold())
            mutation = copy.deepcopy(manifest)
            mutation["late_retrieval"] = None
            with self.assertRaises(ValueError):
                warm.validate_case(mutation, self.cold())
            (warm.NAMESPACE / manifest["case"]).mkdir(parents=True)
            with self.assertRaises(ValueError):
                warm.validate_case(manifest, self.cold())

    def test_toplevel_has_no_unregistered_late_invocation(self):
        with mock.patch.object(warm, "NAMESPACE", self.root / "cases"):
            manifest = self.manifest("toplevel")
            warm.validate_case(manifest, self.cold())
            manifest["late_retrieval"] = manifest["initial"]
            with self.assertRaises(ValueError):
                warm.validate_case(manifest, self.cold())

    def test_failed_or_unbound_seed_refused_before_any_snapshot_or_baseline_creation(self):
        cold = self.root / "frozen"
        seed = (self.root / "seed/upstream").resolve()
        wrapper = {"status": "REGISTERED_CAPABILITY_PASS", "runner_returncode": 0, "frozen_bundle_unchanged": True,
            "activation": {"status": "PASS"}, "workload_result_sha256": "expected"}
        result = {"status": "CAPABILITY_PROBE_PASS", "returncode": 0, "timed_out": False,
            "inputs_unchanged": True, "binary_unchanged": True, "shutdown_returncode": 0,
            "output_oracle": {"status": "PASS"}}
        for field, value, owner in (("status", "FAIL", wrapper), ("workload_result_sha256", "other", wrapper),
                                    ("frozen_bundle_unchanged", False, wrapper), ("shutdown_returncode", 33, result),
                                    ("inputs_unchanged", False, result), ("binary_unchanged", False, result),
                                    ("timed_out", True, result)):
            saved = owner[field]
            owner[field] = value
            mapping = {cold / "upstream-prepared.json": {"run_root": str(seed)},
                cold.parent / "upstream-registered-result.json": wrapper, seed / "result.json": result}
            with self.subTest(field=field, value=value), mock.patch.object(warm, "read", side_effect=mapping.__getitem__), \
                 mock.patch.object(warm.benchmark, "sha", return_value="expected"), \
                 mock.patch.object(warm.benchmark, "snapshot", side_effect=AssertionError("must refuse before expensive reads")):
                message = "seed registration did not pass unchanged" if owner is wrapper else "seed capability did not pass"
                with self.assertRaisesRegex(ValueError, message):
                    warm.validate_seed(cold, seed, "fixture-cold-bundle-sha256")
            owner[field] = saved
        with mock.patch.object(warm, "read", return_value={"run_root": str(seed.parent / "wrong")}), \
             mock.patch.object(warm.benchmark, "snapshot", side_effect=AssertionError("must refuse before expensive reads")):
            with self.assertRaisesRegex(ValueError, "wrong seed namespace"):
                warm.validate_seed(cold, seed, "fixture-cold-bundle-sha256")
        self.assertFalse(cold.exists())


class ActivationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.events = [{"event": event, "subject": subject, "sequence": index + 1, "invocation": "one"}
            for index, (event, subject) in enumerate((("request_started", "target_window=1"),
                ("target_admitted", warm.normalizer.LABEL), ("target_completed", warm.normalizer.LABEL),
                ("request_completed", "targets=1")))]
        self.snapshot = "SkyWalker cumulative async action-payload snapshot (publication may be pending): Snapshot[deserializations=0, evictions=0, encodedResidentTargetBytes=0, failures=0, readFailures=0]"

    def save(self, extra=""):
        (self.root / "console.log").write_text("\n".join("SKYWALKER " + json.dumps(e) for e in self.events) + "\n" + extra)

    def test_warm_paging_zero_activity_and_unsupported_counts_preserved(self):
        unsupported = "SkyWalker cumulative unsupported registration attempts: {Other=7}"
        self.save(self.snapshot + "\n" + unsupported)
        evidence = warm.activation_evidence(self.root, "candidate_action_paging_zero")
        self.assertEqual(evidence["action_payload_snapshot"]["deserializations"], 0)
        self.assertEqual(evidence["unsupported_registration_attempts"], [unsupported])

    def test_sequence_duplicate_admission_and_wrong_endpoint_rejected(self):
        original = copy.deepcopy(self.events)
        for mode in ("sequence", "duplicate", "endpoint", "reversed"):
            self.events = copy.deepcopy(original)
            if mode == "sequence":
                self.events[1]["sequence"] = 9
            elif mode == "duplicate":
                self.events.insert(2, copy.deepcopy(self.events[1]))
            elif mode == "endpoint":
                self.events[0]["subject"] = "target_window=2"
            else:
                self.events[1]["event"], self.events[2]["event"] = "target_completed", "target_admitted"
            self.save()
            with self.assertRaises(ValueError):
                warm.activation_evidence(self.root, "candidate")

    def test_missing_duplicate_or_failed_paging_snapshot_rejected(self):
        for extra in ("", self.snapshot + "\n" + self.snapshot, self.snapshot.replace("readFailures=0", "readFailures=1"),
                      self.snapshot.replace("evictions=0", "evictions=-1"), self.snapshot.replace("failures=0", "failures=0, failures=0")):
            self.save(extra)
            with self.assertRaises(ValueError):
                warm.activation_evidence(self.root, "candidate_action_paging_zero")

    def test_upstream_rejects_candidate_telemetry(self):
        self.save()
        with self.assertRaises(ValueError):
            warm.activation_evidence(self.root, "upstream")


if __name__ == "__main__":
    unittest.main()
