"""Wide-three oracle fixtures only: no Bazel or Datadog executable is invoked."""
import copy
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import benchmark
import m3_wide_three as wide
import workload_smoke


class WideThreeTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        labels = list(wide.TARGETS)
        self.events = [{"id": {"pattern": {"pattern": labels}}, "expanded": {},
                        "children": [{"targetConfigured": {"label": label}} for label in labels]}]
        self.binaries, self.spawns = {}, []
        for index, label in enumerate(labels):
            name = label.rsplit(":", 1)[1]
            path = self.root / "base/execroot/agent/bazel-out/k8-fastbuild/bin/cmd" / name / name
            path.parent.mkdir(parents=True)
            path.write_bytes(b"nonexecutable-protocol-fixture-" + name.encode())
            self.binaries[label] = path
            completed_id = {"targetCompleted": {"label": label, "configuration": {"id": "cfg"}}}
            self.events.extend([
                {"id": {"targetConfigured": {"label": label}}, "configured": {},
                 "children": [completed_id]},
                {"id": completed_id, "completed": {"success": True,
                 "outputGroup": [{"name": "default", "fileSets": [{"id": str(index)}]}]}},
                {"id": {"namedSet": {"id": str(index)}}, "namedSetOfFiles": {
                    "files": [{"name": name, "uri": path.as_uri()}]}},
            ])
            output = path.relative_to(self.root / "base/execroot/agent").as_posix()
            self.spawns.append({"mnemonic": "GoLink", "targetLabel": label, "runner": "local",
                                "listedOutputs": [output], "actualOutputs": [{"path": output,
                                "digest": {"hash": benchmark.sha(path), "hashFunctionName": "SHA-256",
                                           "sizeBytes": str(path.stat().st_size)}}]})
        self.events.append({"id": {"buildFinished": {}}, "finished": {"overallSuccess": True},
                            "lastMessage": True})
        self.spawns.append({"mnemonic": "GoCompilePkg", "runner": "local"})

    def save(self):
        (self.root / "bep.jsonl").write_text("\n".join(json.dumps(row) for row in self.events) + "\n")
        (self.root / "execution.json").write_text("\n".join(json.dumps(row) for row in self.spawns))

    @staticmethod
    def output(label, fields=None):
        fields = fields or wide.EXPECTED
        return (wide.TARGETS[label] + " {version} - Commit: {commit} - Serialization version: "
                "{serialization} - Go version: {go}\n").format(**fields).encode()

    def simulate(self, argv, **kwargs):
        label = next(label for label, path in self.binaries.items() if str(path) == argv[0])
        self.assertEqual(argv, [str(self.binaries[label]), "version"])
        self.assertEqual(kwargs["timeout"], 30)
        self.assertEqual(kwargs["env"]["DD_FX_TRACING_ENABLED"], "false")
        self.assertNotIn("DD_API_KEY", kwargs["env"])
        self.assertNotIn("PACKAGE_VERSION", kwargs["env"])
        self.assertTrue(Path(kwargs["cwd"]).is_relative_to(self.root))
        return mock.Mock(returncode=0, stdout=self.output(label), stderr=b"")

    def test_all_three_exact_reachable_outputs_and_producers(self):
        self.save()
        self.assertEqual(wide.select_executables(self.root), self.binaries)
        proof = wide.producer_evidence(self.root, self.binaries)
        self.assertEqual(set(proof["targets"]), set(wide.TARGETS))
        self.assertTrue(all(row["uncached_link_producers"] == 1 for row in proof["targets"].values()))

    def test_each_missing_target_or_wrong_expansion_rejected(self):
        original = copy.deepcopy(self.events)
        for index in range(3):
            self.events = copy.deepcopy(original)
            self.events[0]["children"].pop(index)
            self.save()
            with self.assertRaisesRegex(ValueError, "reachable BEP"):
                wide.select_executables(self.root)

    def test_crosswired_completion_cannot_authorize_unreachable_target(self):
        self.events[1]["children"] = copy.deepcopy(self.events[4]["children"])
        self.save()
        with self.assertRaisesRegex(ValueError, "another target"):
            wide.select_executables(self.root)

    def test_global_basename_outside_target_closure_is_ignored(self):
        self.events[2]["completed"]["outputGroup"][0]["fileSets"] = []
        self.save()
        with self.assertRaisesRegex(ValueError, "reachable executable"):
            wide.select_executables(self.root)

    def test_missing_cyclic_duplicate_or_incomplete_output_sets_rejected(self):
        original = copy.deepcopy(self.events)
        for kind in ("missing", "cyclic", "duplicate", "incomplete"):
            with self.subTest(kind=kind):
                self.events = copy.deepcopy(original)
                if kind == "missing":
                    self.events.pop(3)
                elif kind == "cyclic":
                    self.events[3]["namedSetOfFiles"]["fileSets"] = [{"id": "0"}]
                elif kind == "duplicate":
                    self.events.insert(-1, copy.deepcopy(self.events[3]))
                else:
                    self.events[2]["completed"]["outputGroup"][0]["incomplete"] = True
                self.save()
                with self.assertRaises(ValueError):
                    wide.select_executables(self.root)

    def test_nonlocal_missing_and_escaping_output_rejected(self):
        outside = self.root / "cluster-agent"
        outside.write_bytes(b"outside")
        for uri in ("https://invalid/cluster-agent", outside.as_uri(),
                    (self.root / "missing").as_uri()):
            self.events[3]["namedSetOfFiles"]["files"][0]["uri"] = uri
            self.save()
            with self.assertRaises((ValueError, OSError)):
                wide.select_executables(self.root)

    def test_incomplete_or_failed_bep_rejected(self):
        original = copy.deepcopy(self.events)
        for events in (original[:-1], original[:-1] + [{"id": {"buildFinished": {}},
                       "finished": {"overallSuccess": False}, "lastMessage": True}]):
            self.events = events
            self.save()
            with self.assertRaises(ValueError):
                wide.select_executables(self.root)

    def test_missing_duplicate_wrong_owner_cached_failed_link_rejected(self):
        original = copy.deepcopy(self.spawns)
        variants = [original[1:], original + [original[0]]]
        for patch in ({"targetLabel": list(wide.TARGETS)[1]}, {"cacheHit": True},
                      {"runner": "disk cache hit"}, {"runner": ""}, {"mnemonic": "Other"},
                      {"exitCode": 1}, {"status": "FAILED"}):
            changed = copy.deepcopy(original)
            changed[0].update(patch)
            variants.append(changed)
        for rows in variants:
            with self.subTest(rows=rows):
                self.spawns = rows
                self.save()
                with self.assertRaises(ValueError):
                    wide.producer_evidence(self.root, self.binaries)

    def test_bad_missing_duplicate_or_unmatched_output_digest_rejected(self):
        original = copy.deepcopy(self.spawns)
        for kind in ("missing", "duplicate", "hash", "size", "algorithm"):
            self.spawns = copy.deepcopy(original)
            actual = self.spawns[0]["actualOutputs"]
            if kind == "missing":
                actual.clear()
            elif kind == "duplicate":
                actual.append(copy.deepcopy(actual[0]))
            else:
                field = {"hash": "hash", "size": "sizeBytes", "algorithm": "hashFunctionName"}[kind]
                actual[0]["digest"][field] = {"hash": "0" * 64, "size": "999", "algorithm": "MD5"}[kind]
            self.save()
            with self.assertRaises(ValueError):
                wide.producer_evidence(self.root, self.binaries)

    def test_cached_compile_alone_rejected(self):
        self.spawns[-1]["cacheHit"] = True
        self.save()
        with self.assertRaisesRegex(ValueError, "GoCompilePkg"):
            wide.producer_evidence(self.root, self.binaries)

    def test_version_exact_fields_prefix_exit_stderr_and_extra_lines(self):
        for label in wide.TARGETS:
            self.assertEqual(wide.validate_version(label, 0, self.output(label), b""), wide.EXPECTED)
            for field in wide.EXPECTED:
                with self.assertRaises(ValueError):
                    wide.validate_version(label, 0, self.output(label, wide.EXPECTED | {field: "wrong"}), b"")
            for code, out, err in ((1, self.output(label), b""), (0, self.output(label), b"warning"),
                                   (0, self.output(label) + b"extra\n", b""), (0, b"", b""),
                                   (0, b"Other " + self.output(label), b""), (0, b"\xff", b"")):
                with self.assertRaises(ValueError):
                    wide.validate_version(label, code, out, err)

    def test_mocked_three_version_commands_isolate_environment_and_preserve_files(self):
        self.save()
        with mock.patch.object(wide.subprocess, "run", side_effect=self.simulate) as run:
            result = wide.inspect(self.root, {"DD_API_KEY": "never-inherited", "PACKAGE_VERSION": "bad"})
        self.assertEqual(run.call_count, 3)
        self.assertEqual(result["status"], "PASS")
        self.assertTrue(result["all_executables_unchanged"])

    def test_owned_home_tmp_or_cwd_writes_fail(self):
        for child in ("home", "tmp", "cwd"):
            with self.subTest(child=child):
                # Each subcase owns a fresh oracle directory; previous evidence is not overwritten.
                case = self.root / child
                case.mkdir()
                with mock.patch.object(wide, "select_executables", return_value=self.binaries), \
                     mock.patch.object(wide, "producer_evidence", return_value={}):
                    def mutate(argv, **kwargs):
                        sandbox = Path(kwargs["cwd"]).parent
                        (sandbox / child / "unexpected").write_text("write")
                        return self.simulate(argv, **kwargs)
                    with mock.patch.object(wide.subprocess, "run", side_effect=mutate):
                        result = wide.inspect(case, {})
                self.assertEqual(result["status"], "FAIL")

    def test_executable_mutation_fails_even_when_version_matches(self):
        self.save()
        def mutate(argv, **kwargs):
            ran = self.simulate(argv, **kwargs)
            Path(argv[0]).write_bytes(b"changed")
            return ran
        with mock.patch.object(wide.subprocess, "run", side_effect=mutate):
            result = wide.inspect(self.root, {})
        self.assertEqual(result["status"], "FAIL")
        self.assertFalse(result["all_executables_unchanged"])

    def test_timeout_preserves_failure_and_partial_output(self):
        self.save()
        with mock.patch.object(wide.subprocess, "run", side_effect=subprocess.TimeoutExpired(
                ["fixture", "version"], 30, output=b"partial", stderr=b"err")):
            result = wide.inspect(self.root, {})
        self.assertEqual(result["status"], "FAIL")
        self.assertEqual(len(result["targets"]), 3)
        self.assertEqual((self.root / "wide-three-behavior/cluster-agent/stdout").read_bytes(), b"partial")

    def test_bad_producer_prevents_all_behavior_execution(self):
        self.spawns.pop(0)
        self.save()
        with mock.patch.object(wide.subprocess, "run") as run:
            result = wide.inspect(self.root, {})
        run.assert_not_called()
        self.assertEqual(result["status"], "FAIL")

    def test_runner_routes_wide_oracle_without_normalizer(self):
        with mock.patch.object(wide, "inspect", return_value={"status": "fixture"}) as inspect:
            self.assertEqual(workload_smoke.executable_oracle("datadog_wide_three", self.root, {}),
                             {"status": "fixture"})
        inspect.assert_called_once_with(self.root, {})

    def test_runner_rejects_source_binary_mutation_and_shutdown_failure(self):
        contract = json.loads((Path(__file__).resolve().parents[2] /
                              "docs/skywalker/benchmark-contract.json").read_text())
        pin = contract["workloads"]["datadog_wide_three"]
        bazel = self.root / "bazel-nonexecutable-fixture"
        for kind in ("source", "binary", "shutdown", "shutdown-launch"):
            with self.subTest(kind=kind):
                bazel.write_bytes(b"bazel-fixture")
                run = self.root / ("runner-" + kind)
                command = {"name": "datadog_wide_three", "source_revision": pin["revision"],
                           "git_tree": pin["git_tree"], "executed": False, "cwd": str(self.root),
                           "inventory": "unused", "inventory_sha256": "unused", "environment": {},
                           "create_new_directories": [str(run / "tmp")],
                           "argv": [str(bazel), "--output_base=" + str(run / "base"),
                                    "build", "--", *wide.TARGETS],
                           "shutdown_argv": [str(bazel), "--output_base=" + str(run / "base"), "shutdown"]}
                manifest = {"status": "PREPARED_NOT_EXECUTED", "binary": str(bazel),
                            "binary_sha256": benchmark.sha(bazel), "commands": [command]}
                def execute(argv, cwd, env, root, *args):
                    if "build" in argv:
                        (root / "bep.jsonl").write_text("\n".join(json.dumps(row) for row in self.events))
                        if kind == "binary":
                            bazel.write_bytes(b"changed")
                    elif kind == "binary":
                        self.fail("changed executable must never be invoked for shutdown")
                    elif kind == "shutdown-launch":
                        raise OSError("fixture shutdown launch failure")
                    return {"returncode": 1 if kind == "shutdown" and "shutdown" in argv else 0}
                after = {"new": {"kind": "file"}} if kind == "source" else {}
                with mock.patch.object(workload_smoke.workload_commands, "verify_snapshot"), \
                     mock.patch.object(benchmark, "snapshot", side_effect=[{}, after]), \
                     mock.patch.object(benchmark, "execute", side_effect=execute), \
                     mock.patch.object(workload_smoke, "executable_oracle", return_value={"status": "PASS"}):
                    self.assertFalse(workload_smoke.run(manifest, "datadog_wide_three"))
                result = json.loads((run / "result.json").read_text())
                self.assertEqual(result["qualification"], "M3_HOLD")
                self.assertEqual(result["status"], "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE")


if __name__ == "__main__":
    unittest.main()
