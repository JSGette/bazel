"""Pure raw-evidence and adversarial fixtures. No native process is executed."""
import copy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import m3_normalizer_minimal_edits as minimal


def digest(data):
    return hashlib.sha256(data).hexdigest()


class MinimalEditsTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.baseline = {"normalizer": {"description": "Switch profile", "name": "test-switch"},
            "schema": {"$defs": {"ProfileDefinition": {"properties": {"description": {"type": "string"}}}}}}
        output = "bazel-out/k8-fastbuild/bin/" + minimal.edits.PREFIX + "normalize_cmd/normalize_cmd_/normalize_cmd"
        self.manifest = {"baseline_behavior": self.baseline, "seed_artifact": {
            "workspace": "_main", "output": output, "sha256": digest(self.payload(minimal.NORMALIZER)),
            "logical_bytes": len(self.payload(minimal.NORMALIZER))}}
        self.server = ("pid:[42]", 100, 200)

    def put(self, path, value):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(value), encoding="utf-8")

    def payload(self, label, changed=False):
        return (minimal.BASENAMES[label] + (" mutated" if changed else " original")).encode()

    def row(self, mnemonic, label, output, payload=b"object", cached=False):
        return {"mnemonic": mnemonic, "targetLabel": label, "listedOutputs": [output],
            "cacheHit": cached, "runner": "disk cache hit" if cached else "linux-sandbox",
            "actualOutputs": [{"path": output, "digest": {"hashFunctionName": "SHA-256",
                "hash": digest(payload), "sizeBytes": str(len(payload))}}]}

    def write_rows(self, phase, rows):
        (self.root / phase / "execution.json").write_text(
            "\n".join(json.dumps(row) for row in rows), encoding="utf-8")

    def observation(self, label, present, changed=False):
        path = self.root / "base/execroot/_main" / minimal.output_paths(self.manifest)[label]
        row = {"path": str(path), "present": present, "kind": "regular" if present else "absent",
            "logical_bytes": len(self.payload(label, changed)) if present else 0,
            "allocated_bytes": 4096 if present else 0, "measurement": minimal.MEASUREMENT}
        if present:
            row.update(device=1, inode=100 + minimal.TARGETS.index(label),
                       mtime_ns=200 if changed else 100, ctime_ns=200 if changed else 100)
        return row

    def phase(self, name, previous=None, kind="local", arm="upstream", schema_cached=False):
        directory = self.root / name
        directory.mkdir(parents=True, exist_ok=True)
        number = minimal.PHASES.index(name) + 1
        changed_phase = number >= 3
        rows, events = [], [{"id": {"started": {}}, "started": {
            "uuid": f"00000000-0000-0000-0000-{number:012d}"}},
            {"id": {"pattern": {"pattern": minimal.TARGETS}}, "expanded": {}, "children": [
                {"targetConfigured": {"label": label}} for label in minimal.TARGETS]}]
        before = (copy.deepcopy(previous["materialization"]["after"]) if previous else
                  {label: self.observation(label, False) for label in minimal.TARGETS})
        after = {}
        for i, label in enumerate(minimal.TARGETS):
            changed = changed_phase and (kind == "shared" or label == minimal.NORMALIZER)
            payload = self.payload(label, changed)
            relative = minimal.output_paths(self.manifest)[label]
            completion = {"targetCompleted": {"label": label}}
            events.extend([
                {"id": {"targetConfigured": {"label": label}}, "configured": {}, "children": [completion]},
                {"id": completion, "completed": {"success": True, "outputGroup": [
                    {"name": "default", "fileSets": [{"id": str(i)}]}]}},
                {"id": {"namedSet": {"id": str(i)}}, "namedSetOfFiles": {"files": [{
                    "name": relative, "digest": digest(payload), "length": str(len(payload)),
                    "uri": "bytestream://metadata-only/" + digest(payload)}]}},
            ])
            present = number != 1 or label != minimal.NORMALIZER and not schema_cached
            after[label] = self.observation(label, present, changed)
            if number == 1 or number == 3 and changed:
                rows.append(self.row("GoLink", label, relative, payload,
                    cached=number == 1 and (label == minimal.NORMALIZER or schema_cached)))
            if number > 1:
                retained = directory / "executables" / minimal.BASENAMES[label]
                retained.parent.mkdir(exist_ok=True)
                retained.write_bytes(payload)
        if number == 3:
            rows.append(self.row("GoCompilePkg", minimal.PATCHES[kind]["compile_target"], "bazel-out/pkg.a"))
        events.extend([
            {"id": {"buildMetrics": {}}, "buildMetrics": {
                "cumulativeMetrics": {"instanceId": "00000000-0000-0000-0000-000000000099", "numBuilds": number},
                "actionSummary": {"actionData": [{"mnemonic": "BazelWorkspaceStatusAction", "actionsExecuted": 1}]}}},
            {"id": {"buildFinished": {}}, "finished": {"overallSuccess": True}, "lastMessage": True}])
        (directory / "bep.jsonl").write_text("\n".join(json.dumps(row) for row in events), encoding="utf-8")
        (directory / "console.log").write_text("")
        (directory / "profile.json.gz").write_bytes(b"profile evidence")
        self.write_rows(name, rows)
        self.put(directory / "before-artifact-lstat.json", before)
        self.put(directory / "after-artifact-lstat.json", after)
        if number > 1:
            value = minimal.edits.expected_behavior(self.baseline, kind) if changed_phase else self.baseline
            probe = directory / "behavior"
            (probe / "normalized").mkdir(parents=True)
            (probe / "switch.yaml").write_bytes(minimal.helpers().m3_normalizer.INPUT)
            self.put(probe / "normalized/switch.json", value["normalizer"])
            self.put(probe / "schema.json", value["schema"])
            for command, argv in minimal.edits.behavior_commands(directory).items():
                self.put(probe / (command + "-process.json"), {"argv": argv, "returncode": 0})
                output = b"" if command == "normalizer" else ("File generated at " + str(probe / "schema.json") + "\n").encode()
                (probe / (command + ".stdout")).write_bytes(output)
                (probe / (command + ".stderr")).write_bytes(b"")
        self.put(directory / "native-result.json", {"returncode": 0, "timed_out": False,
            "accounting_errors": [], "instance": {"servers": [{"status": "validated",
                "pid_namespace": self.server[0], "pid": self.server[1], "start_ticks": self.server[2],
                "output_base": str(self.root / "base")}]}})
        if arm != "upstream":
            self.trace(name, arm)
        return self.replay(name, previous, arm)

    def trace(self, name, arm):
        events = [("request_started", "target_window=1")]
        events.extend((event, label) for label in minimal.TARGETS for event in ("target_admitted", "target_completed"))
        events.append(("request_completed", "targets=2"))
        rows = [{"event": event, "subject": label, "sequence": index + 1,
                 "invocation": "00000000-0000-0000-0001-%012d" % (minimal.PHASES.index(name) + 1)}
                for index, (event, label) in enumerate(events)]
        text = "\n".join("SKYWALKER " + json.dumps(row) for row in rows)
        if arm == "candidate_action_paging_zero":
            text += "\nSkyWalker cumulative async action-payload snapshot (publication may be pending): Snapshot[encodedResidentTargetBytes=0, failures=0, deserializations=1, evictions=1]"
            text += "\nSkyWalker cumulative unsupported registration attempts: retained fixture observation"
        (self.root / name / "console.log").write_text(text, encoding="utf-8")

    def replay(self, name, previous=None, arm="upstream"):
        return minimal.phase_summary(self.root, self.root / name, arm, None, self.manifest, previous, replay=True)

    def phases(self, kind="local", arm="upstream", schema_cached=False):
        result, previous = {}, None
        for name in minimal.PHASES:
            result[name] = self.phase(name, previous, kind, arm, schema_cached)
            previous = result[name]
        return result

    def test_registered_matrix_has_exact_four_invocations_and_distinct_scope(self):
        template = minimal.read(Path(minimal.__file__).with_name("m3-normalizer-minimal-edits-v1-template.json"))
        self.assertEqual(template["cases"], list(minimal.CASES))
        self.assertEqual(template["phases"], list(minimal.PHASES))
        self.assertEqual(template["modes"], minimal.MODES)
        self.assertEqual(len(minimal.CASES), 6)
        self.assertEqual(template["qualification"], "M3_HOLD")
        self.assertIn("whole-closure unnecessary output bytes", template["unqualified"])
        self.assertFalse(template["performance_claim"])
        self.assertEqual(len(minimal.FILES), len(set(minimal.FILES)))
        self.assertEqual(len(minimal.runtime_hashes()), 14)

    def test_commands_fix_mode_targets_source_and_candidate_flags(self):
        base = self.base_command()
        for arm in minimal.reuse.ARMS:
            commands = [minimal.phase_command(base, self.root, arm, name, "/new/bazel") for name in minimal.PHASES]
            self.assertEqual({row["cwd"] for row in commands}, {str(self.root / "source")})
            for name, command in zip(minimal.PHASES, commands):
                self.assertEqual(command["argv"][command["argv"].index("--") + 1:], minimal.TARGETS)
                self.assertIn("--remote_download_outputs=" + minimal.MODES[name], command["argv"])
                self.assertEqual(command["argv"][0], "/new/bazel")
                self.assertTrue(all(flag in command["argv"] for flag in minimal.reuse.flags(arm)))
        self.assertEqual(base["cwd"], "/original")

    def test_local_and_shared_raw_four_phase_protocols(self):
        for kind in minimal.PATCHES:
            with self.subTest(kind=kind):
                self.root = self.root / kind
                phases = self.phases(kind)
                actual = minimal.differential(phases, kind)
                self.assertIsNone(phases[minimal.PHASES[0]]["behavior"])
                first = actual["materialization"][minimal.PHASES[0]]
                self.assertEqual(first[minimal.NORMALIZER], "cached_absent")
                self.assertEqual(first[minimal.SCHEMA_TARGET], "local_production")
                second = actual["materialization"][minimal.PHASES[1]]
                self.assertEqual(second[minimal.NORMALIZER], "explicit_retrieval")
                self.assertEqual(second[minimal.SCHEMA_TARGET], "preexisting")
                self.assertFalse((self.root / "base").exists())

    def test_baseline_all_cached_is_classified_without_assuming_schema_local(self):
        phases = self.phases(schema_cached=True)
        differential = minimal.differential(phases, "local")
        self.assertEqual(set(differential["materialization"][minimal.PHASES[0]].values()), {"cached_absent"})
        self.assertEqual(set(differential["materialization"][minimal.PHASES[1]].values()), {"explicit_retrieval"})

    def test_baseline_no_executable_reads_even_for_local_output(self):
        self.phase(minimal.PHASES[0])
        with mock.patch.object(minimal, "sha", side_effect=AssertionError("artifact hash forbidden")), \
                mock.patch.object(minimal.edits, "behavior", side_effect=AssertionError("probe forbidden")):
            self.replay(minimal.PHASES[0])
        (self.root / minimal.PHASES[0] / "executables").mkdir()
        with self.assertRaisesRegex(ValueError, "forbidden executable reads"):
            self.replay(minimal.PHASES[0])

    @unittest.skipUnless(os.name == "posix", "physical allocation and symlink proof requires POSIX")
    def test_real_first_lstat_seals_absence_before_hash_or_probe(self):
        phase = self.root / minimal.PHASES[0]
        phase.mkdir()
        schema = minimal.artifact_path(self.root, self.manifest, minimal.SCHEMA_TARGET)
        schema.parent.mkdir(parents=True)
        schema.write_bytes(self.payload(minimal.SCHEMA_TARGET))
        with mock.patch.object(minimal, "sha", side_effect=AssertionError("hash forbidden")):
            rows = minimal.seal_observation(self.root, phase, self.manifest, "after")
        self.assertFalse(rows[minimal.NORMALIZER]["present"])
        self.assertTrue(rows[minimal.SCHEMA_TARGET]["present"])
        self.assertEqual(rows[minimal.SCHEMA_TARGET]["allocated_bytes"], schema.stat().st_blocks * 512)
        minimal.validate_observations(self.root, self.manifest, rows)
        with self.assertRaises(FileExistsError):
            minimal.seal_observation(self.root, phase, self.manifest, "after")

    def test_fake_absence_materialized_cache_and_missing_local_product_fail(self):
        name = minimal.PHASES[0]
        self.phase(name)
        path = self.root / name / "after-artifact-lstat.json"
        original = minimal.read(path)
        mutations = [dict(original, **{minimal.NORMALIZER: self.observation(minimal.NORMALIZER, True)}),
                     dict(original, **{minimal.SCHEMA_TARGET: self.observation(minimal.SCHEMA_TARGET, False)})]
        fake = copy.deepcopy(original)
        fake[minimal.NORMALIZER]["allocated_bytes"] = 4096
        mutations.append(fake)
        for rows in mutations:
            self.put(path, rows)
            with self.assertRaises(ValueError):
                self.replay(name)

    def test_physical_observation_path_type_and_integer_fields_are_strict(self):
        rows = {label: self.observation(label, True) for label in minimal.TARGETS}
        for key, value in (("path", "/other/base/output"), ("present", 1), ("kind", "symlink"),
                           ("allocated_bytes", True), ("logical_bytes", -1), ("inode", False)):
            bad = copy.deepcopy(rows)
            bad[minimal.NORMALIZER][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                minimal.validate_observations(self.root, self.manifest, bad)

    def test_baseline_cache_identity_and_exact_producer_digest_are_required(self):
        name = minimal.PHASES[0]
        self.phase(name)
        original = list(minimal.helpers().m3_normalizer_warm.records(self.root / name / "execution.json"))
        for mutation in ("digest", "miss", "duplicate", "foreign"):
            rows = copy.deepcopy(original)
            row = next(row for row in rows if row["targetLabel"] == minimal.NORMALIZER)
            if mutation == "digest":
                row["actualOutputs"][0]["digest"]["hash"] = "f" * 64
            elif mutation == "miss":
                row.update(cacheHit=False, runner="linux-sandbox")
            elif mutation == "duplicate":
                rows.append(copy.deepcopy(row))
            else:
                row["targetLabel"] = "//foreign:producer"
            self.write_rows(name, rows)
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                self.replay(name)

    def test_bep_path_digest_and_reachable_set_cycles_are_rejected(self):
        name = minimal.PHASES[0]
        self.phase(name)
        path = self.root / name / "bep.jsonl"
        original = list(minimal.helpers().m3_normalizer_warm.records(path))
        for fault in ("path", "digest", "cycle", "duplicate"):
            rows = copy.deepcopy(original)
            named = next(row for row in rows if "namedSetOfFiles" in row)
            if fault == "path":
                named["namedSetOfFiles"]["files"][0]["name"] = "../normalize_cmd"
            elif fault == "digest":
                named["namedSetOfFiles"]["files"][0]["digest"] = "invalid"
            elif fault == "cycle":
                named["namedSetOfFiles"]["fileSets"] = [{"id": named["id"]["namedSet"]["id"]}]
            else:
                rows.append(copy.deepcopy(named))
            path.write_text("\n".join(json.dumps(row) for row in rows), encoding="utf-8")
            with self.subTest(fault=fault), self.assertRaises(ValueError):
                self.replay(name)

    def test_retrieval_rejects_spawns_changed_bytes_and_unlogged_work(self):
        first = self.phase(minimal.PHASES[0])
        name = minimal.PHASES[1]
        self.phase(name, first)
        self.write_rows(name, [self.row("GoLink", minimal.NORMALIZER,
            minimal.output_paths(self.manifest)[minimal.NORMALIZER], self.payload(minimal.NORMALIZER), cached=True)])
        with self.assertRaisesRegex(ValueError, "retrieval executed"):
            self.replay(name, first)
        self.write_rows(name, [])
        path = self.root / name / "bep.jsonl"
        rows = list(minimal.helpers().m3_normalizer_warm.records(path))
        next(row for row in rows if "buildMetrics" in row)["buildMetrics"]["actionSummary"]["actionData"].append(
            {"mnemonic": "GoLink", "actionsExecuted": 1})
        path.write_text("\n".join(json.dumps(row) for row in rows), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "retrieval/no-op executed"):
            self.replay(name, first)

    def test_preexisting_output_replacement_and_unobserved_materialization_fail(self):
        first = self.phase(minimal.PHASES[0])
        name = minimal.PHASES[1]
        self.phase(name, first)
        before_path = self.root / name / "before-artifact-lstat.json"
        before = minimal.read(before_path)
        before[minimal.NORMALIZER] = self.observation(minimal.NORMALIZER, True)
        self.put(before_path, before)
        with self.assertRaisesRegex(ValueError, "between phases"):
            self.replay(name, first)
        self.put(before_path, first["materialization"]["after"])
        path = self.root / name / "after-artifact-lstat.json"
        after = minimal.read(path)
        after[minimal.SCHEMA_TARGET]["inode"] += 1
        self.put(path, after)
        with self.assertRaisesRegex(ValueError, "preexisting output"):
            self.replay(name, first)

    def test_retrieved_behavior_and_retained_bytes_are_exact(self):
        first = self.phase(minimal.PHASES[0])
        name = minimal.PHASES[1]
        self.phase(name, first)
        path = self.root / name / "behavior/normalized/switch.json"
        self.put(path, {**self.baseline["normalizer"], "unexpected": True})
        with self.assertRaisesRegex(ValueError, "retrieved baseline full behavior"):
            self.replay(name, first)
        self.put(path, self.baseline["normalizer"])
        (self.root / name / "executables/normalize_cmd").write_bytes(b"wrong")
        with self.assertRaisesRegex(ValueError, "retained executable"):
            self.replay(name, first)

    def test_edit_and_noop_preserve_exact_v1_semantics_without_false_absence(self):
        phases = self.phases()
        minimal.differential(phases, "local")
        self.assertEqual(phases[minimal.PHASES[2]]["materialization"]["categories"], {
            minimal.NORMALIZER: "local_production", minimal.SCHEMA_TARGET: "preexisting"})
        bad = copy.deepcopy(phases)
        bad[minimal.PHASES[2]]["behavior"]["value"]["normalizer"]["description"] = "stale"
        with self.assertRaisesRegex(ValueError, "mutant behavior"):
            minimal.differential(bad, "local")
        bad = copy.deepcopy(phases)
        bad[minimal.PHASES[3]]["actions"] = bad[minimal.PHASES[0]]["actions"]
        with self.assertRaisesRegex(ValueError, "no-op executed"):
            minimal.differential(bad, "local")

    def test_same_daemon_identity_counters_and_distinct_uuids_include_retrieval(self):
        metrics = [row["metrics"] for row in self.phases().values()]
        minimal.check_sequence([self.server] * 4, metrics)
        for field, value in (("instance_id", "other"), ("invocation", metrics[0]["invocation"]), ("num_builds", 3)):
            bad = copy.deepcopy(metrics)
            bad[1][field] = value
            with self.assertRaises(ValueError):
                minimal.check_sequence([self.server] * 4, bad)
        identities = [self.server] * 4
        identities[1] = (self.server[0], self.server[1], self.server[2] + 1)
        with self.assertRaisesRegex(ValueError, "daemon"):
            minimal.check_sequence(identities, metrics)

    def test_trace_activation_and_unsupported_telemetry_remain_preserved(self):
        phases = self.phases(arm="candidate_action_paging_zero")
        for phase in phases.values():
            self.assertEqual(len(phase["activation"]["unsupported"]), 1)
            self.assertNotEqual(phase["activation"]["events"][0]["invocation"], phase["metrics"]["invocation"])

    def base_command(self):
        return {"argv": ["/fake/bazel", "build", "--remote_download_outputs=minimal", "--build_event_json_file=/old/run/bep",
            "--execution_log_json_file=/old/run/execution", "--profile=/old/run/profile", "--", minimal.NORMALIZER],
            "shutdown_argv": ["/fake/bazel", "shutdown"], "create_new_directories": ["/old/run/tmp"], "cwd": "/original"}

    def complete_case(self, kind="local", manifest=None, arm="upstream", oracle=None):
        if manifest is not None:
            self.manifest = manifest
        phases = self.phases(kind, arm)
        patches = minimal.PATCHES
        original = {patch["path"]: {"kind": "file", "mode_before_readonly": 0o644,
                    "bytes": patch["base_bytes"], "sha256": patch["base_sha256"]} for patch in patches.values()}
        pinned = self.root / "inventories/original-source.json"
        self.put(pinned, original)
        base = self.base_command()
        base["inventory_sha256"] = minimal.sha(pinned)
        if manifest is None:
            self.manifest.update(base_command=base, upstream={"binary": "/fake/bazel", "binary_sha256": "a" * 64})
        selected = self.manifest["upstream"] if arm == "upstream" else self.manifest["candidate"]
        commands = {name: minimal.phase_command(self.manifest["base_command"], self.root, arm, name, selected["binary"])
                    for name in minimal.PHASES}
        self.put(self.root / "manifest.json", {"manifest": self.manifest, "case": kind + "-" + arm,
            "commands": commands, "upstream_oracle": oracle})
        source_id = {"path": str(self.root / "source"), "inode": 100, "device": 1}
        for name in minimal.PHASES:
            path = self.root / name / "native-result.json"
            native = minimal.read(path)
            native.update(argv=commands[name]["argv"], cwd=commands[name]["cwd"])
            native["instance"]["binary_sha256"] = selected["binary_sha256"]
            self.put(path, native)
            self.put(self.root / name / "source-view.json", source_id)
            self.put(self.root / name / "cache-identities.json", {"base": {"inode": 200}})
        before = minimal.pinned_source_inventory(pinned, base["inventory_sha256"])
        after = copy.deepcopy(before)
        after[patches[kind]["path"]].update(size=patches[kind]["edited_bytes"], sha256=patches[kind]["edited_sha256"])
        for name, value in (("baseline", before), ("edited", after), ("final", after), ("source-view", source_id)):
            self.put(self.root / "inventories" / (name + ".json"), value)
        self.put(self.root / "final-shutdown/native-result.json", {"returncode": 0, "timed_out": False,
            "accounting_errors": [], "instance": {"binary_sha256": selected["binary_sha256"]},
            "argv": commands[minimal.PHASES[0]]["shutdown_argv"]})
        self.put(self.root / "final-shutdown/daemon-boundary.json", {"old_identity_gone": True, "server": None})
        result = {"status": minimal.PASS, "case": kind + "-" + arm, "kind": kind, "phases": phases,
            "manifest_sha256": minimal.manifest_digest(self.manifest), "differential": minimal.differential(phases, kind),
            "source_delta": minimal.inventory_delta(before, after, kind)}
        self.reseal(result)
        return result

    def reseal(self, result):
        self.put(self.root / "evidence.json", minimal.evidence_files(self.root))
        result["evidence_sha256"] = minimal.sha(self.root / "evidence.json")
        self.put(self.root / "result.json", result)

    def test_complete_raw_replay_needs_no_original_source_cache_or_output_files(self):
        expected = self.complete_case()
        self.assertEqual(minimal.verify_case(self.root), expected)
        self.assertFalse((self.root / "source").exists())
        self.assertFalse((self.root / "base").exists())

    def test_coordinated_source_inventory_replacement_fails_original_pin(self):
        result = self.complete_case()
        for name in ("baseline", "edited", "final"):
            path = self.root / "inventories" / (name + ".json")
            self.put(path, {**minimal.read(path), "injected": {"kind": "file", "mode": 0o444, "sha256": "f" * 64, "size": 1}})
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "pinned inventory"):
            minimal.verify_case(self.root)

    def test_raw_replay_rejects_retrieval_server_binary_command_and_shutdown_mutations(self):
        result = self.complete_case()
        path = self.root / minimal.PHASES[1] / "native-result.json"
        original = minimal.read(path)
        mutations = []
        for key, value in (("argv", ["/fake/bazel", "shutdown"]), ("cwd", "/other/source"), ("returncode", 1)):
            mutations.append({**copy.deepcopy(original), key: value})
        changed = copy.deepcopy(original)
        changed["instance"]["servers"][0]["start_ticks"] += 1
        mutations.append(changed)
        changed = copy.deepcopy(original)
        changed["instance"]["binary_sha256"] = "f" * 64
        mutations.append(changed)
        for mutation in mutations:
            self.put(path, mutation)
            self.reseal(result)
            with self.assertRaises(ValueError):
                minimal.verify_case(self.root)
        self.put(path, original)
        shutdown_path = self.root / "final-shutdown/native-result.json"
        shutdown = minimal.read(shutdown_path)
        for field, value in (("accounting_errors", ["missed process sample"]),
                             ("instance", {"binary_sha256": "f" * 64}), ("returncode", 33)):
            self.put(shutdown_path, {**shutdown, field: value})
            self.reseal(result)
            with self.assertRaisesRegex(ValueError, "shutdown proof"):
                minimal.verify_case(self.root)
        self.put(shutdown_path, shutdown)
        boundary = self.root / "final-shutdown/daemon-boundary.json"
        self.put(boundary, {"old_identity_gone": False, "server": None})
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "shutdown proof"):
            minimal.verify_case(self.root)

    def test_evidence_membership_and_baseline_read_contamination_are_not_resealable(self):
        result = self.complete_case()
        extra = self.root / minimal.PHASES[0] / "extra"
        extra.write_bytes(b"unsealed")
        with self.assertRaisesRegex(ValueError, "evidence changed"):
            minimal.verify_case(self.root)
        extra.unlink()
        (self.root / minimal.PHASES[0] / "behavior").mkdir()
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "forbidden executable reads"):
            minimal.verify_case(self.root)

    def test_independent_upstream_seal_and_candidate_raw_replay(self):
        namespace = self.root
        self.root = namespace / "local-upstream"
        local = self.complete_case()
        self.manifest.update(namespace=str(namespace), runtime_files=minimal.runtime_hashes(),
                             candidate={"binary": "/fake/candidate", "binary_sha256": "b" * 64})
        recorded = minimal.read(self.root / "manifest.json")
        recorded["manifest"] = self.manifest
        self.put(self.root / "manifest.json", recorded)
        local["manifest_sha256"] = minimal.manifest_digest(self.manifest)
        self.reseal(local)
        self.root = namespace / "shared-upstream"
        self.complete_case("shared", self.manifest)
        oracle = namespace / "upstream.json"
        minimal.seal_upstream(self.manifest, oracle)
        binding = {"path": str(oracle), "sha256": minimal.sha(oracle)}
        minimal.verify_upstream_oracle(self.manifest, binding)
        with self.assertRaises(FileExistsError):
            minimal.seal_upstream(self.manifest, oracle)
        self.root = namespace / "local-candidate"
        candidate = self.complete_case("local", self.manifest, "candidate", binding)
        self.assertEqual(minimal.verify_case(self.root), candidate)
        (namespace / "shared-upstream" / minimal.PHASES[1] / "console.log").write_text("drift")
        with self.assertRaisesRegex(ValueError, "evidence changed"):
            minimal.verify_case(self.root)


if __name__ == "__main__":
    unittest.main()
