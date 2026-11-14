"""V4 registration/orchestration tests; never run Bazel, cgroups or a measurement study."""

import ast
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import native_timing_v4 as timing
import qualify_native_instrumentation_v4 as q
import run_native_instrumentation_v4 as runner
import run_instrumentation as frozen_runner
from test_native_timing_v4 import encode, IDS, INVOCATION, payloads
from test_qualify_instrumentation import config as coarse_config, evidence as coarse_evidence


def config():
    value = coarse_config()
    value.update(actions=4, helper_cpu_ns=100000000, common_path_overhead_qualified=False,
                 comparison="ordinary-cleanup-vs-observed-retention", native_timing=q.native_contract(),
                 source_pins={name: {"sha256": "a" * 64} for name in
                     ("run_native_instrumentation_v4.py", "native_timing_v4.py",
                      "qualify_native_instrumentation_v4.py", "qualify_instrumentation.py")})
    return value


def rows_for(registered):
    rows = coarse_evidence(registered)
    for row in rows:
        invocation = q.invocation_id(registered, row["stage"], row["block"], row["arm"])
        row["native_invocation_id"] = invocation
        if row["arm"] == "boundary_only":
            del row["final_counters"]["actions"]
            row["action_partition"] = "unavailable-after-ordinary-cleanup"
            row["native_timing"] = {"status": "DISABLED", "final_and_partial_absent": True}
        else:
            data = encode(invocation=invocation)
            proof = timing.attach_payloads(timing.fixture_oracle(timing.parse(data, invocation), IDS), payloads())
            proof.update(final_path="/new-run/" + timing.FINAL_NAME, final_published=True,
                         command_returncode=0, invocation_id=invocation,
                         sha256=hashlib.sha256(data).hexdigest(), bytes=len(data))
            row["native_timing"] = proof
    return rows


class NativeProtocolTests(unittest.TestCase):
    def setUp(self):
        self.registration = q.registration(config(), 12, created_ns=1)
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

    def test_v3_gate_or_relaxed_threshold_cannot_qualify_v4(self):
        for change in (
            lambda value: value.update(schema="skywalker-m0-instrumentation-v1"),
            lambda value: value.update(ceiling=1.06),
            lambda value: value["config"].update(common_path_overhead_qualified=True),
            lambda value: value["config"]["native_timing"].update(helper_launch_is_payload_start=True),
            lambda value: value["config"]["source_pins"].pop("native_timing_v4.py"),
        ):
            changed = deepcopy(self.registration)
            change(changed)
            with self.assertRaises(ValueError):
                q.validate_registration(changed)

    def test_partial_sample_cannot_complete_endpoint_or_statistical_gate(self):
        result = q.assess(self.registration, self.rows[:-1])
        self.assertEqual(result["status"], "HOLD")
        self.assertEqual(result["native_endpoint_gate"], "HOLD")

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
        self.assertIn("ROLES", referenced)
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
        for name in ("run_native_instrumentation_v4.py", "native_timing_v4.py",
                     "qualify_native_instrumentation_v4.py", "qualify_instrumentation.py"):
            self.assertIn(name, pins)
            self.assertEqual(len(pins[name]["sha256"]), 64)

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

    def test_offline_recheck_uses_raw_trace_payloads_execution_log_and_command_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            outputs = root / "links/bazel-bin"
            outputs.mkdir(parents=True)
            for payload in payloads():
                (outputs / ("record_" + payload["identity"] + ".json")).write_text(json.dumps(payload))
            (root / timing.FINAL_NAME).write_bytes(encode())
            records = [{"targetLabel": "//:action_" + identity, "runner": "linux-sandbox",
                        "exitCode": 0, "cacheHit": False,
                        "listedOutputs": ["record_" + identity + ".json"],
                        "actualOutputs": [{"path": "record_" + identity + ".json"}]}
                       for identity in IDS]
            (root / "execution.json").write_text("\n".join(json.dumps(row) for row in records))
            manifest = {"native_invocation_id": INVOCATION, "native_trace_enabled": True,
                        "build": runner.native_argv(["bazel", "build", "--"], root, "observed", INVOCATION)}
            (root / "run.json").write_text(json.dumps(manifest))
            control = {"commands": [{"kind": "build", "returncode": 0}, {"kind": "shutdown", "returncode": 0}]}
            (root / "control-result.json").write_text(json.dumps(control))
            proof = timing.recheck_run(root, INVOCATION)
            self.assertEqual(proof["status"], "PASS")
            (root / "execution.json").write_text(json.dumps(records[0]))
            with self.assertRaisesRegex(ValueError, "omitted expected"):
                timing.recheck_run(root, INVOCATION)


if __name__ == "__main__":
    unittest.main()
