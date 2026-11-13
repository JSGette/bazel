"""Regression tests for measurement validity and real runner rejection paths."""
import json
import os
from pathlib import Path
import platform
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

import benchmark
import fixtures
import make_manifest
import workload_commands

FAKE = r"""#!/usr/bin/env python3
import json,os,sys,subprocess
from pathlib import Path
def flag(name):
    return next(a.split("=",1)[1] for a in sys.argv if a.startswith(name+"="))
workspace=Path.cwd()
fixture=json.loads((workspace/"fixture.json").read_text())
root=Path(flag("--symlink_prefix")+"bin")
root.mkdir(parents=True)
n=fixture["size"]
fault=os.environ.get("SKYWALKER_TEST_FAULT","")
case=fixture["cases"]["recursive_exclusion" if "//..." in sys.argv else "explicit"]
contents={"diamond/top.txt":b"shared\nshared\n", "unused/requested.txt":b"needed\n",
          "diamond/shared.txt":b"shared\n", "diamond/left.txt":b"shared\n",
          "diamond/right.txt":b"shared\n", "tree/added/node.txt":b"added\n"}
for i in range(n):
    contents["chain/n%d.txt"%i]=("seed\n"+"".join("n%d\n"%j for j in range(i+1))).encode()
    contents["tree/p%04d/node.txt"%i]=("p%04d\n"%i).encode()
records=[]
for name in case["producer_outputs"]:
    if fault=="missed_package" and name=="tree/added/node.txt":
        continue
    out=root/name
    out.parent.mkdir(parents=True,exist_ok=True)
    code="import os,sys; from pathlib import Path; Path(sys.argv[1]).write_bytes(bytes.fromhex(sys.argv[2])); print(os.getpid())"
    for attempt in range(2 if fault=="duplicate" and name=="diamond/shared.txt" else 1):
        pid=int(subprocess.check_output([sys.executable,"-c",code,str(out),contents[name].hex()]))
        records.append({"listedOutputs":[name],"runner":"local","cacheHit":False,"physical_pid":pid})
(root/"unused").mkdir(exist_ok=True)
(root/"unused/requested.txt").write_bytes(b"needed\n")
Path(flag("--execution_log_json_file")).write_text("\n".join(json.dumps(r) for r in records))
if fault=="corrupt":
    (root/"diamond/top.txt").write_bytes(b"wrong\n")
elif fault=="missing":
    (root/"diamond/top.txt").unlink()
elif fault=="unused":
    (root/"unused/requested.unused").write_text("should not execute")
elif fault=="source":
    (workspace/"chain/seed.txt").write_text("mutated")
elif fault=="helper":
    helper=subprocess.Popen([sys.executable,"-c","import time; time.sleep(.3)"])
    (root.parent/"helper-pid.txt").write_text(str(helper.pid))
    helper.wait()
bep=Path(flag("--build_event_json_file"))
children=[{"targetConfigured":{"label":label}} for label in case["expected_labels"]]
events=[{"id":{"pattern":{"pattern":case["targets"]}},"expanded":{},"children":children}]
for label in case["expected_labels"]:
    completed={"targetCompleted":{"label":label,"configuration":{"id":"fake"}}}
    events.append({"id":{"targetConfigured":{"label":label}},"configured":{},"children":[completed]})
    events.append({"id":completed,"completed":{"success":True}})
events.append({"id":{"buildFinished":{}},"finished":{"overallSuccess":True},"lastMessage":True})
bep.write_text("\n".join(json.dumps(event) for event in events)+"\n")
"""


class ProtocolTests(unittest.TestCase):
    def test_fixture_is_deterministic_and_no_root_build_is_real(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = fixtures.create(Path(tmp) / "a", 4, True)
            b = fixtures.create(Path(tmp) / "b", 4, True)
            self.assertEqual(a, b)
            self.assertFalse((Path(tmp) / "a/BUILD.bazel").exists())
            self.assertIn("-//excluded/...", a["cases"]["recursive_exclusion"]["targets"])
            self.assertFalse(a["claims"]["byte_bound_proof"])
            with self.assertRaises(FileExistsError):
                fixtures.create(Path(tmp) / "a", 4)

    def test_snapshot_detects_directory_and_symlink_observations(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            before = benchmark.snapshot(root)
            (root / "empty").mkdir()
            self.assertNotEqual(before, benchmark.snapshot(root))
            if os.name != "nt":
                (root / "link").symlink_to("absent")
                self.assertEqual(benchmark.snapshot(root)["link"]["target"], "absent")

    def test_unsafe_oracle_path_rejected(self):
        with self.assertRaises(ValueError):
            benchmark.check_outputs(".", {"../escape": "hash"})

    def test_schedule_is_balanced_in_each_complete_cycle(self):
        names = ["release", "upstream", "candidate"]
        orders = benchmark.schedule(names, 6, 123)
        self.assertEqual(orders, benchmark.schedule(names, 6, 123))
        for start in (0, 3):
            for position in range(3):
                self.assertEqual(set(row[position] for row in orders[start:start + 3]), set(names))

    def test_bootstrap_uses_pairs_and_inconclusive_is_not_pass(self):
        result = benchmark.ratio_interval([(100, 80)] * 12, resamples=200)
        self.assertAlmostEqual(result["low"], .8)
        self.assertEqual(benchmark.ceiling_gate(result, .9), "PASS")
        self.assertEqual(benchmark.ceiling_gate({"low": 1.2, "high": 1.3}, 1.1), "FAIL")
        self.assertEqual(benchmark.ceiling_gate({"low": .9, "high": 1.2}, 1.1), "INCONCLUSIVE")
        with self.assertRaises(ValueError):
            benchmark.ratio_interval([(0, 1), (2, 3)])

    def test_truncated_or_duplicate_bep_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "bep"
            path.write_text('{"buildFinished":')
            self.assertFalse(benchmark.bep_result(path)["complete"])
            event = json.dumps({"id": {"buildFinished": {}},
                                "finished": {"overallSuccess": True}}) + "\n"
            path.write_text(event + event)
            self.assertFalse(benchmark.bep_result(path)["complete"])

    def test_recorded_candidate_aborted_pattern_is_rejected(self):
        fixture = json.loads((Path(__file__).parent / "testdata/recorded-pattern-bep.json").read_text())
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "bep.jsonl"
            for arm, expected in (("fork_off", True), ("skywalker", False)):
                events = fixture["recordings"][arm]["events"]
                path.write_text("\n".join(json.dumps(event) for event in events) + "\n")
                result = benchmark.bep_result(path, fixture["expected_patterns"], fixture["expected_labels"])
                self.assertEqual(result["complete"], expected, arm)
                self.assertTrue(result["success"], "buildFinished alone was successful in both real recordings")
                if not expected:
                    self.assertIn("required target-pattern expansion is missing or aborted", result["errors"])

    def test_pattern_oracle_requires_expansion_membership_and_target_children(self):
        fixture = json.loads((Path(__file__).parent / "testdata/recorded-pattern-bep.json").read_text())
        original = fixture["recordings"]["fork_off"]["events"]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "bep.jsonl"
            for fault in ("missing_pattern", "missing_child", "missing_completion", "wrong_membership"):
                with self.subTest(fault=fault):
                    events = json.loads(json.dumps(original))
                    if fault == "missing_pattern":
                        events = [e for e in events if "pattern" not in e.get("id", {})]
                    elif fault == "missing_child":
                        events = [e for e in events if not e.get("id", {}).get("targetConfigured", {}).get("label") == "//chain:n3"]
                    elif fault == "missing_completion":
                        events = [e for e in events if not e.get("id", {}).get("targetCompleted", {}).get("label") == "//chain:n3"]
                    else:
                        next(e for e in events if "pattern" in e.get("id", {}))["children"].pop()
                    path.write_text("\n".join(json.dumps(event) for event in events) + "\n")
                    result = benchmark.bep_result(path, fixture["expected_patterns"], fixture["expected_labels"])
                    self.assertFalse(result["complete"])
                    self.assertTrue(result["errors"])
    def test_foreign_builds_and_cgroup_guard_fail_closed(self):
        state = {"foreign_builds": [{"pid": 123}], "memory_bytes": {"MemAvailable": 10 * 1024**3},
                 "disk_free_bytes": 10 * 1024**3, "cgroup": {"path": "/sys/fs/cgroup/init.scope"}}
        manifest = {"arms": [{"sha256": "known"}], "confirmation_registered": True,
                    "os_cache": "uncontrolled"}
        reasons = benchmark.performance_holds(state, manifest, 20)
        self.assertIn("foreign Bazel servers/builds present", reasons)
        self.assertIn("verified dedicated cgroup not configured/current", reasons)

    def test_release_and_source_pins_are_explicit(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "binary"
            binary.write_bytes(b"test")
            manifest = make_manifest.make(tmp, binary, binary, binary)
            self.assertEqual(manifest["release"], "9.3.2")
            self.assertEqual(manifest["base_source_revision"], benchmark.BASE_COMMIT)
            self.assertEqual(len(manifest["arms"]), 5)
            self.assertTrue(all(a["sha256"] == benchmark.sha(binary) for a in manifest["arms"]))
            self.assertIn("--experimental_skyframe_loading_and_analysis_dfs_scheduling",
                          manifest["arms"][2]["build_flags"])

    def test_non_object_producer_log_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "execution.json"
            path.write_text("[]")
            self.assertIn("execution event must be an object",
                          workload_commands.benchmark.producer_oracle(path, [], True)["errors"][0])

    def test_candidate_provenance_is_unknown_until_supplied_and_manifest_is_pinned(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "binary"
            binary.write_bytes(b"test")
            manifest = make_manifest.make(tmp, binary, candidate=binary)
            candidates = [a for a in manifest["arms"] if a["name"] in ("fork_off", "skywalker")]
            self.assertTrue(all(a["source_revision"] is None for a in candidates))
            self.assertTrue(all(a["source_provenance"] == "UNKNOWN_UNVERIFIED" for a in candidates))
            provenance = Path(tmp) / "source.json"
            provenance.write_text('{"base":"explicit-revision"}')
            manifest = make_manifest.make(tmp, binary, candidate=binary,
                candidate_source_revision="explicit-revision",
                candidate_source_manifest=provenance)
            candidates = [a for a in manifest["arms"] if a["name"] in ("fork_off", "skywalker")]
            self.assertTrue(all(a["source_revision"] == "explicit-revision" for a in candidates))
            self.assertTrue(all(a["source_manifest"]["sha256"] == benchmark.sha(provenance) for a in candidates))
            benchmark.validate(manifest)
            provenance.write_text('{"base":"changed"}')
            with self.assertRaisesRegex(ValueError, "source manifest digest mismatch"):
                benchmark.validate(manifest)

    def test_workload_commands_require_an_actual_binary(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(ValueError, "binary must exist"):
                workload_commands.prepare(Path(tmp) / "absent", "candidate", tmp, Path(tmp) / "run")

    @unittest.skipUnless(platform.system() == "Linux", "read-only modes require Linux")
    def test_workload_snapshot_detects_real_content_and_membership_changes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "source"
            source.mkdir()
            file = source / "input"
            file.write_bytes(b"original")
            inventory = {"input": {"kind": "file", "bytes": 8, "sha256": benchmark.sha(file),
                                   "mode_before_readonly": 0o644}}
            inventory_path = root / "inventory.json"
            benchmark.dump(inventory_path, inventory)
            recorded = {"snapshot": str(source), "readonly": True,
                        "inventory": str(inventory_path), "inventory_sha256": benchmark.sha(inventory_path)}
            file.chmod(0o444)
            source.chmod(0o555)
            try:
                workload_commands.verify_snapshot(recorded)
                file.chmod(0o644)
                file.write_bytes(b"modified")
                file.chmod(0o444)
                with self.assertRaisesRegex(ValueError, "snapshot contents"):
                    workload_commands.verify_snapshot(recorded)
                file.chmod(0o644)
                file.write_bytes(b"original")
                file.chmod(0o444)
                source.chmod(0o755)
                (source / "new-package").mkdir(mode=0o555)
                source.chmod(0o555)
                with self.assertRaisesRegex(ValueError, "snapshot contents"):
                    workload_commands.verify_snapshot(recorded)
            finally:
                source.chmod(0o755)


@unittest.skipUnless(platform.system() == "Linux", "actual runner subprocess tests require Linux")
class RunnerFaultTests(unittest.TestCase):
    def test_detached_server_and_worker_are_in_census(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp) / "base"
            (base / "server").mkdir(parents=True)
            helper_file = base / "helper.pid"
            code = ("import subprocess,sys,time; from pathlib import Path; "
                    "p=subprocess.Popen([sys.executable,'-c','import time; time.sleep(3)']); "
                    "Path(sys.argv[1]).write_text(str(p.pid)); time.sleep(3); p.wait()")
            proxy = ("import subprocess,sys; "
                     "p=subprocess.Popen([sys.executable,'-c',sys.argv[1],sys.argv[2],sys.argv[3]],"
                     "stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,"
                     "start_new_session=True); print(p.pid)")
            pid = int(subprocess.check_output([sys.executable, "-c", proxy, code,
                str(helper_file), "--output_base=" + str(base)]))
            try:
                (base / "server/server.pid.txt").write_text(str(pid))
                deadline = time.monotonic() + 2
                while not helper_file.exists() and time.monotonic() < deadline:
                    time.sleep(.01)
                self.assertTrue(helper_file.exists())
                helper = int(helper_file.read_text())
                sample = benchmark.process_sample(None, set(), str(base))
                self.assertEqual(sample["server"]["status"], "validated")
                self.assertNotEqual(sample["server"]["parent_pid"], os.getpid())
                self.assertEqual({pid, helper}, {r["pid"] for r in sample["processes"]})
                self.assertTrue(all(r["pid_namespace"] for r in sample["processes"]))
                self.assertFalse(benchmark.census_errors(sample))
                # A stale/malicious PID file cannot claim an unrelated live process.
                (base / "server/server.pid.txt").write_text(str(os.getpid()))
                sample = benchmark.process_sample(None, set(), str(base))
                self.assertEqual(sample["server"]["status"], "mismatched_live_pid")
                self.assertNotIn(os.getpid(), {r["pid"] for r in sample["processes"]})
            finally:
                os.killpg(pid, signal.SIGTERM)

    def run_candidate(self, fault, added_package=False):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            workspace = root / "fixture"
            fixtures.create(workspace, 2, added_package=added_package)
            binary = root / "fake-bazel"
            binary.write_text(FAKE)
            binary.chmod(0o755)
            manifest = make_manifest.make(workspace, binary)
            if added_package:
                manifest["case"] = "recursive_exclusion"
            manifest["environment"] = {"SKYWALKER_TEST_FAULT": fault}
            manifest["sample_interval_seconds"] = .005
            report = benchmark.run(manifest, root / "results", "functional")
            persisted = json.loads((root / "results/results.json").read_text())
            self.assertEqual(report, persisted)
            self.assertFalse(report["measurements_passed"])
            return report

    def test_control_candidate_passes_functional_only(self):
        report = self.run_candidate("")
        self.assertEqual(report["status"], "FUNCTIONAL_PASS")

    def test_four_real_runner_rejections(self):
        for fault, reason in (("missing", "missing output"), ("corrupt", "wrong output"),
                              ("unused", "undemanded output"), ("source", "input workspace changed")):
            with self.subTest(fault=fault):
                report = self.run_candidate(fault)
                self.assertEqual(report["status"], "FAIL")
                self.assertTrue(any(reason in error for error in report["runs"][0]["oracle_errors"]))

    def test_required_wrong_output_fault_is_rejected(self):
        report = self.run_candidate("corrupt")
        self.assertEqual(report["status"], "FAIL")
        self.assertIn("wrong output: diamond/top.txt", report["runs"][0]["oracle_errors"])

    def test_required_duplicate_actual_producer_fault_is_rejected(self):
        # Fake candidate really launches two different producer processes for the shared output.
        report = self.run_candidate("duplicate")
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual(report["runs"][0]["producer_oracle"]["counts"]["diamond/shared.txt"], 2)
        self.assertIn("duplicate actual producer: diamond/shared.txt", report["runs"][0]["oracle_errors"])

    def test_required_missed_package_addition_fault_is_rejected(self):
        report = self.run_candidate("missed_package", added_package=True)
        self.assertEqual(report["status"], "FAIL")
        self.assertIn("missing output: tree/added/node.txt", report["runs"][0]["oracle_errors"])
        self.assertIn("missing actual producer evidence: tree/added/node.txt",
                      report["runs"][0]["oracle_errors"])
        control = self.run_candidate("", added_package=True)
        self.assertEqual(control["status"], "FUNCTIONAL_PASS")

    def test_required_omitted_live_helper_accounting_is_rejected(self):
        original = benchmark.process_sample
        omitted = set()

        def drop_child(root_pid, owned, marker):
            sample = original(root_pid, owned, marker)
            pid_file = Path(marker).parent / "links/helper-pid.txt"
            helper_pid = int(pid_file.read_text()) if pid_file.exists() else None
            children = [p for p in sample["processes"] if p["pid"] == helper_pid]
            if children:
                victim = children[-1]["pid"]
                omitted.add(victim)
                sample["processes"] = [p for p in sample["processes"] if p["pid"] != victim]
            return sample

        with mock.patch.object(benchmark, "process_sample", side_effect=drop_child):
            report = self.run_candidate("helper")
        self.assertTrue(omitted, "fault must actually omit a live child, not merely exercise a helper")
        self.assertEqual(report["status"], "FAIL")
        self.assertTrue(report["runs"][0]["accounting_errors"])

    def test_performance_hold_executes_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixtures.create(root / "fixture", 2)
            binary = root / "must-not-run"
            binary.write_text("#!/bin/sh\nexit 99\n")
            binary.chmod(0o755)
            manifest = make_manifest.make(root / "fixture", binary)
            with mock.patch.object(benchmark, "execute", side_effect=AssertionError("must not execute")):
                result = benchmark.run(manifest, root / "results", "performance")
            self.assertEqual(result["status"], "HOLD")
            self.assertEqual(result["runs"], [])

    def test_changed_binary_pin_is_rejected_before_execution(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixtures.create(root / "fixture", 2)
            binary = root / "fake"
            binary.write_text(FAKE)
            manifest = make_manifest.make(root / "fixture", binary)
            binary.write_text(FAKE + "\n# changed")
            with self.assertRaisesRegex(ValueError, "binary digest mismatch"):
                benchmark.run(manifest, root / "result", "functional")
            self.assertFalse((root / "result").exists())

    def test_new_run_rejects_legacy_fixture_without_explicit_expansion_labels(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = fixtures.create(root / "fixture", 2)
            del fixture["cases"]["explicit"]["expected_labels"]
            (root / "fixture/fixture.json").write_text(json.dumps(fixture))
            binary = root / "fake"
            binary.write_text(FAKE)
            manifest = make_manifest.make(root / "fixture", binary)
            with self.assertRaisesRegex(ValueError, "regenerate fixture"):
                benchmark.run(manifest, root / "results", "functional")
            self.assertFalse((root / "results").exists())


if __name__ == "__main__":
    unittest.main()
