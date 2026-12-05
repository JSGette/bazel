"""Pure fixture/adversarial checks; no Bazel, normalizer, or schema process runs."""
import copy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from contextlib import ExitStack
from unittest import mock

import m3_normalizer_edits as edits


def digest(data):
    return hashlib.sha256(data).hexdigest()


class EditsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.baseline = {"normalizer": {"name": "test-switch", "description": "Switch profile",
            "sysobjectid": ["1.3.6.1.4.1.9"]},
            "schema": {"$defs": {"ProfileDefinition": {"properties": {
                "name": {"type": "string"}, "description": {"type": "string"}}}}}}
        self.server = ("pid:[42]", 100, 200)

    def put(self, path, value):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(value), encoding="utf-8")

    def row(self, mnemonic, target, output, payload=b"object", cached=False):
        return {"mnemonic": mnemonic, "targetLabel": target, "listedOutputs": [output],
            "cacheHit": cached, "runner": "disk cache hit" if cached else "linux-sandbox",
            "actualOutputs": [{"path": output, "digest": {"hashFunctionName": "SHA-256",
                "hash": digest(payload), "sizeBytes": str(len(payload))}}]}

    def log(self, rows, phase="edited"):
        path = self.root / phase / "execution.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("\n".join(json.dumps(row) for row in rows), encoding="utf-8")
        return path

    def inventory(self, kind):
        patch = edits.PATCHES[kind]
        base = {patch["path"]: {"kind": "file", "mode": 0o444,
            "size": patch["base_bytes"], "sha256": patch["base_sha256"]},
            "stable": {"kind": "directory", "mode": 0o555}}
        edited = copy.deepcopy(base)
        edited[patch["path"]].update(size=patch["edited_bytes"], sha256=patch["edited_sha256"])
        return base, edited

    def phase(self, name, kind="local"):
        directory = self.root / name
        directory.mkdir(exist_ok=True)
        (directory / "executables").mkdir(exist_ok=True)
        number = edits.PHASES.index(name) + 1
        value = self.baseline if name == "baseline" else edits.expected_behavior(self.baseline, kind)
        rows, events = [], [{"id": {"started": {}}, "started": {
            "uuid": f"00000000-0000-0000-0000-{number:012d}"}},
            {"id": {"pattern": {"pattern": edits.TARGETS}}, "expanded": {}, "children": [
                {"targetConfigured": {"label": label}} for label in edits.TARGETS]}]
        for i, label in enumerate(edits.TARGETS):
            basename = edits.BASENAMES[label]
            changed = name != "baseline" and (kind == "shared" or label == edits.NORMALIZER)
            payload = (basename + (" mutated" if changed else " original")).encode()
            retained = directory / "executables" / basename
            retained.write_bytes(payload)
            relative = "bazel-out/k8-fastbuild/bin/pkg/" + basename
            binary = self.root / "base/execroot/_main" / relative
            completion = {"targetCompleted": {"label": label}}
            events += [
                {"id": {"targetConfigured": {"label": label}}, "configured": {}, "children": [completion]},
                {"id": completion, "completed": {"success": True, "outputGroup": [
                    {"name": "default", "fileSets": [{"id": str(i)}]}]}},
                {"id": {"namedSet": {"id": str(i)}}, "namedSetOfFiles": {"files": [{
                    "name": "pkg/" + basename, "pathPrefix": ["bazel-out", "k8-fastbuild", "bin"],
                    "digest": digest(payload), "length": str(len(payload)), "uri": binary.as_uri()}]}},
            ]
            self.put(directory / (basename + "-lstat.json"), {"present": True,
                "bytes": len(payload), "allocated_bytes": 4096})
            if name == "baseline" or name == "edited" and changed:
                rows.append(self.row("GoLink", label, relative, payload))
        if name == "edited":
            rows.append(self.row("GoCompilePkg", edits.PATCHES[kind]["compile_target"], "bazel-out/pkg.a"))
        metrics = {"cumulativeMetrics": {"instanceId": "00000000-0000-0000-0000-000000000099", "numBuilds": number},
            "actionSummary": {"actionData": [{"mnemonic": "BazelWorkspaceStatusAction", "actionsExecuted": 1}]}}
        events += [{"id": {"buildMetrics": {}}, "buildMetrics": metrics},
            {"id": {"buildFinished": {}}, "finished": {"overallSuccess": True}, "lastMessage": True}]
        (directory / "bep.jsonl").write_text("\n".join(json.dumps(row) for row in events), encoding="utf-8")
        (directory / "console.log").write_text("")
        (directory / "profile.json.gz").write_bytes(b"profile evidence fixture")
        self.log(rows, name)
        probe = directory / "behavior"
        (probe / "normalized").mkdir(parents=True, exist_ok=True)
        (probe / "switch.yaml").write_bytes(edits.helpers().m3_normalizer.INPUT)
        self.put(probe / "normalized/switch.json", value["normalizer"])
        self.put(probe / "schema.json", value["schema"])
        for command, argv in edits.behavior_commands(directory).items():
            self.put(probe / (command + "-process.json"), {"argv": argv, "returncode": 0})
            output = b"" if command == "normalizer" else ("File generated at " + str(probe / "schema.json") + "\n").encode()
            (probe / (command + ".stdout")).write_bytes(output)
            (probe / (command + ".stderr")).write_bytes(b"")
        self.put(directory / "native-result.json", {"returncode": 0, "timed_out": False,
            "accounting_errors": [], "instance": {"servers": [{"status": "validated",
                "pid_namespace": self.server[0], "pid": self.server[1], "start_ticks": self.server[2],
                "output_base": str(self.root / "base")}]}})
        return edits.phase_summary(self.root, directory, "upstream", None, self.baseline, replay=True)

    def trace(self, phase, *, overlap=False):
        # Native SkyWalkerRequest creates a different UUID from BEP's build invocation.
        request_id = "00000000-0000-0000-0001-%012d" % (edits.PHASES.index(phase) + 1)
        progress = [("request_started", "target_window=1")]
        if overlap:
            progress += [(kind, label) for kind in ("target_admitted", "target_completed") for label in edits.TARGETS]
        else:
            progress += [(kind, label) for label in edits.TARGETS for kind in ("target_admitted", "target_completed")]
        progress.append(("request_completed", "targets=2"))
        rows = [{"event": kind, "subject": subject, "invocation": request_id, "sequence": index + 1}
                for index, (kind, subject) in enumerate(progress)]
        (self.root / phase / "console.log").write_text(
            "\n".join("SKYWALKER " + json.dumps(row) for row in rows), encoding="utf-8")
        return rows

    def test_candidate_phase_accepts_independent_request_and_bep_uuid_domains(self):
        self.phase("baseline")
        events = self.trace("baseline")
        summary = edits.phase_summary(self.root, self.root / "baseline", "candidate", None,
                                      self.baseline, replay=True)
        self.assertEqual(summary["activation"]["events"], events)
        self.assertNotEqual(events[0]["invocation"], summary["metrics"]["invocation"])
        events[-1]["invocation"] = summary["metrics"]["invocation"]
        (self.root / "baseline/console.log").write_text(
            "\n".join("SKYWALKER " + json.dumps(row) for row in events), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "trace identity"):
            edits.activation(self.root / "baseline", "candidate")

    def test_window_one_rejects_overlapping_targets_even_with_ordered_subject_lists(self):
        self.phase("baseline")
        self.trace("baseline", overlap=True)
        with self.assertRaisesRegex(ValueError, "admissions overlap"):
            edits.activation(self.root / "baseline", "candidate")
        self.trace("baseline")
        self.assertEqual(len(edits.activation(self.root / "baseline", "candidate")["events"]), 6)

    def test_exact_six_cells_toplevel_only_and_two_real_targets(self):
        template = edits.read(Path(edits.__file__).with_name("m3-normalizer-edits-v1-template.json"))
        self.assertEqual(template["cases"], list(edits.CASES))
        self.assertEqual(len(edits.CASES), 6)
        self.assertEqual(template["targets"], edits.TARGETS)
        self.assertEqual(template["mode"], "toplevel")
        self.assertEqual(template["qualification"], "M3_HOLD")
        self.assertFalse(template["performance_claim"])

    def test_exact_patch_specs_are_semantic_and_size_changing(self):
        self.assertIn('def.Description = "SkyWalker local edit: "', edits.PATCHES["local"]["after"])
        self.assertIn('yaml:"description,omitempty"', edits.PATCHES["shared"]["after"])
        self.assertIn('json:"description_skywalker_shared,omitempty"', edits.PATCHES["shared"]["after"])
        for patch in edits.PATCHES.values():
            self.assertEqual(patch["edited_bytes"] - patch["base_bytes"], len(patch["after"]) - len(patch["before"]))
            self.assertNotEqual(patch["base_sha256"], patch["edited_sha256"])

    def test_inventory_allows_only_one_exact_registered_file_delta(self):
        for kind in edits.PATCHES:
            before, after = self.inventory(kind)
            self.assertEqual(edits.inventory_delta(before, after, kind)["path"], edits.PATCHES[kind]["path"])
            for field, change in (("mode", 0o644), ("kind", "symlink"), ("size", 1), ("sha256", "f" * 64)):
                bad = copy.deepcopy(after)
                bad[edits.PATCHES[kind]["path"]][field] = change
                with self.subTest(kind=kind, field=field), self.assertRaises(ValueError):
                    edits.inventory_delta(before, bad, kind)
            for bad in (before, {**after, "extra": {}}, {k: v for k, v in after.items() if k != "stable"}):
                with self.assertRaises(ValueError):
                    edits.inventory_delta(before, bad, kind)

    @unittest.skipUnless(os.name == "posix", "precise mode and symlink proof is Linux-only")
    def test_owned_copy_and_edit_leave_original_readonly_bytes_unchanged(self):
        original, owned = self.root / "original", self.root / "owned"
        original.mkdir()
        (original / "source.go").write_bytes(b"prefix old suffix\n")
        (original / "source.go").chmod(0o444)
        (original / "empty").mkdir()
        (original / "link").symlink_to("source.go")
        before = edits.copy_source(original, owned)
        # Model the preceding completed baseline build without sleeping or launching a process.
        metadata = (owned / "source.go").stat()
        os.utime(owned / "source.go", ns=(metadata.st_atime_ns, metadata.st_mtime_ns - 1_000_000_000))
        old, new = b"prefix old suffix\n", b"prefix meaningful new suffix\n"
        patch = {"path": "source.go", "before": "old", "after": "meaningful new",
            "base_bytes": len(old), "edited_bytes": len(new), "base_sha256": digest(old), "edited_sha256": digest(new)}
        with mock.patch.dict(edits.PATCHES, {"fixture": patch}):
            edits.apply_edit(owned, "fixture")
            after = edits.helpers().benchmark.snapshot(owned)
            edits.inventory_delta(before, after, "fixture")
            with self.assertRaisesRegex(ValueError, "preimage"):
                edits.apply_edit(owned, "fixture")
        self.assertEqual((original / "source.go").read_bytes(), old)
        self.assertEqual(edits.helpers().benchmark.snapshot(original), before)
        self.assertNotEqual((original / "source.go").stat().st_ino, (owned / "source.go").stat().st_ino)

    @unittest.skipUnless(os.name == "posix", "symlink fixture")
    def test_source_copy_rejects_escaping_symlink_before_copy(self):
        original = self.root / "original"
        original.mkdir()
        (original / "escape").symlink_to("../outside")
        with self.assertRaisesRegex(ValueError, "escapes"):
            edits.copy_source(original, self.root / "owned")
        self.assertFalse((self.root / "owned").exists())

    def test_phase_commands_keep_cwd_caches_targets_and_toplevel_fixed(self):
        base = {"argv": ["/old/bazel", "build", "--remote_download_outputs=minimal", "--build_event_json_file=/old/run/bep",
            "--execution_log_json_file=/old/run/execution", "--profile=/old/run/profile", "--", edits.NORMALIZER],
            "shutdown_argv": ["/old/bazel", "shutdown"], "create_new_directories": ["/old/run/tmp"], "cwd": "/original"}
        values = [edits.phase_command(base, self.root, "candidate_action_paging_zero", name, "/new/bazel") for name in edits.PHASES]
        self.assertEqual({value["cwd"] for value in values}, {str(self.root / "source")})
        for value in values:
            self.assertEqual(value["argv"][value["argv"].index("--") + 1:], edits.TARGETS)
            self.assertIn("--remote_download_outputs=toplevel", value["argv"])
            self.assertIn("--experimental_skywalker_action_payload_target_bytes=0", value["argv"])
        self.assertEqual(base["cwd"], "/original")

    def test_local_and_shared_full_behavior_transformations(self):
        local = edits.expected_behavior(self.baseline, "local")
        self.assertEqual(local["schema"], self.baseline["schema"])
        self.assertEqual(local["normalizer"]["description"], "SkyWalker local edit: Switch profile")
        shared = edits.expected_behavior(self.baseline, "shared")
        self.assertNotIn("description", shared["normalizer"])
        self.assertEqual(shared["normalizer"]["description_skywalker_shared"], "Switch profile")
        properties = shared["schema"]["$defs"]["ProfileDefinition"]["properties"]
        self.assertNotIn("description", properties)
        self.assertEqual(properties["description_skywalker_shared"], {"type": "string"})
        self.assertEqual(self.baseline["normalizer"]["description"], "Switch profile")

    def test_physical_changed_compile_and_exact_link_set_are_required(self):
        for kind in edits.PATCHES:
            targets = edits.TARGETS if kind == "shared" else [edits.NORMALIZER]
            rows = [self.row("GoCompilePkg", edits.PATCHES[kind]["compile_target"], "bazel-out/compile.a")]
            rows += [self.row("GoLink", target, "bazel-out/" + edits.BASENAMES[target]) for target in targets]
            normalized = edits.actions(self.log(rows))
            edits.check_edit_actions(kind, normalized)
            for bad in (normalized[1:], normalized[:-1], [dict(row, cache_hit=True) for row in normalized]):
                with self.assertRaises(ValueError):
                    edits.check_edit_actions(kind, bad)

    def test_action_oracle_rejects_duplicates_failures_remote_and_cache_contradictions(self):
        row = self.row("GoLink", edits.NORMALIZER, "bazel-out/normalize_cmd")
        for rows in ([row, row], [dict(row, exitCode=1)], [dict(row, cacheHit=True)],
                     [dict(row, runner="remote")], [dict(row, cacheHit=1)], [dict(row, actualOutputs=[])]):
            with self.assertRaises(ValueError):
                edits.actions(self.log(rows))

    def test_replay_reads_retained_executables_not_overwritten_output_base(self):
        value = self.phase("baseline")
        self.assertFalse((self.root / "base").exists())
        self.assertEqual(set(value["outputs"]), set(edits.TARGETS))
        self.assertEqual(value["behavior"]["value"], self.baseline)

    def test_phase_rejects_wrong_producer_digest_even_with_valid_bep_binary(self):
        self.phase("baseline")
        path = self.root / "baseline/execution.json"
        rows = [json.loads(line) for line in path.read_text().splitlines()]
        rows[0]["actualOutputs"][0]["digest"]["hash"] = "f" * 64
        self.log(rows, "baseline")
        with self.assertRaisesRegex(ValueError, "producer digest"):
            edits.phase_summary(self.root, self.root / "baseline", "upstream", None, self.baseline, replay=True)

    def test_retained_executable_corruption_fails_replay(self):
        self.phase("baseline")
        (self.root / "baseline/executables/schema_cmd").write_bytes(b"wrong")
        with self.assertRaisesRegex(ValueError, "retained executable"):
            edits.outputs(self.root, self.root / "baseline", replay=True)

    def test_full_baseline_behavior_rejects_extra_fields_and_duplicate_json(self):
        self.phase("baseline")
        path = self.root / "baseline/behavior/normalized/switch.json"
        self.put(path, dict(self.baseline["normalizer"], unexpected=True))
        with self.assertRaisesRegex(ValueError, "full behavior"):
            edits.read_behavior(self.root / "baseline", self.baseline)
        path.write_text('{"description":"a","description":"b"}')
        with self.assertRaisesRegex(ValueError, "duplicate"):
            edits.read_behavior(self.root / "baseline", self.baseline)

    def test_generated_schema_output_path_is_explicit_and_outside_source(self):
        command = edits.behavior_commands(self.root / "baseline")["schema"]
        self.assertEqual(command[1], "--output")
        self.assertEqual(Path(command[2]), self.root / "baseline/behavior/schema.json")
        self.assertNotIn("profile_rc_schema.json", command[2])

    def test_differential_requires_changed_and_unchanged_real_consumers(self):
        phases = {name: self.phase(name) for name in edits.PHASES}
        edits.differential(phases, "local")
        bad = copy.deepcopy(phases)
        bad["edited"]["outputs"][edits.SCHEMA_TARGET]["sha256"] = "f" * 64
        bad["edited-noop"]["outputs"] = bad["edited"]["outputs"]
        with self.assertRaisesRegex(ValueError, "consumer binary"):
            edits.differential(bad, "local")
        bad = copy.deepcopy(phases)
        bad["edited"]["behavior"]["value"]["normalizer"]["description"] = "stale baseline"
        with self.assertRaisesRegex(ValueError, "mutant behavior"):
            edits.differential(bad, "local")

    def test_shared_diff_changes_both_outputs_and_only_registered_schema_property(self):
        phases = {name: self.phase(name, "shared") for name in edits.PHASES}
        edits.differential(phases, "shared")
        phases["edited"]["behavior"]["value"]["schema"]["unexpected"] = True
        with self.assertRaisesRegex(ValueError, "mutant behavior"):
            edits.differential(phases, "shared")

    def test_mutant_noop_rejects_cached_spawns_and_unlogged_logical_work(self):
        phases = {name: self.phase(name) for name in edits.PHASES}
        for mutant in ("spawn", "logical"):
            bad = copy.deepcopy(phases)
            if mutant == "spawn":
                bad["edited-noop"]["actions"] = bad["baseline"]["actions"]
            else:
                bad["edited-noop"]["metrics"]["actions"]["GoCompilePkg"] = 1
            with self.assertRaisesRegex(ValueError, "no-op executed"):
                edits.differential(bad, "local")

    def test_same_daemon_three_invocations_are_not_a_new_workspace_build(self):
        metrics = [self.phase(name)["metrics"] for name in edits.PHASES]
        edits.check_sequence([self.server] * 3, metrics)
        for field, value in (("instance_id", metrics[0]["invocation"]), ("num_builds", 1), ("invocation", metrics[0]["invocation"])):
            bad = copy.deepcopy(metrics)
            bad[1][field] = value
            with self.assertRaises(ValueError):
                edits.check_sequence([self.server] * 3, bad)
        with self.assertRaises(ValueError):
            edits.check_sequence([self.server, self.server[:-1] + (201,), self.server], metrics)

    def test_candidate_cannot_run_without_both_frozen_upstream_cases(self):
        with self.assertRaisesRegex(ValueError, "requires pinned"):
            edits.verify_upstream_oracle({}, None)
        path = self.root / "oracle.json"
        self.put(path, {"schema": edits.SCHEMA, "status": "UPSTREAM_DIFFERENTIAL_SEALED",
            "manifest_sha256": edits.manifest_digest({}), "cases": {"local": {}}})
        with self.assertRaisesRegex(ValueError, "seal binding"):
            edits.verify_upstream_oracle({}, {"path": str(path), "sha256": edits.sha(path)})
        with self.assertRaisesRegex(ValueError, "requires pinned"):
            edits.verify_upstream_oracle({}, {"path": str(path), "sha256": "f" * 64})

    def test_evidence_index_detects_changed_added_and_removed_files(self):
        self.phase("baseline")
        original = edits.evidence_files(self.root)
        extra = self.root / "baseline/extra"
        extra.write_bytes(b"extra")
        self.assertNotEqual(edits.evidence_files(self.root), original)
        extra.unlink()
        source = self.root / "baseline/console.log"
        source.write_bytes(b"different")
        self.assertNotEqual(edits.evidence_files(self.root), original)
        source.unlink()
        self.assertNotEqual(edits.evidence_files(self.root), original)

    def complete_case(self, kind="local", manifest=None, arm="upstream", oracle=None):
        phases = {name: self.phase(name, kind) for name in edits.PHASES}
        base = {"argv": ["/fake/bazel", "build", "--remote_download_outputs=minimal", "--build_event_json_file=/old/run/bep",
            "--execution_log_json_file=/old/run/execution", "--profile=/old/run/profile", "--", edits.NORMALIZER],
            "shutdown_argv": ["/fake/bazel", "shutdown"], "create_new_directories": ["/old/run/tmp"], "cwd": "/original"}
        manifest = manifest or {"baseline_behavior": self.baseline, "base_command": base,
            "upstream": {"binary": "/fake/bazel", "binary_sha256": "a" * 64}}
        selected = manifest["upstream"] if arm == "upstream" else manifest["candidate"]
        commands = {name: edits.phase_command(base, self.root, arm, name, selected["binary"]) for name in edits.PHASES}
        self.put(self.root / "manifest.json", {"manifest": manifest, "case": kind + "-" + arm,
            "commands": commands, "upstream_oracle": oracle})
        source_identity = {"path": str(self.root / "source"), "inode": 100, "device": 1}
        for name in edits.PHASES:
            path = self.root / name / "native-result.json"
            native = edits.read(path)
            native.update(argv=commands[name]["argv"], cwd=commands[name]["cwd"])
            native["instance"]["binary_sha256"] = selected["binary_sha256"]
            self.put(path, native)
            if arm != "upstream":
                self.trace(name)
                phases[name] = edits.phase_summary(self.root, self.root / name, arm, None, self.baseline, replay=True)
            self.put(self.root / name / "source-view.json", source_identity)
            self.put(self.root / name / "cache-identities.json", {"base": {"inode": 200}})
        before, after = self.inventory(kind)
        for name, value in (("baseline", before), ("edited", after), ("final", after), ("source-view", source_identity)):
            self.put(self.root / "inventories" / (name + ".json"), value)
        self.put(self.root / "final-shutdown/native-result.json", {"returncode": 0, "timed_out": False,
            "argv": commands["baseline"]["shutdown_argv"]})
        self.put(self.root / "final-shutdown/daemon-boundary.json", {"old_identity_gone": True, "server": None})
        result = {"status": edits.PASS, "case": kind + "-" + arm, "kind": kind, "phases": phases,
            "manifest_sha256": edits.manifest_digest(manifest),
            "differential": edits.differential(phases, kind),
            "source_delta": edits.inventory_delta(before, after, kind)}
        self.reseal(result)
        return result

    def reseal(self, result):
        self.put(self.root / "evidence.json", edits.evidence_files(self.root))
        result["evidence_sha256"] = edits.sha(self.root / "evidence.json")
        self.put(self.root / "result.json", result)

    def test_complete_case_replays_all_raw_phase_and_source_proofs(self):
        result = self.complete_case()
        self.assertEqual(edits.verify_case(self.root), result)

    def test_both_upstream_cases_seal_once_then_candidates_bind_every_raw_proof(self):
        namespace = self.root
        self.root = namespace / "local-upstream"
        self.root.mkdir()
        local = self.complete_case()
        recorded = edits.read(self.root / "manifest.json")
        manifest = recorded["manifest"]
        manifest.update(namespace=str(namespace), runtime_files=edits.runtime_hashes())
        self.put(self.root / "manifest.json", dict(recorded, manifest=manifest))
        local["manifest_sha256"] = edits.manifest_digest(manifest)
        self.reseal(local)
        self.root = namespace / "shared-upstream"
        self.root.mkdir()
        self.complete_case("shared", manifest)
        oracle = namespace / "oracle.json"
        value = edits.seal_upstream(manifest, oracle)
        binding = {"path": str(oracle), "sha256": edits.sha(oracle)}
        self.assertEqual(edits.verify_upstream_oracle(manifest, binding), value)
        with self.assertRaises(FileExistsError):
            edits.seal_upstream(manifest, oracle)
        (self.root / "edited/console.log").write_text("changed after sealing")
        with self.assertRaisesRegex(ValueError, "evidence changed"):
            edits.verify_upstream_oracle(manifest, binding)

    def sealed_upstream(self):
        namespace = self.root
        self.root = namespace / "local-upstream"
        self.root.mkdir()
        local = self.complete_case()
        recorded = edits.read(self.root / "manifest.json")
        manifest = recorded["manifest"]
        manifest.update(namespace=str(namespace), runtime_files=edits.runtime_hashes(),
                        candidate={"binary": "/fake/candidate", "binary_sha256": "b" * 64})
        self.put(self.root / "manifest.json", dict(recorded, manifest=manifest))
        local["manifest_sha256"] = edits.manifest_digest(manifest)
        self.reseal(local)
        self.root = namespace / "shared-upstream"
        self.root.mkdir()
        self.complete_case("shared", manifest)
        oracle = namespace / "oracle.json"
        edits.seal_upstream(manifest, oracle)
        return namespace, manifest, {"path": str(oracle), "sha256": edits.sha(oracle)}

    def test_candidate_raw_replay_reauthenticates_sealed_upstream_and_exact_differential(self):
        namespace, manifest, binding = self.sealed_upstream()
        self.root = namespace / "local-candidate"
        self.root.mkdir()
        result = self.complete_case("local", manifest, "candidate", binding)
        self.assertEqual(edits.verify_case(self.root), result)
        recorded = edits.read(self.root / "manifest.json")
        for oracle in (None, dict(binding, sha256="f" * 64)):
            self.put(self.root / "manifest.json", dict(recorded, upstream_oracle=oracle))
            self.reseal(result)
            with self.assertRaisesRegex(ValueError, "requires pinned"):
                edits.verify_case(self.root)
        self.put(self.root / "manifest.json", recorded)
        path = self.root / "edited/execution.json"
        rows = list(edits.helpers().m3_normalizer_warm.records(path))
        compiled = next(row for row in rows if row["mnemonic"] == "GoCompilePkg")
        compiled["actualOutputs"][0]["digest"]["hash"] = "f" * 64
        self.log(rows)
        result["phases"]["edited"] = edits.phase_summary(self.root, self.root / "edited", "candidate", None,
                                                        self.baseline, replay=True)
        result["differential"] = edits.differential(result["phases"], "local")
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "differs from sealed upstream differential"):
            edits.verify_case(self.root)

    def test_oracle_cannot_recurse_into_a_candidate_labeled_upstream_root(self):
        namespace, manifest, binding = self.sealed_upstream()
        path = namespace / "local-upstream/result.json"
        value = edits.read(path)
        self.put(path, dict(value, case="local-candidate"))
        oracle = edits.read(binding["path"])
        oracle["cases"]["local"]["result_sha256"] = edits.sha(path)
        self.put(Path(binding["path"]), oracle)
        binding["sha256"] = edits.sha(binding["path"])
        with self.assertRaisesRegex(ValueError, "non-upstream case"):
            edits.verify_upstream_oracle(manifest, binding)

    def test_resealed_stale_or_forged_phase_summary_still_fails_raw_replay(self):
        result = self.complete_case()
        result["phases"]["edited"]["outputs"][edits.NORMALIZER]["sha256"] = "f" * 64
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "raw phase"):
            edits.verify_case(self.root)

    def test_changed_cwd_binary_or_cache_identity_fails_even_with_resealed_index(self):
        result = self.complete_case()
        path = self.root / "edited/native-result.json"
        original = edits.read(path)
        for field in ("cwd", "argv", "binary"):
            changed = copy.deepcopy(original)
            if field == "cwd":
                changed["cwd"] = "/another/source"
            elif field == "argv":
                changed["argv"].append("//another:target")
            else:
                changed["instance"]["binary_sha256"] = "b" * 64
            self.put(path, changed)
            self.reseal(result)
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "binding"):
                edits.verify_case(self.root)
        self.put(path, original)
        self.put(self.root / "edited/cache-identities.json", {"base": {"inode": 201}})
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "caches changed"):
            edits.verify_case(self.root)

    def test_changed_source_directory_or_shutdown_proof_cannot_be_sealed(self):
        result = self.complete_case()
        path = self.root / "edited/source-view.json"
        original = edits.read(path)
        self.put(path, dict(original, inode=101))
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "source view changed"):
            edits.verify_case(self.root)
        self.put(path, original)
        self.put(self.root / "final-shutdown/daemon-boundary.json", {"server": None, "old_identity_gone": False})
        self.reseal(result)
        with self.assertRaisesRegex(ValueError, "shutdown proof"):
            edits.verify_case(self.root)

    def test_behavior_timeout_retains_partial_output_without_running_a_process(self):
        phase = self.root / "baseline"
        phase.mkdir()
        failure = edits.subprocess.TimeoutExpired(["fixture"], 30, output=b"partial", stderr=b"error")
        with mock.patch.object(edits.subprocess, "run", side_effect=failure), self.assertRaisesRegex(ValueError, "timed out"):
            edits.behavior(phase, {}, self.baseline)
        self.assertEqual((phase / "behavior/normalizer.stdout").read_bytes(), b"partial")
        self.assertTrue(edits.read(phase / "behavior/normalizer-process.json")["timed_out"])

    def test_setup_failure_still_attempts_exact_owned_shutdown_and_never_passes(self):
        original = self.root / "original"
        original.mkdir()
        registration = self.root / "registration.json"
        self.put(registration, {})
        binary = self.root / "binary"
        binary.write_bytes(b"not executable")
        root = self.root / "case"
        command = {"argv": [str(binary), "build"], "shutdown_argv": [str(binary), "shutdown"],
            "cwd": str(root / "source"), "environment": {}}
        context = {"root": root, "kind": "local", "arm": "upstream", "base": {"cwd": str(original)},
            "proof": {"baseline": {"logical_bytes": 0}}, "selected": {"binary": str(binary), "binary_sha256": edits.sha(binary)},
            "commands": {name: command for name in edits.PHASES}, "reference": None}
        h = edits.helpers()
        clock = {"wall": 1_000_000_000, "cpu": 100_000_000}

        def foreign():
            # Preflight work is intentionally outside Costs.call but inside the lifecycle.
            clock["wall"] += 11
            clock["cpu"] += 17
            return []

        def failed_copy(*args):
            clock["wall"] += 100
            clock["cpu"] += 31
            raise ValueError("injected setup failure")

        def shutdown(*args):
            clock["wall"] += 200
            clock["cpu"] += 70
            return {"returncode": 0, "timed_out": False}

        with ExitStack() as mocks:
            mocks.enter_context(mock.patch.object(edits.time, "monotonic_ns", side_effect=lambda: clock["wall"]))
            mocks.enter_context(mock.patch.object(edits.time, "process_time_ns", side_effect=lambda: clock["cpu"]))
            mocks.enter_context(mock.patch.object(edits, "validate", return_value=context))
            mocks.enter_context(mock.patch.object(edits.sys, "platform", "linux"))
            mocks.enter_context(mock.patch.object(h.benchmark, "foreign_builds", side_effect=foreign))
            mocks.enter_context(mock.patch.object(edits.shutil, "disk_usage", return_value=type("Usage", (), {"free": 100 << 30})()))
            mocks.enter_context(mock.patch.object(edits, "copy_source", side_effect=failed_copy))
            execution = mocks.enter_context(mock.patch.object(h.benchmark, "execute", side_effect=shutdown))
            mocks.enter_context(mock.patch.object(edits.reuse, "daemon_boundary", return_value=None))
            value = edits.run({"timeouts": {"shutdown_seconds": 60}}, "local-upstream",
                {"path": str(registration), "sha256": edits.sha(registration)})
        self.assertEqual(execution.call_count, 1)
        self.assertEqual(execution.call_args.args[0], [str(binary), "shutdown"])
        self.assertIn("injected setup failure", value["error"])
        self.assertEqual(value["status"], "FAILED_OR_INCOMPLETE")
        self.assertTrue((root / "final-shutdown/native-result.json").is_file())
        self.assertEqual(value["lifecycle"]["wall_seconds"], 311 / 1e9)
        self.assertEqual(value["lifecycle"]["harness_process_cpu_seconds"], 118 / 1e9)
        self.assertGreater(value["lifecycle"]["wall_seconds"], sum(row["seconds"] for row in value["costs"]))
        self.assertIn("native/child CPU", value["cost_scope"])


if __name__ == "__main__":
    unittest.main()
