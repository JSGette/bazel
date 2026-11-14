"""Pure qualification-oracle tests: no Bazel invocation or cgroup mutation."""

import argparse
import copy
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest

import qualify_bazel_cgroups as qualification


class QualificationOraclesTest(unittest.TestCase):
    def execution(self, identity="000"):
        output = "bazel-out/k8-fastbuild/bin/record_" + identity + ".json"
        return {"targetLabel": "//:action_" + identity, "runner": "linux-sandbox",
                "listedOutputs": [output], "actualOutputs": [{"path": output}]}

    def test_success_requires_every_uncached_sandbox_action(self):
        records = [self.execution("000"), self.execution("001")]
        self.assertEqual(qualification.execution_oracle(records, ["000", "001"]),
                         {"expected": 2, "actual": 2, "runner": "linux-sandbox"})
        for changed in (records[:1], records + records[:1], records + [self.execution("002")]):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                qualification.execution_oracle(changed, ["000", "001"])

    def test_strategy_flag_does_not_substitute_for_execution_log_runner(self):
        for field, value in (("runner", "processwrapper-sandbox"), ("runner", "local"),
                             ("runner", "worker"), ("runner", "disk cache hit"),
                             ("cacheHit", True), ("exitCode", 1), ("status", "FAILED")):
            record = self.execution()
            record[field] = value
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                qualification.execution_oracle([record], ["000"])

    def test_producer_must_report_exact_actual_and_listed_output(self):
        for field, value in (("actualOutputs", []), ("listedOutputs", []),
                             ("actualOutputs", [{"path": "wrong"}]),
                             ("listedOutputs", ["record_000.json", "extra"])):
            record = self.execution()
            record[field] = value
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                qualification.execution_oracle([record], ["000"])

    def test_json_stream_accepts_pretty_concatenated_messages_not_arrays(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "execution.json"
            record = self.execution()
            path.write_text(json.dumps(record, indent=2) + "\n" + json.dumps(record))
            self.assertEqual(qualification.read_json_stream(path), [record, record])
            path.write_text("[]")
            with self.assertRaises(ValueError):
                qualification.read_json_stream(path)

    def test_membership_rejects_other_hierarchies_or_traversal(self):
        self.assertEqual(qualification.cgroup_path("0::/owned/control\n"), Path("/owned/control"))
        for raw in ("2:cpu:/owned", "0::relative", "0::/a\n2:memory:/a", "0::/a/../b",
                    "0::/a/./b"):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                qualification.cgroup_path(raw)

    def test_action_requires_exact_owned_parent_and_sandbox_scope(self):
        parent = qualification.cg.CGROUP_MOUNT / "owned/blaze_123_spawns.slice"
        raw = "0::/owned/blaze_123_spawns.slice/sandbox_1.scope\n"
        self.assertEqual(qualification.action_path(raw, parent), parent / "sandbox_1.scope")
        for wrong in ("0::/owned/control", "0::/other/blaze_123_spawns.slice/sandbox_1.scope",
                      "0::/owned/blaze_123_spawns.slice/not_sandbox", raw.strip() + "/nested"):
            with self.subTest(wrong=wrong), self.assertRaises(ValueError):
                qualification.action_path(wrong, parent)

    def test_output_proves_action_and_short_helpers_stay_in_validated_group(self):
        parent = qualification.cg.CGROUP_MOUNT / "owned/blaze_123_spawns.slice"
        raw = "0::/owned/blaze_123_spawns.slice/sandbox_1.scope\n"
        record = {"identity": "000", "placement": raw, "final_placement": raw,
                  "children": [{"placement": raw, "cpu_ns": 5_000_000} for _ in range(3)]}
        registration = {"placement": raw}
        self.assertEqual(qualification.verify_output(record, "000", parent, registration)["children"], 3)
        wrong = copy.deepcopy(record)
        wrong["children"][0]["placement"] = "0::/owned/control"
        with self.assertRaises(ValueError):
            qualification.verify_output(wrong, "000", parent, registration)
        wrong = copy.deepcopy(record)
        wrong["final_placement"] = "0::/owned/control"
        with self.assertRaises(ValueError):
            qualification.verify_output(wrong, "000", parent, registration)

    def test_generated_programs_compile_without_running_them(self):
        compile(qualification.ACTION_SOURCE, "generated action.py", "exec")
        compile(qualification.CONTROL_SOURCE, "generated control.py", "exec")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hashes = qualification.generate_fixture(root, ["000", "001"], Path("/usr/bin/python3.12"), 60)
            self.assertEqual(set(hashes), {"BUILD.bazel", "MODULE.bazel", "action.py"})
            build = (root / "workspace/BUILD.bazel").read_text()
            self.assertEqual(build.count("genrule("), 2)
            self.assertIn("action_000", build)
            self.assertIn("action_001", build)
            self.assertNotIn("load(", build)

    def test_argv_forces_sandbox_limit_fresh_state_and_rc_isolation(self):
        args = argparse.Namespace(binary="/pinned/bazel", heap_mb=512, jobs=2,
                                  local_memory_mb=1024, action_memory_mb=256, skywalker=True)
        build, shutdown = qualification.argv_for(Path("/owned/run"), args, ["000"])
        for expected in ("--ignore_all_rc_files", "--spawn_strategy=linux-sandbox",
                         "--genrule_strategy=linux-sandbox", "--experimental_sandbox_memory_limit_mb=256",
                         "--remote_executor=", "--remote_cache=", "--disk_cache=",
                         "--experimental_skywalker", "--experimental_skywalker_target_window=2"):
            self.assertIn(expected, build)
        self.assertEqual(build[-2:], ["--", "//:action_000"])
        self.assertEqual(shutdown[-1], "shutdown")
        self.assertIn("--output_base=/owned/run/base", shutdown)
        self.assertNotIn("--batch", build)

    def test_final_accounting_fails_closed_on_missing_or_unattributed_evidence(self):
        parent = qualification.cg.CGROUP_MOUNT / "owned/blaze_123_spawns.slice"
        raw = "0::/owned/blaze_123_spawns.slice/sandbox_1.scope\n"
        groups = SimpleNamespace(parent=parent, registrations={"000": {"placement": raw}})
        counters = {}
        for role, cpu in (("cohort", 16000), ("control", 1000), ("bazel_actions", 15000), ("actions", 0)):
            counters[role] = {"files": {"cpu.stat": {"usage_usec": cpu}, "memory.stat": {},
                                       "memory.peak": 1024, "cpu.pressure": {}, "memory.pressure": {},
                                       "memory.events": {"oom": 0}, "cgroup.events": {"populated": 0}}}
        before = {role: {"files": {"cpu.stat": {"usage_usec": 0}}}
                  for role in ("cohort", "control", "actions")}
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "links/bazel-bin").mkdir(parents=True)
            (root / "links/bazel-bin/record_000.json").write_text(json.dumps({
                "identity": "000", "placement": raw, "final_placement": raw,
                "children": [{"placement": raw, "cpu_ns": 5_000_000} for _ in range(3)]}))
            (root / "control-result.json").write_text(json.dumps({"commands": [
                {"kind": "build", "returncode": 0}, {"kind": "shutdown", "returncode": 0}]}))
            (root / "execution.json").write_text(json.dumps(self.execution()))
            result = qualification.final_oracle(before, counters, groups, root, ["000"])
            self.assertEqual(result["unattributed_cpu_residual_usec"], 0)
            self.assertNotIn("memory.peak", result["delta"]["control"])
            bad_cases = []
            missing = copy.deepcopy(counters)
            del missing["control"]["files"]["memory.peak"]
            bad_cases.append(missing)
            busy = copy.deepcopy(counters)
            busy["cohort"]["files"]["cgroup.events"]["populated"] = 1
            bad_cases.append(busy)
            oom = copy.deepcopy(counters)
            oom["bazel_actions"]["files"]["memory.events"]["oom"] = 1
            bad_cases.append(oom)
            unattributed = copy.deepcopy(counters)
            unattributed["cohort"]["files"]["cpu.stat"]["usage_usec"] += 5000
            bad_cases.append(unattributed)
            wrong_leaf = copy.deepcopy(counters)
            wrong_leaf["actions"]["files"]["cpu.stat"]["usage_usec"] = 1
            bad_cases.append(wrong_leaf)
            for bad in bad_cases:
                with self.subTest(bad=bad), self.assertRaises(ValueError):
                    qualification.final_oracle(before, bad, groups, root, ["000"])


if __name__ == "__main__":
    unittest.main()
