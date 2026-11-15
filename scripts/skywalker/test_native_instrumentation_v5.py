"""V5 registration/orchestration tests; never run Bazel, cgroups or a measurement study."""

import ast
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import native_timing_v5 as timing
import qualify_native_instrumentation_v5 as q
import run_native_instrumentation_v5 as runner
import run_instrumentation as frozen_runner
from test_native_timing_v4 import IDS, INVOCATION, payloads
from test_native_timing_v5 import encode as encode_v5, fixture_events
from test_qualify_instrumentation import config as coarse_config, evidence as coarse_evidence


def encode(*, invocation=INVOCATION, **kwargs):
    return encode_v5(**kwargs).replace(INVOCATION.encode(), invocation.encode(), 1)


def config():
    value = coarse_config()
    value.update(actions=4, helper_cpu_ns=100000000, common_path_overhead_qualified=False,
                 comparison="ordinary-cleanup-vs-observed-retention", native_timing=q.native_contract(),
                 source_pins={name: {"sha256": "a" * 64, "path": "/tools/" + name}
                              for name in q.SOURCE_FILES},
                 run_root="/home/jgett/skywalker-m0-v5-synthetic-test",
                 jobs=2, heap_mb=512, local_memory_mb=1024, action_memory_mb=256,
                 minimum_available_memory_bytes=2 * 1024**3,
                 minimum_free_disk_bytes=32 * 1024**3,
                 observer_mode="cgroup-placement", observer_interval_seconds=0.25,
                 observer_stop="inherited-pipe", observed_logs=["execution.json"],
                 reset_contract=q.reset_contract(),
                 cache_state_id="fresh-application-identical-small-repository-seed-v1",
                 repository_seed={"sha256": "b" * 64})
    value["pins"]["harness"] = deepcopy(value["source_pins"]["run_native_instrumentation_v5.py"])
    value["pins"]["binary"]["path"] = "/binaries/immutable-v5-candidate"
    return value


def rows_for(registered):
    rows = coarse_evidence(registered)
    for row in rows:
        invocation = q.invocation_id(registered, row["stage"], row["block"], row["arm"])
        row["native_invocation_id"] = invocation
        row["reset_evidence"] = q.reset_evidence(registered, q.run_directory(registered, row["stage"], row["block"], row["arm"]))
        row["cache_state_id"] = registered["config"]["cache_state_id"]
        row["observer_mode"] = registered["config"]["observer_mode"]
        if row["arm"] == "boundary_only":
            del row["final_counters"]["actions"]
            row["action_partition"] = "unavailable-after-ordinary-cleanup"
            row["native_timing"] = {"status": "DISABLED", "final_and_partial_absent": True}
        else:
            data = encode(invocation=invocation)
            proof = timing.v4.attach_payloads(timing.fixture_oracle(timing.parse(data, invocation), IDS), payloads())
            proof.update(final_path=str(q.run_directory(registered, row["stage"], row["block"], row["arm"]) / timing.FINAL_NAME), final_published=True,
                         command_returncode=0, invocation_id=invocation,
                         sha256=hashlib.sha256(data).hexdigest(), trace_sha256=hashlib.sha256(data).hexdigest(), bytes=len(data))
            row["native_timing"] = proof
    return rows


class NativeProtocolTests(unittest.TestCase):
    def setUp(self):
        self.registration = q.registration(config(), 20, created_ns=1)
        self.rows = rows_for(self.registration)

    def test_default_freezes_all52_and_new_source_contract(self):
        value = q.registration(config(), created_ns=1)
        self.assertEqual(sum(len(pair) for stage in value["schedule"].values() for pair in stage), 52)
        self.assertEqual(value["schema"], q.SCHEMA)
        self.assertEqual(value["config"]["native_timing"]["cross_clock_alignment"], "UNQUALIFIED")
        identities = [q.invocation_id(value, stage, block, arm)
                      for stage in ("pilot", "confirmation")
                      for block, arms in enumerate(value["schedule"][stage]) for arm in arms]
        self.assertEqual(len(set(identities)), 52)

    def test_complete_synthetic_protocol_passes_only_scoped_gate(self):
        result = q.assess(self.registration, self.rows)
        self.assertEqual(result["status"], "PASS", result)
        self.assertEqual(result["native_endpoint_gate"], "PASS")
        self.assertFalse(result["M0_complete"])
        self.assertFalse(result["performance_advantage_claim"])
        self.assertFalse(result["common_path_overhead_qualified"])
        self.assertTrue(result["retention_scaffold_included_in_paired_comparison"])
        self.assertTrue(result["remaining_native_endpoint_gates"])
        self.assertTrue(all(value["high"] <= 1.05 and value["alpha"] == 0.025
                            for value in result["comparisons"]))

    def test_common_path_reporting_correction_does_not_change_paired_statistics(self):
        legacy = q._legacy_registration(self.registration)
        rows = deepcopy(self.rows)
        for row in rows:
            row["registration_sha256"] = q.json_digest(legacy)
        old = q.coarse.assess(legacy, rows)
        corrected = q.assess(self.registration, self.rows)
        self.assertTrue(old["common_path_overhead_qualified"])
        self.assertFalse(corrected["common_path_overhead_qualified"])
        self.assertEqual(corrected["status"], old["status"])
        self.assertEqual(corrected["comparisons"], old["comparisons"])
        self.assertEqual(corrected["instrumentation_comparison_gate"], old["instrumentation_comparison_gate"])

    def test_native_observer_cannot_appear_in_control_or_disappear_from_observed(self):
        for arm in q.ARMS:
            rows = deepcopy(self.rows)
            row = next(row for row in rows if row["arm"] == arm)
            row["native_timing"] = {"status": "PASS"} if arm == "boundary_only" else None
            self.assertEqual(q.assess(self.registration, rows)["status"], "HOLD")

    def test_missing_native_proof_wrong_uuid_and_payload_alias_conflation_hold(self):
        for change in (
            lambda row: row["native_timing"].update(final_published=False),
            lambda row: row["native_timing"].update(invocation_id=INVOCATION),
            lambda row: row["native_timing"].update(covered_actions=3),
            lambda row: row["native_timing"]["payloads"][0].update(native_identity={}),
            lambda row: row["native_timing"]["payloads"][0].pop("started_monotonic_ns"),
            lambda row: row["native_timing"].update(final_path="native.trace.partial.123"),
        ):
            rows = deepcopy(self.rows)
            change(next(row for row in rows if row["arm"] == "observed"))
            self.assertEqual(q.assess(self.registration, rows)["status"], "HOLD")

    def test_cross_clock_or_complete_m0_claims_cannot_be_smuggled_in(self):
        for change in (
            lambda value: value.update(cross_clock_alignment="ASSUMED_IDENTICAL"),
            lambda value: value.update(all_native_endpoints_qualified=True),
            lambda value: value["payloads"][0].update(native_to_payload_latency_ns=100),
        ):
            rows = deepcopy(self.rows)
            change(next(row for row in rows if row["arm"] == "observed")["native_timing"])
            self.assertEqual(q.assess(self.registration, rows)["status"], "HOLD")

    def test_old_gate_or_relaxed_threshold_cannot_qualify_v5(self):
        for change in (
            lambda value: value.update(schema="skywalker-m0-instrumentation-v1"),
            lambda value: value.update(ceiling=1.06),
            lambda value: value["config"].update(common_path_overhead_qualified=True),
            lambda value: value["config"]["native_timing"].update(helper_launch_is_payload_start=True),
            lambda value: value["config"]["source_pins"].pop("native_timing_v5.py"),
        ):
            changed = deepcopy(self.registration)
            change(changed)
            with self.assertRaises(ValueError):
                q.validate_registration(changed)

    def test_partial_sample_cannot_complete_endpoint_or_statistical_gate(self):
        result = q.assess(self.registration, self.rows[:-1])
        self.assertEqual(result["status"], "HOLD")
        self.assertEqual(result["native_endpoint_gate"], "HOLD")

    def test_count_reset_sources_and_resource_changes_reject_registration(self):
        for change in (
            lambda value: value.update(confirmation_blocks=12),
            lambda value: value.update(resamples=20000),
            lambda value: value["config"]["reset_contract"].update(action_cache="shared"),
            lambda value: value["config"].update(cache_state_id="warm"),
            lambda value: value["config"].update(run_root="/home/jgett/skywalker-m0-v4-old"),
            lambda value: value["config"].update(heap_mb=1024),
            lambda value: value["config"].update(observer_mode="process-pss"),
            lambda value: value["config"]["source_pins"].pop("native_timing_v4.py"),
            lambda value: value["config"]["source_pins"]["run_native_instrumentation_v4.py"].update(
                sha256="z" * 64),
        ):
            changed = deepcopy(self.registration)
            change(changed)
            with self.subTest(change=change), self.assertRaises(ValueError):
                q.validate_registration(changed)
        for count in (12, 19, 21, 30):
            with self.assertRaises(ValueError):
                q.registration(config(), count, created_ns=1)

    def test_old_status_missing_reversed_or_durable_endpoints_hold(self):
        for change in (
            lambda proof: proof.update(status="PASS"),
            lambda proof: proof.update(format_version=1),
            lambda proof: proof.update(trace_sha256="b" * 64),
            lambda proof: proof["actions"][0].pop("accepted_result_ns"),
            lambda proof: proof["actions"][0].update(graph_value_committed_ns=0),
            lambda proof: proof["actions"][0].update(acceptance_to_graph_callback_ns=999),
            lambda proof: proof["actions"][0].update(durable_publication_ns=100),
        ):
            rows = deepcopy(self.rows)
            change(next(row for row in rows if row["arm"] == "observed")["native_timing"])
            self.assertEqual(q.assess(self.registration, rows)["status"], "HOLD")

    def test_wrong_reset_duplicate_reordered_or_foreign_rows_hold(self):
        for mutation in ("reset", "duplicate", "reorder", "foreign"):
            rows = deepcopy(self.rows)
            if mutation == "reset":
                rows[0]["reset_evidence"]["initial_root_absent"] = False
            elif mutation == "duplicate":
                rows.append(deepcopy(rows[-1]))
            elif mutation == "reorder":
                rows[0], rows[1] = rows[1], rows[0]
            else:
                rows[0]["native_invocation_id"] = INVOCATION
            self.assertEqual(q.assess(self.registration, rows)["status"], "HOLD")

    def test_diagnostic_preflight_is_rejected_even_in_an_otherwise_complete_sample(self):
        self.rows[0]["preflight_only"] = True
        result = q.assess(self.registration, self.rows)
        self.assertEqual(result["status"], "HOLD")
        self.assertIn("preflight", result["reasons"][0]["reason"])


class NativeRunnerTests(unittest.TestCase):
    def test_protocol_facade_resolves_every_runner_symbol(self):
        tree = ast.parse(Path(runner.__file__).read_text())
        referenced = {node.attr for node in ast.walk(tree)
                      if isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name)
                      and node.value.id == "protocol"}
        self.assertIn("SOURCE_FILES", referenced)
        self.assertEqual([name for name in sorted(referenced) if not hasattr(q, name)], [])
        self.assertEqual(q.ROLES, q.coarse.ROLES)

    def cohort(self, root, observed):
        cohort = object.__new__(runner.InstrumentationCohort)
        cohort.path = root / "cohort"
        cohort.path.mkdir()
        roles = q.ROLES if observed else tuple(role for role in q.ROLES if role != "actions")
        cohort.groups = {}
        for role in roles:
            path = cohort.path / role
            path.mkdir()
            cohort.groups[role] = (path, path.stat().st_ino)
        cohort.keeper = None
        cohort._verify = mock.Mock()
        cohort.populated = mock.Mock(return_value=False)
        return cohort

    @staticmethod
    def snapshot(path):
        return {"path": str(path), "files": {
            "cgroup.events": {"populated": 0}, "cpu.stat": {"usage_usec": 500000},
            "memory.peak": 12345, "memory.events": {"oom": 0, "oom_kill": 0},
            "cpu.max": "200000 100000", "memory.max": 2 * 1024**3}}

    def test_final_accounting_both_arms_preserves_real_roles_and_closes_owned_directories(self):
        for arm in q.ARMS:
            with self.subTest(arm=arm), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                cohort = self.cohort(root, arm == "observed")
                row = {"oracle_errors": [], "short_lived_helper_cpu_usec": 400000}
                with mock.patch.object(runner.cg, "snapshot", side_effect=self.snapshot):
                    runner.finish_accounting(cohort, root, arm, config(), row)
                self.assertEqual(row["oracle_errors"], [])
                self.assertEqual(set(row["final_counters"]), {"whole", *cohort.groups})
                self.assertEqual(row["effective_resources"], config()["resources"])
                self.assertEqual("actions" in row["final_counters"], arm == "observed")
                self.assertTrue((root / "raw-final-counters.json").is_file())
                self.assertFalse(cohort.path.exists())

    def test_final_accounting_failure_preserves_earlier_failure_and_still_cleans(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cohort = self.cohort(root, True)
            cohort.final = mock.Mock(side_effect=AttributeError("injected missing facade"))
            proof = {"status": "HOLD", "reason": "original native oracle failure"}
            row = {"oracle_errors": [proof["reason"]], "native_timing": proof}
            runner.finish_accounting(cohort, root, "observed", config(), row)
            self.assertEqual(row["oracle_errors"], [proof["reason"],
                "final accounting: AttributeError: injected missing facade"])
            self.assertIs(row["native_timing"], proof)
            self.assertFalse(cohort.path.exists())
            self.assertFalse((root / "raw-final-counters.json").exists())

    def test_final_counter_guards_reject_missing_roles_live_processes_and_unknown_children(self):
        for failure in ("missing action", "populated", "unknown child"):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                cohort = self.cohort(root, failure != "missing action")
                if failure == "populated":
                    cohort.populated.return_value = True
                if failure == "unknown child":
                    (cohort.path / "unclassified").mkdir()
                row = {"oracle_errors": []}
                with mock.patch.object(runner.cg, "snapshot") as snapshot:
                    runner.finish_accounting(cohort, root, "observed", config(), row)
                snapshot.assert_not_called()
                self.assertTrue(row["oracle_errors"][0].startswith("final accounting: ValueError:"))
                self.assertFalse((root / "raw-final-counters.json").exists())
                if failure != "missing action":
                    self.assertTrue(row["oracle_errors"][1].startswith("owned cleanup:"))
                    self.assertTrue(cohort.path.exists())

    def test_same_ungated_payload_work_and_control_as_frozen_v3(self):
        self.assertEqual(runner.ACTION, frozen_runner.ACTION)
        self.assertEqual(runner.CONTROL, frozen_runner.CONTROL)
        self.assertNotIn(".release", runner.ACTION)
        self.assertNotIn("sleep", runner.ACTION)

    def test_flags_only_enable_trace_on_observed_arm_and_bind_invocation(self):
        build = ["bazel", "build", "--", "//:action_000"]
        root = Path("/new-run")
        control = runner.native_argv(build, root, "boundary_only", INVOCATION)
        observed = runner.native_argv(build, root, "observed", INVOCATION)
        self.assertEqual(build, ["bazel", "build", "--", "//:action_000"])
        self.assertIn("--experimental_skywalker_native_trace=", control)
        self.assertIn("--experimental_skywalker_native_trace=" + str(root / timing.FINAL_NAME), observed)
        self.assertIn("--invocation_id=" + INVOCATION, control)
        self.assertIn("--experimental_remote_analysis_cache_mode=off", observed)
        self.assertEqual([value for value in control if not value.startswith("--experimental_skywalker_native_trace=")],
                         [value for value in observed if not value.startswith("--experimental_skywalker_native_trace=")])
        with self.assertRaisesRegex(ValueError, "already supplied"):
            runner.native_argv(observed, root, "observed", INVOCATION)

    def test_all_new_production_sources_are_pinned(self):
        pins = runner.source_pins()
        self.assertEqual(set(pins), set(q.SOURCE_FILES))
        for name in q.SOURCE_FILES:
            self.assertIn(name, pins)
            self.assertEqual(len(pins[name]["sha256"]), 64)

    def test_unchanged_runtime_closure_passes_and_any_dependency_hash_drift_rejects(self):
        registered = {"config": {"source_pins": runner.source_pins()}}
        q.verify_source_pins(registered)
        registered["config"]["source_pins"]["native_timing_v4.py"]["sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "Pinned source changed"):
            q.verify_source_pins(registered)

    def test_template_is_unrun_versioned_and_matches_fixed_protocol(self):
        value = json.loads(Path(runner.__file__).with_name(
            "m0-native-v5-preregistration-template.json").read_text())
        self.assertEqual(value["status"], "TEMPLATE_NOT_REGISTERED_NOT_RUN")
        self.assertEqual(value["required_runtime_sources"], list(q.SOURCE_FILES))
        self.assertEqual(value["fixed_statistics"]["total_invocations"], 52)
        self.assertEqual(value["native_contract"]["wire_version"], 2)
        self.assertIn("<IMMUTABLE_WIRE2_VALIDATION_BINARY>", value["prepare_preflight_argv"])
        self.assertIn("<IMMUTABLE_WIRE2_VALIDATION_BINARY>", value["prepare_study_argv"])
        self.assertNotEqual(value["prepare_preflight_argv"], value["prepare_study_argv"])

    def test_expected_commands_match_live_generator_and_isolate_every_arm(self):
        cfg = config()
        for arm in q.ARMS:
            root = Path("/fresh-arm")
            from types import SimpleNamespace
            args = SimpleNamespace(binary=Path(cfg["pins"]["binary"]["path"]),
                jobs=2, heap_mb=512, local_memory_mb=1024, action_memory_mb=256, skywalker=False)
            build, shutdown = runner.native.argv_for(root, args, IDS)
            build = runner.native_argv(runner.instrumentation_argv(build, arm, "cgroup-placement"),
                                       root, arm, INVOCATION)
            build.insert(build.index("--"), "--repository_disable_download")
            self.assertEqual((build, shutdown), q.expected_commands(cfg, root, arm, INVOCATION))
            for flag in ("--disk_cache=", "--remote_cache=", "--remote_executor=",
                         "--repository_disable_download", "--ignore_all_rc_files"):
                self.assertEqual(build.count(flag), 1)

    def test_control_file_presence_and_failed_build_rejected(self):
        control = {"commands": [{"kind": "build", "returncode": 0}]}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            proof = runner.native_evidence(root, "boundary_only", INVOCATION, IDS, payloads(), control)
            self.assertEqual(proof["status"], "DISABLED")
            (root / timing.FINAL_NAME).write_bytes(encode())
            with self.assertRaisesRegex(ValueError, "unexpectedly produced"):
                runner.native_evidence(root, "boundary_only", INVOCATION, IDS, payloads(), control)
            control["commands"][0]["returncode"] = 1
            with self.assertRaisesRegex(ValueError, "failed"):
                runner.native_evidence(root, "observed", INVOCATION, IDS, payloads(), control)



class RawReplayTests(unittest.TestCase):
    def setUp(self):
        self.registered = q.registration(config(), created_ns=1)

    def fixture(self, root, arm="observed"):
        row = {"stage": "pilot", "block": 0, "arm": arm}
        invocation = q.invocation_id(self.registered, "pilot", 0, arm)
        original = q.run_directory(self.registered, "pilot", 0, arm)
        row["reset_evidence"] = q.reset_evidence(self.registered, original)
        build, shutdown = q.expected_commands(self.registered["config"], original, arm, invocation)
        manifest = {"build": build, "shutdown": shutdown, "timeout_seconds": 120,
            "environment": q.controlled_environment(original),
            "registration_sha256": q.json_digest(self.registered),
            "native_invocation_id": invocation, "native_trace_enabled": arm == "observed",
            "reset_evidence": row["reset_evidence"], "control_placement": "0::/owned-test/control"}
        (root / "run.json").write_text(json.dumps(manifest))
        (root / "control-result.json").write_text(json.dumps({
            "commands": [{"kind": "build", "returncode": 0}, {"kind": "shutdown", "returncode": 0}],
            "placement": "0::/owned-test/control\n", "server_pid": 321}))
        (root / "gates").mkdir()
        outputs = root / "links/bazel-bin"
        outputs.mkdir(parents=True)
        for index, payload in enumerate(payloads()):
            identity = payload["identity"]
            placement = "0::/owned-test/blaze_321_spawns.slice/sandbox_%d.scope\n" % index
            payload.update(placement=placement, final_placement=placement,
                children=[{"placement": placement, "cpu_ns": 100000000} for _ in range(3)])
            (outputs / ("record_" + identity + ".json")).write_text(json.dumps(payload))
            (root / "gates" / (identity + ".attempt")).write_text(identity)
        if arm == "observed":
            (root / timing.FINAL_NAME).write_bytes(encode(invocation=invocation))
            records = [{"targetLabel": "//:action_" + identity, "runner": "linux-sandbox",
                "exitCode": 0, "cacheHit": False, "listedOutputs": ["record_" + identity + ".json"],
                "actualOutputs": [{"path": "record_" + identity + ".json"}]} for identity in IDS]
            (root / "execution.json").write_text("\n".join(json.dumps(record) for record in records))
        return row

    def test_raw_replay_both_arms_and_copied_evidence_keep_exact_invocation_binding(self):
        for arm in q.ARMS:
            with self.subTest(arm=arm), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                row = self.fixture(root, arm)
                proof = q.recheck_run(root, self.registered, row)
                self.assertEqual(proof["status"], "DISABLED" if arm == "boundary_only"
                                 else "NATIVE_COMPLETION_CAPABILITY_PASS")
                if arm == "observed":
                    self.assertEqual(proof["format_version"], 2)
                    self.assertTrue(all(action["graph_value_committed_ns"] is not None
                                        for action in proof["actions"]))
                row["block"] = 1
                with self.assertRaises(ValueError):
                    q.recheck_run(root, self.registered, row)

    def test_captured_preflight_control_record_has_exact_single_native_newline(self):
        # Verbatim control-result.json from the preserved v5-193 native preflight.
        # The producer reads /proc/self/cgroup; the manifest stores its path without LF.
        captured = r'{"placement": "0::/skywalker-20261114/skywalker-cg-2416cc1569444a51b64f432284060444/control\n", "commands": [{"kind": "build", "returncode": 0}, {"kind": "shutdown", "returncode": 0}], "client_return_monotonic_ns": 70804682004734, "server_pid": 369052}'
        expected = "0::/skywalker-20261114/skywalker-cg-2416cc1569444a51b64f432284060444/control"
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            row = self.fixture(root)
            manifest = json.loads((root / "run.json").read_text())
            manifest["control_placement"] = expected
            (root / "run.json").write_text(json.dumps(manifest))
            (root / "control-result.json").write_text(captured)
            for path in (root / "links/bazel-bin").iterdir():
                value = json.loads(path.read_text())
                original = value["placement"]
                placement = original.replace("/owned-test/blaze_321_spawns.slice/",
                    "/skywalker-20261114/skywalker-cg-2416cc1569444a51b64f432284060444/blaze_369052_spawns.slice/")
                value["placement"] = value["final_placement"] = placement
                for child in value["children"]:
                    child["placement"] = placement
                path.write_text(json.dumps(value))
            self.assertEqual(q.recheck_run(root, self.registered, row)["status"],
                             "NATIVE_COMPLETION_CAPABILITY_PASS")

    def test_control_record_rejects_missing_extra_or_non_native_whitespace(self):
        for suffix in ("", "\n\n", "\r\n", "\r", " \n", "\t\n", "\n1::/other\n"):
            with self.subTest(suffix=repr(suffix)), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                row = self.fixture(root)
                control = json.loads((root / "control-result.json").read_text())
                control["placement"] = "0::/owned-test/control" + suffix
                (root / "control-result.json").write_text(json.dumps(control))
                with self.assertRaisesRegex(ValueError, "Control process/cgroup"):
                    q.recheck_run(root, self.registered, row)
        for whitespace in ("\n", "\r", " ", "\t"):
            with self.subTest(manifest=repr(whitespace)), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                row = self.fixture(root)
                manifest = json.loads((root / "run.json").read_text())
                control = json.loads((root / "control-result.json").read_text())
                manifest["control_placement"] += whitespace
                control["placement"] = manifest["control_placement"] + "\n"
                (root / "run.json").write_text(json.dumps(manifest))
                (root / "control-result.json").write_text(json.dumps(control))
                with self.assertRaisesRegex(ValueError, "Control process/cgroup"):
                    q.recheck_run(root, self.registered, row)

    def test_raw_argv_environment_reset_and_shutdown_mutations_are_rejected(self):
        for mutation in ("split", "duplicate", "foreign-trace", "shutdown", "environment", "reset"):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                row = self.fixture(root)
                manifest = json.loads((root / "run.json").read_text())
                if mutation == "split":
                    manifest["build"][1:1] = ["--experimental_remote_analysis_cache_mode", "download"]
                elif mutation == "duplicate":
                    manifest["build"].insert(1, "--disk_cache=/foreign")
                elif mutation == "foreign-trace":
                    manifest["build"] = ["--experimental_skywalker_native_trace=/foreign/" + timing.FINAL_NAME
                        if arg.startswith("--experimental_skywalker_native_trace=") else arg
                        for arg in manifest["build"]]
                elif mutation == "shutdown":
                    manifest["shutdown"][-1] = "info"
                elif mutation == "environment":
                    manifest["environment"]["HOME"] = "/shared"
                else:
                    manifest["reset_evidence"]["initial_root_absent"] = False
                (root / "run.json").write_text(json.dumps(manifest))
                with self.assertRaises(ValueError):
                    q.recheck_run(root, self.registered, row)

    def test_producer_cache_payload_helper_and_execution_mutations_are_rejected(self):
        for mutation in ("missing-attempt", "extra-attempt", "changed-attempt", "cache-hit",
                         "duplicate-action", "payload-id", "helper", "placement", "oversize"):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                row = self.fixture(root)
                if mutation == "missing-attempt":
                    (root / "gates/000.attempt").unlink()
                elif mutation == "extra-attempt":
                    (root / "gates/unknown.attempt").write_text("bad")
                elif mutation == "changed-attempt":
                    (root / "gates/000.attempt").write_text("001")
                elif mutation in ("cache-hit", "duplicate-action"):
                    records = [json.loads(line) for line in (root / "execution.json").read_text().splitlines()]
                    if mutation == "cache-hit":
                        records[0]["cacheHit"] = True
                    else:
                        records.append(records[0])
                    (root / "execution.json").write_text("\n".join(json.dumps(record) for record in records))
                else:
                    path = root / "links/bazel-bin/record_000.json"
                    value = json.loads(path.read_text())
                    if mutation == "payload-id":
                        value["identity"] = "001"
                    elif mutation == "helper":
                        value["children"][0]["cpu_ns"] = 0
                    elif mutation == "placement":
                        value["placement"] = value["final_placement"] = "0::/foreign/sandbox_0.scope\n"
                    else:
                        value["oversized"] = "x" * 32768
                    path.write_text(json.dumps(value))
                with self.assertRaises(ValueError):
                    q.recheck_run(root, self.registered, row)

    def test_raw_old_wire_overflow_partial_missing_and_duplicate_completion_rejected(self):
        for mutation in ("old-wire", "overflow", "partial", "missing", "duplicate"):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                row = self.fixture(root)
                invocation = q.invocation_id(self.registered, row["stage"], row["block"], row["arm"])
                options = {}
                if mutation == "old-wire":
                    options["version"] = 1
                elif mutation == "overflow":
                    options["complete"] = False
                elif mutation == "partial":
                    (root / (timing.FINAL_NAME + ".partial.x")).write_bytes(b"unfinished")
                elif mutation == "missing":
                    options["events"] = fixture_events()[:-1]
                else:
                    options["events"] = fixture_events() + [fixture_events()[-1]]
                (root / timing.FINAL_NAME).write_bytes(encode(invocation=invocation, **options))
                with self.assertRaises(ValueError):
                    q.recheck_run(root, self.registered, row)


if __name__ == "__main__":
    unittest.main()
