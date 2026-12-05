"""Direct adversarial and sequencing checks. No Bazel/normalizer process is launched."""
import copy
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import m3_normalizer_reuse as reuse


class ReuseOracleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.phase = self.root / "phase"
        self.phase.mkdir()
        self.h = reuse.helpers()
        self.payload = b"normalizer fixture, never executed"
        self.artifact = {"workspace": "_main", "output": "bazel-out/k8-fastbuild/bin/pkg/normalize_cmd",
                         "logical_bytes": len(self.payload), "sha256": hashlib.sha256(self.payload).hexdigest()}
        self.row = {"mnemonic": "GoLink", "targetLabel": self.h.m3_normalizer.LABEL,
                    "listedOutputs": [self.artifact["output"]], "cacheHit": True, "runner": "disk cache hit",
                    "actualOutputs": [{"path": self.artifact["output"], "digest": {
                        "hashFunctionName": "SHA-256", "hash": self.artifact["sha256"],
                        "sizeBytes": str(len(self.payload))}}]}
        self.allowed = {reuse.action_id(self.row): reuse.output_fingerprint(self.row)}
        self.server = ("pid:[42]", 10, 100)
        self.first = {"invocation": "00000000-0000-0000-0000-000000000001",
                      "instance_id": "00000000-0000-0000-0000-000000000010", "num_builds": 1}
        self.second = {"invocation": "00000000-0000-0000-0000-000000000002",
                       "instance_id": self.first["instance_id"], "num_builds": 2}

    def log(self, rows, phase=None):
        path = (phase or self.phase) / "execution.json"
        path.write_text("\n".join(json.dumps(row) for row in rows), encoding="utf-8")
        return path

    def bep(self, phase=None, metrics=None):
        completed = {"targetCompleted": {"label": self.h.m3_normalizer.LABEL}}
        metrics = metrics or {"cumulativeMetrics": {"instanceId": self.first["instance_id"], "numBuilds": 1},
                              "actionSummary": {"actionData": [{"mnemonic": "BazelWorkspaceStatusAction", "actionsExecuted": "1"}]}}
        events = [
            {"id": {"started": {}}, "started": {"uuid": self.first["invocation"]}},
            {"id": {"pattern": {"pattern": [self.h.m3_normalizer.LABEL]}}, "expanded": {},
             "children": [{"targetConfigured": {"label": self.h.m3_normalizer.LABEL}}]},
            {"id": {"targetConfigured": {"label": self.h.m3_normalizer.LABEL}}, "configured": {}, "children": [completed]},
            {"id": completed, "completed": {"success": True,
                "outputGroup": [{"name": "default", "fileSets": [{"id": "root"}]}]}},
            {"id": {"namedSet": {"id": "root"}}, "namedSetOfFiles": {"files": [{"name": "pkg/normalize_cmd",
                "pathPrefix": ["bazel-out", "k8-fastbuild", "bin"], "digest": self.artifact["sha256"],
                "length": str(len(self.payload)), "uri": "bytestream://metadata-only"}]}},
            {"id": {"buildMetrics": {}}, "buildMetrics": metrics},
            {"id": {"buildFinished": {}}, "finished": {"overallSuccess": True}, "lastMessage": True}]
        path = (phase or self.phase) / "bep.jsonl"
        path.write_text("\n".join(json.dumps(row) for row in events), encoding="utf-8")
        return path

    def test_resident_requires_empty_log_even_when_every_spawn_is_cached(self):
        self.assertEqual(reuse.reuse_actions(self.log([]), self.allowed, empty=True)["physical_spawns"], 0)
        with self.assertRaisesRegex(ValueError, "re-entered"):
            reuse.reuse_actions(self.log([self.row]), self.allowed, empty=True)

    def test_restart_accepts_exact_cached_subset_or_empty_without_claiming_producer(self):
        self.assertEqual(reuse.reuse_actions(self.log([self.row]), self.allowed)["cached_GoLink"], 1)
        self.assertEqual(reuse.reuse_actions(self.log([]), self.allowed)["uncached_GoLink"], 0)

    def test_prepare_requires_complete_seed_set(self):
        with self.assertRaisesRegex(ValueError, "complete"):
            reuse.reuse_actions(self.log([]), self.allowed, complete=True)
        reuse.reuse_actions(self.log([self.row]), self.allowed, complete=True)

    def test_duplicate_wrong_owner_mnemonic_or_output_is_rejected(self):
        cases = [[self.row, self.row]]
        for key, value in (("targetLabel", "//wrong:owner"), ("mnemonic", "GoCompilePkg"),
                           ("listedOutputs", ["bazel-out/other"]), ("listedOutputs", ["../escape"])):
            cases.append([dict(self.row, **{key: value})])
        for rows in cases:
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                reuse.reuse_actions(self.log(rows), self.allowed)

    def test_reexecution_failure_and_unregistered_cache_rejected(self):
        for key, value in (("cacheHit", False), ("cacheHit", 1), ("runner", "remote cache hit"),
                           ("runner", "linux-sandbox"), ("exitCode", 1), ("exitCode", False), ("status", "FAIL")):
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                reuse.reuse_actions(self.log([dict(self.row, **{key: value})]), self.allowed)

    def test_every_cached_output_is_bound_not_only_normalizer_link(self):
        compile_row = dict(self.row, mnemonic="GoCompilePkg", targetLabel="//pkg:library")
        allowed = {reuse.action_id(compile_row): reuse.output_fingerprint(compile_row)}
        corrupted = copy.deepcopy(compile_row)
        corrupted["actualOutputs"][0]["digest"]["hash"] = "f" * 64
        with self.assertRaisesRegex(ValueError, "outputs differ"):
            reuse.reuse_actions(self.log([corrupted]), allowed)
        for outputs in ([], compile_row["actualOutputs"] * 2, [{"path": "../escape"}]):
            with self.assertRaises(ValueError):
                reuse.reuse_actions(self.log([dict(compile_row, actualOutputs=outputs)]), allowed)

    def test_malformed_truncated_or_duplicate_json_fails_streaming_oracle(self):
        for suffix in ('{"x":', '{"x":1,"x":2}', '{"x":NaN}', 'garbage'):
            path = self.log([])
            path.write_text(suffix)
            with self.subTest(suffix=suffix), self.assertRaises(ValueError):
                reuse.reuse_actions(path, self.allowed)

    def test_seed_has_exactly_sixteen_unique_spawn_identities(self):
        rows = []
        for index in range(16):
            row = copy.deepcopy(self.row)
            row["listedOutputs"] = ["bazel-out/out%d" % index]
            rows.append(row)
        self.assertEqual(len(reuse.seed_actions(self.log(rows))), 16)
        for values in (rows[:-1], rows + [self.row], rows[:-1] + rows[:1]):
            with self.assertRaises(ValueError):
                reuse.seed_actions(self.log(values))

    def test_resident_process_start_identity_uuid_and_build_counter_must_match(self):
        reuse.check_transition("resident_noop", self.server, self.server, self.first, self.second)
        for identity, metric in ((self.server[:-1] + (101,), self.second),
                                 (self.server, dict(self.second, instance_id=self.first["invocation"])),
                                 (self.server, dict(self.second, num_builds=1)),
                                 (self.server, dict(self.second, invocation=self.first["invocation"]))):
            with self.assertRaises(ValueError):
                reuse.check_transition("resident_noop", self.server, identity, self.first, metric)

    def test_restart_requires_both_changed_native_process_and_changed_bep_instance(self):
        next_server = self.server[:-1] + (200,)
        next_metrics = dict(self.second, instance_id="00000000-0000-0000-0000-000000000020", num_builds=1)
        reuse.check_transition("restart_reuse", self.server, next_server, self.first, next_metrics)
        for identity, metric in ((self.server, next_metrics), (next_server, self.second),
                                 (next_server, dict(next_metrics, num_builds=2))):
            with self.assertRaises(ValueError):
                reuse.check_transition("restart_reuse", self.server, identity, self.first, metric)

    def test_server_pid_file_alone_timeout_mixed_servers_and_wrong_base_fail(self):
        server = {"status": "validated", "pid": 10, "start_ticks": 100,
                  "pid_namespace": "pid:[42]", "output_base": str(self.root / "base")}
        value = {"returncode": 0, "timed_out": False, "accounting_errors": [], "instance": {"servers": [server]}}
        self.assertEqual(reuse.server_identity(value, self.root / "base"), self.server)
        for rows in ([dict(server, status="stale")], [dict(server, output_base="/other")],
                     [server, dict(server, start_ticks=101)], [dict(server, pid=True)]):
            with self.assertRaises(ValueError):
                reuse.server_identity(dict(value, instance={"servers": rows}), self.root / "base")
        with self.assertRaises(ValueError):
            reuse.server_identity(dict(value, timed_out=True), self.root / "base")

    def test_metrics_reject_missing_duplicate_invalid_uuid_and_negative_count(self):
        path = self.bep()
        self.assertEqual(reuse.build_metrics(path)["actions"], {"BazelWorkspaceStatusAction": 1})
        events = [json.loads(line) for line in path.read_text().splitlines()]
        for mutation in ("missing", "duplicate", "uuid", "negative", "boolean"):
            value = copy.deepcopy(events)
            if mutation == "missing":
                value.pop(5)
            elif mutation == "duplicate":
                value.append(value[5])
            elif mutation == "uuid":
                value[5]["buildMetrics"]["cumulativeMetrics"]["instanceId"] = "not-uuid"
            else:
                value[5]["buildMetrics"]["actionSummary"]["actionData"][0]["actionsExecuted"] = -1 if mutation == "negative" else True
            path.write_text("\n".join(json.dumps(row) for row in value))
            with self.subTest(mutation=mutation), self.assertRaises((ValueError, KeyError)):
                reuse.build_metrics(path)

    def test_minimal_noop_seals_absence_without_any_executable_read(self):
        self.log([])
        self.bep()
        (self.phase / "console.log").write_text("")
        with mock.patch.object(self.h.benchmark, "sha", side_effect=AssertionError("no executable read")):
            result = reuse.inspect_phase(self.root, self.phase, self.artifact, "minimal", "upstream",
                                        self.allowed, "resident_noop", {})
        self.assertFalse(result["output"]["observation"]["present"])
        self.assertTrue((self.phase / "physical-artifact-observation.json").is_file())

    def test_physical_presence_fails_before_hashing_or_noop_acceptance(self):
        binary = self.h.m3_normalizer_warm.artifact_path(self.root, self.artifact)
        binary.parent.mkdir(parents=True)
        binary.write_bytes(self.payload)
        with mock.patch.object(self.h.benchmark, "sha", side_effect=AssertionError("must lstat first")):
            with self.assertRaisesRegex(ValueError, "physically materialized"):
                reuse.inspect_phase(self.root, self.phase, self.artifact, "minimal", "upstream", {}, "resident_noop", {})
        self.assertTrue(reuse.read(self.phase / "physical-artifact-observation.json")["present"])

    def test_internal_reexecution_is_not_hidden_by_an_empty_spawn_log(self):
        self.log([])
        self.bep(metrics={"cumulativeMetrics": {"instanceId": self.first["instance_id"], "numBuilds": 1},
                          "actionSummary": {"actionData": [{"mnemonic": "RunfilesTree", "actionsExecuted": 1}]}})
        (self.phase / "console.log").write_text("")
        with self.assertRaisesRegex(ValueError, "unexpected logical action"):
            reuse.inspect_phase(self.root, self.phase, self.artifact, "minimal", "upstream", {}, "resident_noop", {})

    def test_cumulative_paging_operations_are_not_subtracted_across_restart(self):
        first = dict.fromkeys(("serializations", "deserializations", "publications", "evictions", "failures",
                               "synchronousColdReads", "cleanupFailures", "pressureEvictions"), 10)
        second = dict.fromkeys(first, 12)
        self.assertEqual(set(reuse.paging_delta("resident_noop", first, second)["delta"].values()), {2})
        self.assertNotIn("delta", reuse.paging_delta("restart_reuse", first, dict.fromkeys(first, 0)))
        with self.assertRaises(ValueError):
            reuse.paging_delta("resident_noop", first, dict.fromkeys(first, 0))

    def test_template_has_exact_twelve_cases_without_live_candidate_pin(self):
        template = reuse.read(Path(reuse.__file__).with_name("m3-normalizer-reuse-v1-template.json"))
        self.assertEqual(template["cases"], list(reuse.CASES))
        self.assertEqual(template["timeouts"], reuse.TIMEOUTS)
        self.assertEqual(template["unqualified"], reuse.UNQUALIFIED)
        self.assertEqual(set(template["runtime_files"]), set(reuse.FILES))
        self.assertEqual(template["candidate"]["binary_sha256"], "REGISTER_SHA256")

    def test_phase_commands_preserve_every_semantic_option_and_owned_root(self):
        old = str(self.root / "old")
        base = {"argv": ["/binary/upstream", "--output_base=" + old + "/base", "build", "--jobs=1",
                         "--disk_cache=" + old + "/disk-cache", "--remote_download_outputs=minimal",
                         "--build_event_json_file=" + old + "/bep.jsonl", "--execution_log_json_file=" + old + "/execution.json",
                         "--profile=" + old + "/profile.json.gz", "--@rules_go//go/config:pure=true", "--", self.h.m3_normalizer.LABEL],
                "shutdown_argv": ["/binary/upstream", "--output_base=" + old + "/base", "shutdown"],
                "create_new_directories": [old + "/tmp"], "environment": {"TMP": old + "/tmp"}}
        for case in reuse.CASES:
            _, arm, mode = reuse.split_case(case)
            root = self.root / "new" / case
            first = reuse.phase_command(base, root, arm, mode, "preparation", "/binary/pinned")
            second = reuse.phase_command(base, root, arm, mode, "measured", "/binary/pinned")
            def semantic(command):
                return [arg for arg in command["argv"] if not arg.startswith(("--build_event_json_file=", "--execution_log_json_file=", "--profile="))]
            self.assertEqual(semantic(first), semantic(second))
            self.assertEqual(first["shutdown_argv"], second["shutdown_argv"])
            self.assertIn("--remote_download_outputs=" + mode, first["argv"])
            self.assertEqual(first["argv"][-1], self.h.m3_normalizer.LABEL)
            self.assertFalse(any(old in arg for arg in first["argv"]))

    def test_bundle_rejects_tampered_extra_and_escaping_members(self):
        bundle = self.root / "bundle"
        bundle.mkdir()
        (bundle / "proof").write_text("original")
        index = bundle / "bundle-sha256.json"
        reuse.dump(index, {"files": {"proof": reuse.sha(bundle / "proof")}})
        digest = reuse.sha(index)
        reuse.verify_bundle(bundle, digest)
        (bundle / "extra").write_text("unregistered")
        with self.assertRaisesRegex(ValueError, "unregistered"):
            reuse.verify_bundle(bundle, digest)
        (bundle / "extra").unlink()
        (bundle / "proof").write_text("mutated")
        with self.assertRaisesRegex(ValueError, "changed"):
            reuse.verify_bundle(bundle, digest)

    def test_costs_preserve_failed_operation_and_monotonic_order(self):
        costs = reuse.Costs()
        self.assertEqual(costs.call("capture", lambda: 3), 3)
        with self.assertRaises(ValueError):
            costs.call("failed", lambda: (_ for _ in ()).throw(ValueError("failure")))
        self.assertEqual([span["operation"] for span in costs.spans], ["capture", "failed"])
        self.assertLessEqual(costs.spans[0]["end_ns"], costs.spans[1]["start_ns"])


class SequenceTest(unittest.TestCase):
    def setUp(self):
        self.fixture = ReuseOracleTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)

    def simulate(self, state, mode, fault=None):
        """Exercise the real state sequence/oracles; only native launch and host admission are fake."""
        f, h = self.fixture, self.fixture.h
        root, frozen, source = f.root / "run", f.root / "frozen", f.root / "source"
        seed = frozen / "provenance/seed"
        seed.mkdir(parents=True)
        source.mkdir()
        (source / "input").write_text("immutable")
        binary = f.root / "bazel-not-executable"
        binary.write_bytes(b"not executed")
        registration = f.root / "registration.json"
        registration.write_text("{}")
        registration_identity = {"path": str(registration), "sha256": reuse.sha(registration)}
        rows = [copy.deepcopy(f.row)]
        for index in range(15):
            row = copy.deepcopy(f.row)
            row["mnemonic"] = "GoCompilePkg"
            row["listedOutputs"] = ["bazel-out/library%d.a" % index]
            row["actualOutputs"][0]["path"] = row["listedOutputs"][0]
            rows.append(row)
        f.log(rows, seed)
        metric = {"cumulativeMetrics": {"instanceId": f.first["instance_id"], "numBuilds": 1},
                  "actionSummary": {"actionData": [
                      {"mnemonic": "BazelWorkspaceStatusAction", "actionsExecuted": 1},
                      {"mnemonic": "GoCompilePkg", "actionsExecuted": 15},
                      {"mnemonic": "GoLink", "actionsExecuted": 1}]}}
        f.bep(seed, metric)
        (seed / "normalizer-behavior").mkdir()
        expected = {"output": {"name": "test-switch"}, "output_sha256": "e" * 64}
        reuse.dump(seed / "normalizer-behavior/result.json", expected)
        commands = {name: {"argv": [str(binary), "build", name], "cwd": str(source), "environment": {},
                           "shutdown_argv": [str(binary), "shutdown"]}
                    for name in ("preparation", "measured", "late-retrieval")}
        context = {"root": root, "state": state, "arm": "upstream", "mode": mode,
                   "commands": commands, "binary": str(binary), "binary_sha256": reuse.sha(binary),
                   "proof": {"artifact": f.artifact}, "frozen": frozen, "inventory": f.root / "inventory",
                   "baseline": {"root": str(f.root / "baseline"), "logical_bytes": 1, "inventory_sha256": "a" * 64}}
        order, live = [], {"running": False, "pid": 10, "start": 100, "builds": 0}

        def execute(argv, cwd, env, directory, timeout, marker, interval):
            name = directory.name
            order.append(name)
            (directory / "console.log").write_text("")
            if "shutdown" in name:
                live["running"] = False
                return {"returncode": 0, "timed_out": False, "wall_seconds": 0.1}
            if not live["running"] or (fault == "changed-daemon" and name == "measured"):
                if name != "preparation":
                    live.update(pid=11, start=200, builds=0)
                live["running"] = True
            live["builds"] += 1
            for owned in ("base", "user"):
                (root / owned).mkdir(exist_ok=True)
            (directory / "profile.json.gz").write_bytes(b"captured-native-profile-placeholder")
            f.log(rows if name == "preparation" else [], directory)
            current = copy.deepcopy(metric)
            current["cumulativeMetrics"] = {
                "instanceId": f.first["instance_id"] if live["pid"] == 10 else "00000000-0000-0000-0000-000000000020",
                "numBuilds": live["builds"]}
            if name != "preparation":
                current["actionSummary"]["actionData"] = metric["actionSummary"]["actionData"][:1]
            path = f.bep(directory, current)
            invocation = {"preparation": 1, "measured": 2, "late-retrieval": 3}[name]
            events = [json.loads(line) for line in path.read_text().splitlines()]
            events[0]["started"]["uuid"] = "00000000-0000-0000-0000-%012d" % invocation
            path.write_text("\n".join(json.dumps(event) for event in events))
            if mode == "toplevel" or name == "late-retrieval":
                if name == "late-retrieval":
                    self.assertTrue((root / "measured/physical-artifact-observation.json").is_file())
                artifact = h.m3_normalizer_warm.artifact_path(root, f.artifact)
                artifact.parent.mkdir(parents=True, exist_ok=True)
                artifact.write_bytes(f.payload)
            server = {"status": "validated", "output_base": str(root / "base"), "pid_namespace": "pid:[42]",
                      "pid": live["pid"], "start_ticks": live["start"]}
            if fault == "registration-changed" and name == "measured":
                registration.write_text('{"changed":true}')
            return {"returncode": 1 if fault == "measured-fails" and name == "measured" else 0,
                    "timed_out": False, "accounting_errors": [], "instance": {"servers": [server]}, "wall_seconds": 0.2}

        def behavior(*args):
            order.append("behavior")
            self.assertTrue((root / "measured/physical-artifact-observation.json").is_file())
            if mode == "minimal":
                self.assertIn("late-retrieval", order)
            return dict(expected, status="PASS")

        def clone(source, destination, inventory, digest):
            destination.mkdir()
            return {"hardlinks_used": False}

        actual_cache_identity = reuse.cache_identity
        cache_calls = [0]
        def cache_identity(path):
            cache_calls[0] += 1
            value = actual_cache_identity(path)
            if fault == "reset-cache" and cache_calls[0] > 1:
                value["base"]["inode"] += 1
            return value

        with ExitStack() as stack:
            patches = [
                mock.patch.object(reuse, "validate", return_value=context),
                mock.patch.object(reuse.sys, "platform", "linux"),
                mock.patch.object(reuse.shutil, "disk_usage", return_value=type("Disk", (), {"free": 100 * 1024**3})()),
                mock.patch.object(h.benchmark, "foreign_builds", return_value=[]),
                mock.patch.object(h.benchmark, "execute", side_effect=execute),
                mock.patch.object(h.m3_normalizer_warm, "clone_cache", side_effect=clone),
                mock.patch.object(h.m3_normalizer_warm, "run_behavior", side_effect=behavior),
                mock.patch.object(h.m3_normalizer_warm, "verify_cache"),
                mock.patch.object(reuse, "verify_runtime"), mock.patch.object(reuse, "verify_bundle"),
                mock.patch.object(reuse, "cache_identity", side_effect=cache_identity),
                mock.patch.object(reuse, "stopped_identity", side_effect=lambda identity: not live["running"]),
                mock.patch.object(reuse, "daemon_boundary", side_effect=lambda path: {"status": "validated"} if live["running"] else None)]
            for patch in patches:
                stack.enter_context(patch)
            result = reuse.run({}, state + "-upstream-" + mode, registration_identity)
        return result, order

    def test_resident_minimal_never_retrieves_or_executes_between_prepare_and_measure(self):
        result, order = self.simulate("resident_noop", "minimal")
        self.assertEqual(order, ["preparation", "measured", "late-retrieval", "behavior", "final-shutdown"])
        self.assertEqual(result["status"], "NORMALIZER_REUSE_CAPABILITY_PASS")
        self.assertIn("semantic graph persistence", result["unqualified"])

    def test_restart_minimal_stops_old_daemon_and_preserves_mode_before_measure(self):
        result, order = self.simulate("restart_reuse", "minimal")
        self.assertEqual(order, ["preparation", "preparation-shutdown", "measured", "late-retrieval", "behavior", "final-shutdown"])
        self.assertEqual(result["status"], "NORMALIZER_REUSE_CAPABILITY_PASS")

    def test_toplevel_needs_no_extra_retrieval_build(self):
        result, order = self.simulate("resident_noop", "toplevel")
        self.assertEqual(order, ["preparation", "measured", "behavior", "final-shutdown"])
        self.assertEqual(result["status"], "NORMALIZER_REUSE_CAPABILITY_PASS")

    def test_accidental_resident_daemon_restart_fails_without_behavior_and_still_shuts_down(self):
        result, order = self.simulate("resident_noop", "minimal", "changed-daemon")
        self.assertEqual(order, ["preparation", "measured", "final-shutdown"])
        self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
        self.assertIn("changed/restarted", result["error"])

    def test_namespace_reset_fails_before_measured_build_and_still_shuts_down(self):
        result, order = self.simulate("resident_noop", "minimal", "reset-cache")
        self.assertEqual(order, ["preparation", "final-shutdown"])
        self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
        self.assertIn("reset between builds", result["error"])

    def test_failed_measurement_is_preserved_and_never_followed_by_behavior(self):
        result, order = self.simulate("resident_noop", "minimal", "measured-fails")
        self.assertEqual(order, ["preparation", "measured", "final-shutdown"])
        self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
        self.assertTrue(result["provenance_and_shutdown_passed"])

    def test_registration_mutation_blocks_more_builds_but_does_not_skip_owned_shutdown(self):
        result, order = self.simulate("resident_noop", "minimal", "registration-changed")
        self.assertEqual(order, ["preparation", "measured", "final-shutdown"])
        self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
        self.assertIn("registration changed", result["cleanup_or_provenance_error"])


if __name__ == "__main__":
    unittest.main()
