"""Protocol/behavior-oracle fixtures; never build or execute a Datadog binary."""
import copy
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import m3_normalizer as normalizer
import workload_smoke


class NormalizerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.binary = self.root / "base/execroot/different_workspace/bazel-out/k8-fastbuild/bin/pkg/normalize_cmd"
        self.binary.parent.mkdir(parents=True)
        self.binary.write_bytes(b"not-an-executable-unit-fixture")
        completed = {"targetCompleted": {"label": normalizer.LABEL, "configuration": {"id": "config"}}}
        self.events = [
            {"id": {"pattern": {"pattern": [normalizer.LABEL]}}, "expanded": {},
             "children": [{"targetConfigured": {"label": normalizer.LABEL}}]},
            {"id": {"targetConfigured": {"label": normalizer.LABEL}}, "configured": {}, "children": [completed]},
            {"id": completed, "completed": {"success": True,
                "outputGroup": [{"name": "default", "fileSets": [{"id": "root"}]}]}},
            {"id": {"namedSet": {"id": "root"}}, "namedSetOfFiles": {"fileSets": [{"id": "leaf"}]}},
            {"id": {"namedSet": {"id": "leaf"}}, "namedSetOfFiles": {
                "files": [{"name": "normalize_cmd", "uri": self.binary.as_uri()}]}},
            {"id": {"buildFinished": {}}, "finished": {"overallSuccess": True}, "lastMessage": True},
        ]
        output = "bazel-out/k8-fastbuild/bin/pkg/normalize_cmd"
        self.spawns = [{"mnemonic": "GoLink", "targetLabel": normalizer.LABEL,
                        "runner": "local", "listedOutputs": [output], "exitCode": 0,
                        "actualOutputs": [{"path": output, "digest": {
                            "hash": workload_smoke.benchmark.sha(self.binary),
                            "sizeBytes": str(self.binary.stat().st_size), "hashFunctionName": "SHA-256"}}]},
                       {"mnemonic": "GoCompilePkg", "runner": "local", "exitCode": 0}]
        self.outdir = self.root / "output"
        self.outdir.mkdir()

    def save(self):
        (self.root / "bep.jsonl").write_text("\n".join(json.dumps(e) for e in self.events) + "\n")
        (self.root / "execution.json").write_text("\n".join(json.dumps(e) for e in self.spawns))

    def test_reachable_output_and_non_main_workspace_producer(self):
        self.save()
        self.assertEqual(normalizer.select_executable(self.root), self.binary)
        evidence = normalizer.producer_evidence(self.root, self.binary)
        self.assertEqual(evidence["uncached_link_producers"], 1)

    def test_unrelated_pattern_cannot_authorize_output_execution(self):
        self.events[0]["children"] = [{"targetConfigured": {"label": "//other:target"}}]
        self.save()
        with self.assertRaisesRegex(ValueError, "reachable BEP"):
            normalizer.select_executable(self.root)

    def test_unreachable_global_basename_is_not_selected(self):
        self.events[2]["completed"]["outputGroup"][0]["fileSets"] = [{"id": "empty"}]
        self.events.insert(-1, {"id": {"namedSet": {"id": "empty"}}, "namedSetOfFiles": {}})
        self.save()
        with self.assertRaisesRegex(ValueError, "reachable normalizer"):
            normalizer.select_executable(self.root)

    def test_missing_cyclic_and_duplicate_named_sets_rejected(self):
        original = copy.deepcopy(self.events)
        for kind in ("missing", "cyclic", "duplicate"):
            with self.subTest(kind=kind):
                self.events = copy.deepcopy(original)
                if kind == "missing":
                    self.events.pop(4)
                elif kind == "cyclic":
                    self.events[4]["namedSetOfFiles"]["fileSets"] = [{"id": "root"}]
                else:
                    self.events.insert(-1, copy.deepcopy(self.events[4]))
                self.save()
                with self.assertRaises(ValueError):
                    normalizer.select_executable(self.root)

    def test_missing_or_outside_output_rejected(self):
        original_uri = self.binary.as_uri()
        for uri in ((self.root / "missing").as_uri(), (self.root / "external-normalize_cmd").as_uri()):
            (self.root / "external-normalize_cmd").write_bytes(b"outside")
            self.events[4]["namedSetOfFiles"]["files"][0]["uri"] = uri
            self.save()
            with self.assertRaises((ValueError, OSError)):
                normalizer.select_executable(self.root)
        self.events[4]["namedSetOfFiles"]["files"][0]["uri"] = original_uri

    def test_incomplete_or_failed_bep_rejected(self):
        for events in (self.events[:-1], self.events[:-1] + [{"id": {"buildFinished": {}},
                         "finished": {"overallSuccess": False}, "lastMessage": True}]):
            self.events = events
            self.save()
            with self.assertRaises(ValueError):
                normalizer.select_executable(self.root)

    def test_missing_duplicate_cached_wrong_owner_and_failed_producer_rejected(self):
        original = copy.deepcopy(self.spawns)
        variants = [original[1:], original + [original[0]]]
        for patch in ({"cacheHit": True}, {"runner": "disk cache hit"},
                      {"targetLabel": "//other:target"}, {"exitCode": 1}, {"status": "FAILED"}):
            changed = copy.deepcopy(original)
            changed[0].update(patch)
            variants.append(changed)
        for rows in variants:
            with self.subTest(rows=rows):
                self.spawns = rows
                self.save()
                with self.assertRaises(ValueError):
                    normalizer.producer_evidence(self.root, self.binary)

    def test_only_cached_compile_is_insufficient(self):
        self.spawns[1]["runner"] = "disk cache hit"
        self.save()
        with self.assertRaisesRegex(ValueError, "GoCompilePkg"):
            normalizer.producer_evidence(self.root, self.binary)

    def test_producer_digest_binds_behavior_binary(self):
        original = copy.deepcopy(self.spawns)
        for case in ("missing", "wrong-hash", "wrong-size", "duplicate"):
            with self.subTest(case=case):
                self.spawns = copy.deepcopy(original)
                outputs = self.spawns[0]["actualOutputs"]
                if case == "missing":
                    outputs.clear()
                elif case == "duplicate":
                    outputs.append(copy.deepcopy(outputs[0]))
                elif case == "wrong-hash":
                    outputs[0]["digest"]["hash"] = "0" * 64
                else:
                    outputs[0]["digest"]["sizeBytes"] = "123456"
                self.save()
                with self.assertRaises(ValueError):
                    normalizer.producer_evidence(self.root, self.binary)

    def test_expected_behavior_fields(self):
        (self.outdir / "switch.json").write_text(json.dumps(normalizer.EXPECTED))
        self.assertEqual(normalizer.validate_output(self.outdir, 0), normalizer.EXPECTED)

    def test_bad_fields_missing_output_extra_output_and_exit_failure_rejected(self):
        with self.assertRaises(ValueError):
            normalizer.validate_output(self.outdir, 0)
        for field in normalizer.EXPECTED:
            for value in (None, "wrong", []):
                bad = normalizer.EXPECTED | {field: value}
                (self.outdir / "switch.json").write_text(json.dumps(bad))
                with self.assertRaises(ValueError):
                    normalizer.validate_output(self.outdir, 0)
        (self.outdir / "switch.json").write_text(json.dumps(normalizer.EXPECTED))
        with self.assertRaises(ValueError):
            normalizer.validate_output(self.outdir, 1)
        (self.outdir / "unexpected.json").write_text("{}")
        with self.assertRaises(ValueError):
            normalizer.validate_output(self.outdir, 0)

    def test_duplicate_json_fields_rejected(self):
        value = json.dumps(normalizer.EXPECTED)
        (self.outdir / "switch.json").write_text(value[:-1] + ',"name":"test-switch"}')
        with self.assertRaisesRegex(ValueError, "duplicate"):
            normalizer.validate_output(self.outdir, 0)

    def test_output_symlink_rejected(self):
        target = self.root / "other.json"
        target.write_text(json.dumps(normalizer.EXPECTED))
        try:
            (self.outdir / "switch.json").symlink_to(target)
        except OSError as error:
            self.skipTest("symlink unavailable: " + str(error))
        with self.assertRaisesRegex(ValueError, "regular file"):
            normalizer.validate_output(self.outdir, 0)

    def test_behavior_probe_mock_is_bound_to_selected_binary_and_registered_input(self):
        self.save()
        def simulate(argv, **kwargs):
            self.assertEqual(argv[:3], [str(self.binary), "--json", "--outdir"])
            self.assertEqual(Path(argv[4]).read_bytes(), normalizer.INPUT)
            (Path(argv[3]) / "switch.json").write_text(json.dumps(normalizer.EXPECTED))
            return mock.Mock(returncode=0, stdout=b"", stderr=b"")
        with mock.patch.object(normalizer.subprocess, "run", side_effect=simulate):
            result = normalizer.inspect(self.root, {})
        self.assertEqual(result["status"], "PASS")
        self.assertFalse(result["performance_claim"])

    def test_timeout_preserves_failed_behavior_attempt(self):
        self.save()
        with mock.patch.object(normalizer.subprocess, "run", side_effect=subprocess.TimeoutExpired(
                [str(self.binary)], 30, output=b"partial stdout", stderr=b"partial stderr")):
            result = normalizer.inspect(self.root, {})
        self.assertEqual(result["status"], "FAIL")
        self.assertIsNone(result["returncode"])
        self.assertEqual((self.root / "normalizer-behavior/stdout").read_bytes(), b"partial stdout")
        self.assertTrue((self.root / "normalizer-behavior/result.json").is_file())

    def test_runner_does_not_execute_behavior_for_wrong_target_bep(self):
        contract = json.loads((Path(__file__).resolve().parents[2] /
                              "docs/skywalker/benchmark-contract.json").read_text())
        pin = contract["workloads"]["datadog_normalizer"]
        run = self.root / "new-run"
        command = {"name": "datadog_normalizer", "source_revision": pin["revision"],
                   "executed": False,
                   "git_tree": pin["git_tree"], "cwd": str(self.root), "inventory": "unused",
                   "inventory_sha256": "unused", "environment": {},
                   "create_new_directories": [str(run / "tmp")],
                   "argv": [str(self.binary), "--output_base=" + str(run / "base"),
                            "build", "--", normalizer.LABEL],
                   "shutdown_argv": [str(self.binary), "--output_base=" + str(run / "base"), "shutdown"]}
        manifest = {"status": "PREPARED_NOT_EXECUTED", "binary": str(self.binary),
                    "binary_sha256": workload_smoke.benchmark.sha(self.binary),
                    "commands": [command]}
        def execute(argv, cwd, env, root, *args):
            if "build" in argv:
                (root / "bep.jsonl").write_text(json.dumps({"id": {"buildFinished": {}},
                    "finished": {"overallSuccess": True}, "lastMessage": True}) + "\n")
            return {"returncode": 0}
        with mock.patch.object(workload_smoke.workload_commands, "verify_snapshot"), \
             mock.patch.object(workload_smoke.benchmark, "snapshot", return_value={}), \
             mock.patch.object(workload_smoke.benchmark, "execute", side_effect=execute), \
             mock.patch.object(workload_smoke, "executable_oracle") as oracle:
            self.assertFalse(workload_smoke.run(manifest, "datadog_normalizer"))
        oracle.assert_not_called()


if __name__ == "__main__":
    unittest.main()
