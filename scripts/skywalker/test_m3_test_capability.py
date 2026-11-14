"""Protocol/registration unit tests; these do not execute Go, cgo, or Bazel workloads."""
import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import benchmark
import m3_test_capability as capability


class CapabilityTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.events = [{
            "id": {"pattern": {"pattern": list(capability.TESTS)}}, "expanded": {},
            "children": [{"targetConfigured": {"label": label}} for label in capability.TESTS]}]
        self.spawns = [
            {"mnemonic": "Genrule", "runner": "local", "listedOutputs": ["out/bin/" + name]}
            for name in capability.HEADERS]
        self.spawns += [{"mnemonic": name, "runner": "local"} for name in ("GoCompilePkg", "GoLink")]
        for index, (label, case) in enumerate(capability.TESTS.items()):
            xml = self.root / (str(index) + ".xml")
            xml.write_text('<testsuites><testsuite tests="1"><testcase name="%s"/>'
                           '</testsuite></testsuites>' % case, encoding="utf-8")
            completed = {"targetCompleted": {"label": label, "configuration": {"id": "config"}}}
            self.events += [
                {"id": {"targetConfigured": {"label": label}}, "configured": {}, "children": [completed]},
                {"id": completed, "completed": {"success": True}},
                {"id": {"testResult": {"label": label, "run": 1, "shard": 1, "attempt": 1,
                                       "configuration": {"id": "config"}}},
                 "testResult": {"status": "PASSED", "testActionOutput": [{"name": "test.xml", "uri": xml.as_uri()}]}},
                {"id": {"testSummary": {"label": label, "configuration": {"id": "config"}}},
                 "testSummary": {"overallStatus": "PASSED", "totalRunCount": 1}},
            ]
            self.spawns.append({"mnemonic": "TestRunner", "targetLabel": label, "runner": "local", "exitCode": 0})
        self.events.append({"id": {"buildFinished": {}}, "finished": {"overallSuccess": True}, "lastMessage": True})

    def inspect(self):
        (self.root / "bep.jsonl").write_text("\n".join(json.dumps(e) for e in self.events) + "\n", encoding="utf-8")
        (self.root / "execution.json").write_text("\n".join(json.dumps(e, indent=2) for e in self.spawns), encoding="utf-8")
        return capability.inspect(self.root, 0)

    def attempt(self):
        return next(e["testResult"] for e in self.events if "testResult" in e)

    def test_valid_protocol_evidence_remains_capability_only(self):
        result = self.inspect()
        self.assertEqual(result["status"], "CAPABILITY_EVIDENCE_PASS", result)
        self.assertEqual(result["qualification"], "M3_HOLD")
        self.assertFalse(result["performance_claim"])
        self.assertEqual(result["test_spawns"], {label: 1 for label in capability.TESTS})

    def test_successful_build_without_tests_is_insufficient(self):
        self.events = [e for e in self.events if "testResult" not in e and "testSummary" not in e]
        self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_local_and_remote_cached_tests_rejected(self):
        original = copy.deepcopy(self.attempt())
        for change in ({"cachedLocally": True}, {"executionInfo": {"cachedRemotely": True}}):
            with self.subTest(change=change):
                self.attempt().clear()
                self.attempt().update(original | change)
                self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_duplicate_test_attempt_rejected(self):
        self.events.insert(-1, copy.deepcopy(next(e for e in self.events if "testResult" in e)))
        self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_wrong_config_run_shard_or_attempt_rejected(self):
        original = copy.deepcopy(self.events)
        for change in ({"configuration": {"id": "different"}}, {"run": 2}, {"shard": 2},
                       {"attempt": 2}, {"configuration": {}}):
            with self.subTest(change=change):
                self.events = copy.deepcopy(original)
                next(e["id"]["testResult"] for e in self.events if "testResult" in e).update(change)
                self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_test_summary_config_must_match_executed_config(self):
        next(e["id"]["testSummary"] for e in self.events if "testSummary" in e)["configuration"] = {"id": "other"}
        self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_unexpected_test_result_summary_and_spawn_rejected(self):
        original_events, original_spawns = copy.deepcopy(self.events), copy.deepcopy(self.spawns)
        for kind in ("testResult", "testSummary", "TestRunner"):
            with self.subTest(kind=kind):
                self.events, self.spawns = copy.deepcopy(original_events), copy.deepcopy(original_spawns)
                if kind == "TestRunner":
                    self.spawns.append({"mnemonic": kind, "targetLabel": "//unexpected:test",
                                        "runner": "local", "exitCode": 0})
                else:
                    self.events.insert(-1, {"id": {kind: {"label": "//unexpected:test"}}, kind: {}})
                self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_skipped_failed_and_wrong_named_case_rejected(self):
        xml = self.root / "0.xml"
        for content in ('<testcase name="TestCPPAdder"><skipped/></testcase>',
                        '<testcase name="TestCPPAdder"><failure/></testcase>',
                        '<testcase name="unrelated"/>'):
            with self.subTest(xml=content):
                xml.write_text("<testsuite>" + content + "</testsuite>", encoding="utf-8")
                self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_external_test_xml_cannot_supply_success(self):
        with tempfile.TemporaryDirectory() as other:
            outside = Path(other) / "test.xml"
            outside.write_text('<testsuite><testcase name="TestCPPAdder"/></testsuite>')
            self.attempt()["testActionOutput"][0]["uri"] = outside.as_uri()
            self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_xml_aggregate_failure_and_nonexecuted_case_rejected(self):
        xml = self.root / "0.xml"
        for suite, case in (("failures='1'", ""), ("errors='1'", ""),
                            ("skipped='1'", ""), ("disabled='1'", ""),
                            ("", "status='notrun'")):
            with self.subTest(suite=suite, case=case):
                xml.write_text("<testsuite %s><testcase name='TestCPPAdder' %s/></testsuite>" % (suite, case))
                self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_missing_or_duplicate_header_producer_rejected(self):
        original = copy.deepcopy(self.spawns)
        for replacement in (original[1:], original + [original[0]]):
            self.spawns = replacement
            self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_cached_test_spawn_does_not_count_as_execution(self):
        next(e for e in self.spawns if e["mnemonic"] == "TestRunner")["cacheHit"] = True
        self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_duplicate_test_spawn_rejected(self):
        self.spawns.append(copy.deepcopy(self.spawns[-1]))
        self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_failed_header_or_compile_spawn_rejected(self):
        original = copy.deepcopy(self.spawns)
        for mnemonic in ("Genrule", "GoCompilePkg"):
            for change in ({"exitCode": 1}, {"status": "FAILED"}):
                with self.subTest(mnemonic=mnemonic, change=change):
                    self.spawns = copy.deepcopy(original)
                    next(row for row in self.spawns if row["mnemonic"] == mnemonic).update(change)
                    self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_remote_test_runner_rejected_for_registered_local_strategy(self):
        next(row for row in self.spawns if row["mnemonic"] == "TestRunner")["runner"] = "remote"
        self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_truncated_bep_rejected(self):
        self.events.pop()
        self.assertEqual(self.inspect()["status"], "FAIL_OR_INCOMPLETE")

    def test_failed_process_rejected_even_with_passing_files(self):
        self.inspect()
        self.assertEqual(capability.inspect(self.root, 1)["status"], "FAIL_OR_INCOMPLETE")

    def registration(self):
        contract = json.loads((Path(__file__).resolve().parents[2] /
                              "docs/skywalker/benchmark-contract.json").read_text())
        pin = contract["workloads"]["rules_go"]
        workspace = self.root / "workspace"
        for name in capability.SOURCE_FILES:
            path = workspace / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("toolchain " + pin["declared_go_toolchain"] + "\n")
        binary = self.root / "bazel"
        binary.write_bytes(b"unit-test-only-never-executed")
        old = self.root / "old" / "rules_go_cgo"
        startup = [str(binary), "--ignore_all_rc_files", "--output_base=" + str(old / "base")]
        return {"arm": "unit_fixture", "binary": str(binary), "binary_sha256": benchmark.sha(binary),
                "source_base": benchmark.BASE_COMMIT, "experimental_skywalker": True,
                "commands": [{"name": "rules_go_cgo", "cwd": str(workspace),
                              "source_revision": pin["revision"], "git_tree": pin["git_tree"],
                              "inventory": "unused", "inventory_sha256": "unused",
                              "create_new_directories": [str(old / "tmp")],
                              "argv": startup + ["build", "--experimental_skywalker", "--", "//tests/core/cgo:opts_test"],
                              "shutdown_argv": startup + ["shutdown"],
                              "environment": {"TMPDIR": str(old / "tmp")}}]}

    def test_prepare_uses_actual_test_and_does_not_write_run_root(self):
        registration = self.registration()
        saved = copy.deepcopy(registration)
        run_root = self.root / "new"
        with mock.patch.object(capability.workload_commands, "verify_snapshot") as verify:
            result = capability.prepare(registration, run_root)
        verify.assert_called_once()
        self.assertEqual(registration, saved)
        self.assertFalse(run_root.exists())
        command = result["commands"][0]
        self.assertIn("test", command["argv"])
        self.assertNotIn("build", command["argv"])
        self.assertEqual(command["argv"][-2:], list(capability.TESTS))
        self.assertIn("--nocache_test_results", command["argv"])
        self.assertIn("--incompatible_no_implicit_file_export=false", command["argv"])
        self.assertEqual(result["capability_configuration_version"], 2)
        self.assertNotIn(str(self.root / "old"), json.dumps(command))
        self.assertEqual(result["qualification"]["M3"], "HOLD")
        self.assertEqual(len(result["fixture_source_sha256"]), len(capability.SOURCE_FILES))

    def test_prepare_rejects_changed_binary(self):
        registration = self.registration()
        Path(registration["binary"]).write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "binary digest"):
            capability.prepare(registration, self.root / "new")

    def test_prepare_rejects_wrong_source_pin(self):
        registration = self.registration()
        registration["commands"][0]["source_revision"] = "different"
        with self.assertRaisesRegex(ValueError, "frozen contract"):
            capability.prepare(registration, self.root / "new")

    def test_prepare_rejects_unattested_command_binary(self):
        registration = self.registration()
        for name in ("argv", "shutdown_argv"):
            changed = copy.deepcopy(registration)
            changed["commands"][0][name][0] = str(self.root / "another-bazel")
            with self.subTest(command=name), self.assertRaisesRegex(ValueError, "command binary"):
                capability.prepare(changed, self.root / "new")


if __name__ == "__main__":
    unittest.main()
