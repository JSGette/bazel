"""Ungated fixture protocol oracles; no cgroups, Bazel, cache scans or benchmarks."""

from copy import deepcopy
import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest import mock

import run_instrumentation as runner
from test_qualify_instrumentation import config


class UngatedRunnerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.outputs = self.root / "links/bazel-bin"
        self.outputs.mkdir(parents=True)
        self.parent = Path("/sys/fs/cgroup/owned/blaze_7_spawns.slice")
        self.cohort = SimpleNamespace(path=Path("/sys/fs/cgroup/owned"), groups={"actions": (self.parent, 1)})
        (self.root / "gates").mkdir()
        self.identities = ["000", "001"]
        self.records = []
        for index, identity in enumerate(self.identities):
            placement = "0::/owned/blaze_7_spawns.slice/sandbox_%d.scope\n" % index
            output = {"identity": identity, "placement": placement, "final_placement": placement,
                      "started_monotonic_ns": 10, "finished_monotonic_ns": 20,
                      "children": [{"placement": placement, "cpu_ns": 100000000}] * 3}
            (self.outputs / ("record_" + identity + ".json")).write_text(json.dumps(output))
            (self.root / "gates" / (identity + ".attempt")).write_text(identity)
            self.records.append({"targetLabel": "//:action_" + identity, "runner": "linux-sandbox",
                                 "exitCode": 0, "cacheHit": False,
                                 "listedOutputs": ["record_" + identity + ".json"],
                                 "actualOutputs": [{"path": "record_" + identity + ".json"}]})
        self.write_execution()
        (self.root / "control-result.json").write_text(json.dumps({
            "server_pid": 7, "commands": [{"kind": "build", "returncode": 0}, {"kind": "shutdown", "returncode": 0}]}))

    def tearDown(self):
        self.tmp.cleanup()

    def write_execution(self):
        (self.root / "execution.json").write_text("\n".join(json.dumps(row) for row in self.records))

    def verify(self):
        return runner.verify_outputs(self.root, self.cohort, self.identities)

    def change_output(self, change):
        path = self.outputs / "record_000.json"
        value = json.loads(path.read_text())
        change(value)
        path.write_text(json.dumps(value))

    def test_ungated_payload_has_no_observer_handshake(self):
        self.assertNotIn(".release", runner.ACTION)
        self.assertNotIn(".ready", runner.ACTION)
        self.assertNotIn("sleep", runner.ACTION)
        compile(runner.ACTION, "fixture-action", "exec")
        compile(runner.CONTROL, "fixture-control", "exec")

    def test_expected_outputs_and_fork_accounting(self):
        outputs, record = self.verify()
        self.assertEqual(len(outputs), 2)
        self.assertEqual(len(record["commands"]), 2)

    def test_wrong_output_identity_detected(self):
        self.change_output(lambda row: row.update(identity="wrong"))
        with self.assertRaisesRegex(ValueError, "Wrong action output"):
            self.verify()

    def test_duplicate_and_missing_native_action_detected(self):
        for changed in (self.records + [deepcopy(self.records[0])], self.records[:-1]):
            (self.root / "execution.json").write_text("\n".join(json.dumps(r) for r in changed))
            with self.assertRaises(ValueError):
                self.verify()

    def test_short_lived_helper_cannot_be_omitted_or_move_to_control(self):
        self.change_output(lambda row: row["children"].pop())
        with self.assertRaisesRegex(ValueError, "Missing short-lived helper"):
            self.verify()

    def test_helper_placement_mismatch_detected(self):
        self.change_output(lambda row: row["children"][0].update(placement="0::/owned/control\n"))
        with self.assertRaisesRegex(ValueError, "Helper escaped"):
            self.verify()

    def test_native_fallback_and_cache_hit_are_not_qualified(self):
        self.records[0]["runner"] = "local"
        self.write_execution()
        with self.assertRaises(ValueError):
            self.verify()
        self.records[0]["runner"] = "linux-sandbox"
        self.records[0]["cacheHit"] = True
        self.write_execution()
        with self.assertRaises(ValueError):
            self.verify()

    def test_shutdown_failure_is_not_dropped(self):
        (self.root / "control-result.json").write_text(json.dumps({
            "server_pid": 7, "commands": [{"kind": "build", "returncode": 0}, {"kind": "shutdown", "returncode": 1}]}))
        with self.assertRaisesRegex(ValueError, "Lifecycle failed"):
            self.verify()

    def test_ordinary_cleanup_requires_producers_but_no_fabricated_action_counter(self):
        self.cohort.groups.clear()
        (self.root / "execution.json").unlink()
        outputs, _ = runner.verify_outputs(self.root, self.cohort, self.identities, observed=False)
        self.assertEqual(len(outputs), 2)
        (self.root / "gates" / "unexpected.attempt").touch()
        with self.assertRaisesRegex(ValueError, "Missing or extra producer attempt"):
            runner.verify_outputs(self.root, self.cohort, self.identities, observed=False)

    def test_constructor_failure_is_preserved_without_starting_a_second_arm(self):
        configuration = config()
        configuration.update(run_root=str(self.root / "new-measurement"), source_pins={},
                             repository_seed={"path": "unused", "files": {}},
                             minimum_available_memory_bytes=2 * 1024**3,
                             minimum_free_disk_bytes=32 * 1024**3)
        registered = runner.protocol.registration(configuration, 12, created_ns=1)
        registration = self.root / "registration.json"
        registration.write_text(json.dumps(registered))
        host = {"foreign_builds": [], "memory_bytes": {"MemAvailable": 4 * 1024**3},
                "disk_free_bytes": 64 * 1024**3}
        with mock.patch.object(runner.platform, "system", return_value="Linux"), \
                mock.patch.object(runner, "seed_manifest", return_value=configuration["repository_seed"]), \
                mock.patch.object(runner.benchmark, "host_state", return_value=host), \
                mock.patch.object(runner, "arm_run", side_effect=PermissionError("no delegation")) as arm:
            with self.assertRaisesRegex(RuntimeError, "Failed invocation preserved"):
                runner.run(SimpleNamespace(registration=str(registration)))
        self.assertEqual(arm.call_count, 1)
        output = Path(configuration["run_root"])
        rows = json.loads((output / "runs.json").read_text())
        self.assertEqual(len(rows), 1)
        self.assertIn("no delegation", rows[0]["oracle_errors"][0])
        self.assertEqual(json.loads((output / "assessment.json").read_text())["status"], "HOLD")

    def startup_fixture(self):
        cohort = object.__new__(runner.InstrumentationCohort)
        cohort.path = self.root / "owned-cohort"
        cohort.path.mkdir()
        cohort.groups = {"control": (cohort.path / "control", 1)}
        cohort.startup_identity = None
        cohort.validated_server = None
        cohort.startup_observations = []
        cohort.startup_observation_count = 0
        cohort._verify = mock.Mock()
        pid_file = self.root / "base/server/server.pid.txt"
        pid_file.parent.mkdir(parents=True)
        pid_file.write_text("42")
        server = {"pid": 42, "start_ticks": 123, "placement": "0::/owned/control\n",
                  "argv": ["daemonize"]}
        return cohort, pid_file, server

    def test_owned_preexec_pid_waits_then_adopts_only_exact_server(self):
        cohort, _, server = self.startup_fixture()
        with mock.patch.object(runner.native, "relative_cgroup", return_value="/owned/control"), \
                mock.patch.object(runner.native, "process_record", return_value=server):
            cohort.discover_actions(self.root)
            self.assertNotIn("actions", cohort.groups)
            self.assertEqual(cohort.startup_observations[-1]["reason"], "owned startup argv not ready")
            self.assertIsNone(cohort.validated_server)
            server["argv"] = ["java", "--output_base=" + str(self.root / "base")]
            (cohort.path / "blaze_42_spawns.slice").mkdir()
            cohort.discover_actions(self.root)
        self.assertIn("actions", cohort.groups)
        self.assertTrue(cohort.keeper.exists())
        self.assertEqual(cohort.startup_identity, (42, 123))

    def test_foreign_cgroup_fails_before_startup_argv_is_considered(self):
        cohort, _, server = self.startup_fixture()
        server["placement"] = "0::/foreign\n"
        with mock.patch.object(runner.native, "relative_cgroup", return_value="/owned/control"), \
                mock.patch.object(runner.native, "process_record", return_value=server):
            with self.assertRaisesRegex(ValueError, "Server escaped control"):
                cohort.discover_actions(self.root)
        self.assertNotIn("actions", cohort.groups)
        self.assertEqual(cohort.startup_observations[-1]["placement"], "0::/foreign\n")

    def test_partial_pid_file_is_transient_not_a_foreign_server(self):
        cohort, pid_file, _ = self.startup_fixture()
        pid_file.write_text("")
        with mock.patch.object(runner.native, "process_record") as process:
            cohort.discover_actions(self.root)
        process.assert_not_called()
        self.assertNotIn("actions", cohort.groups)
        self.assertEqual(cohort.startup_observation_count, 1)

    def test_owned_pid_reuse_is_rejected_and_startup_log_is_bounded(self):
        cohort, _, server = self.startup_fixture()
        with mock.patch.object(runner.native, "relative_cgroup", return_value="/owned/control"), \
                mock.patch.object(runner.native, "process_record", return_value=server):
            for _ in range(100):
                cohort.discover_actions(self.root)
            self.assertEqual(len(cohort.startup_observations), 16)
            self.assertEqual(cohort.startup_observation_count, 100)
            server["start_ticks"] = 456
            with self.assertRaisesRegex(ValueError, "identity changed"):
                cohort.discover_actions(self.root)

    def sample_fixture(self):
        cohort = self.root / "sample-cohort"
        paths = [cohort, cohort / "control", cohort / "observer", cohort / "launcher",
                 cohort / "blaze_7_spawns.slice",
                 cohort / "blaze_7_spawns.slice/sandbox_1.scope",
                 cohort / "blaze_7_spawns.slice/skywalker_m0_counter_retention"]
        for path in paths:
            path.mkdir(parents=True, exist_ok=True)
            for name, value in {"cpu.stat": "usage_usec 123\n", "memory.current": "100",
                                "memory.peak": "200", "cgroup.events": "populated 0\n",
                                "cgroup.procs": ""}.items():
                (path / name).write_text(value)
        (cohort / "control/cgroup.procs").write_text("42\n")
        return cohort

    def sample(self, cohort, record):
        with mock.patch.object(runner.native, "relative_cgroup", return_value="/owned"), \
                mock.patch.object(runner, "placement_record", return_value=record):
            return runner.cgroup_sample(cohort, cohort.stat().st_ino)

    def test_coarse_sampler_checks_only_owned_cgroups_and_handles_launch_migration(self):
        cohort = self.sample_fixture()
        record = {"pid": 42, "parent_pid": 7, "start_ticks": 123,
                  "placement": "0::/owned/blaze_7_spawns.slice/sandbox_1.scope\n"}
        with mock.patch.object(runner.benchmark, "process_sample") as global_census:
            sample = self.sample(cohort, record)
        global_census.assert_not_called()
        self.assertEqual(len(sample["cgroups"]), 7)
        self.assertFalse(sample["pss_collected"])
        self.assertTrue(sample["processes"][0]["straddled_placement_change"])
        self.assertEqual(sample["processes"][0]["role"], "actions")

    def test_coarse_sampler_rejects_escape_and_unknown_cgroup(self):
        cohort = self.sample_fixture()
        with self.assertRaisesRegex(ValueError, "escaped cohort"):
            self.sample(cohort, {"placement": "0::/foreign/control\n"})
        (cohort / "unclassified").mkdir()
        with self.assertRaisesRegex(ValueError, "Unexpected cgroup"):
            self.sample(cohort, {"placement": "0::/owned/control\n"})

    def test_short_lived_process_exit_is_explicit_not_fake_cpu_accounting(self):
        cohort = self.sample_fixture()
        with mock.patch.object(runner.native, "relative_cgroup", return_value="/owned"), \
                mock.patch.object(runner, "placement_record", side_effect=ProcessLookupError):
            sample = runner.cgroup_sample(cohort, cohort.stat().st_ino)
        self.assertEqual(sample["exited_before_read"], 1)
        self.assertEqual(sample["processes"], [])
        self.assertEqual(sample["cgroups"][0]["cpu"], {"usage_usec": 123})

    def test_placement_record_needs_no_cmdline_pss_or_global_proc_scan(self):
        proc = self.root / "proc/42"
        proc.mkdir(parents=True)
        fields = ["0"] * 20
        fields[1], fields[19] = "7", "123"
        stat = "42 (fixture worker) " + " ".join(fields)
        (proc / "stat").write_text(stat)
        (proc / "cgroup").write_text("0::/owned/control\n")
        self.assertEqual(runner.placement_record(42, proc.parent)["start_ticks"], 123)
        changed = stat.rsplit(" ", 1)[0] + " 456"
        with mock.patch.object(Path, "read_text", side_effect=[stat, "0::/owned/control\n", changed]):
            with self.assertRaisesRegex(ValueError, "PID identity changed"):
                runner.placement_record(42, proc.parent)

    def test_coarse_observer_excludes_pss_and_pipe_avoids_interval_tail(self):
        with mock.patch.object(runner, "cgroup_sample", return_value={"pss_collected": False}), \
                mock.patch.object(runner.benchmark, "process_sample") as pss, \
                mock.patch.object(runner, "wait_for_observer_stop", return_value=True):
            runner.observer(self.root, self.root, 0.25, "cgroup-placement", 99)
        pss.assert_not_called()
        self.assertEqual(len((self.root / "observer-samples.jsonl").read_text().splitlines()), 1)
        with mock.patch.object(runner.select, "select", return_value=([99], [], [])), \
                mock.patch.object(runner.os, "read", return_value=b"1") as read, \
                mock.patch.object(runner.time, "sleep") as sleep:
            self.assertTrue(runner.wait_for_observer_stop(99, 0.25))
        read.assert_called_once_with(99, 1)
        sleep.assert_not_called()

    def test_coarse_mode_keeps_execution_oracle_and_omits_only_unused_bep(self):
        argv = ["bazel", "build", "--execution_log_json_file=e", "--build_event_json_file=b", "--", "//:a"]
        self.assertEqual(runner.instrumentation_argv(argv, "observed", "cgroup-placement"),
                         ["bazel", "build", "--execution_log_json_file=e", "--", "//:a"])
        self.assertEqual(runner.instrumentation_argv(argv, "observed", "process-pss"), argv)
        self.assertEqual(runner.instrumentation_argv(argv, "boundary_only", "cgroup-placement"),
                         ["bazel", "build", "--", "//:a"])
        self.assertEqual(runner.observed_logs("cgroup-placement"), ["execution.json"])


if __name__ == "__main__":
    unittest.main()
