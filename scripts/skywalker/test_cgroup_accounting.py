"""Pure parser tests plus opt-in real, task-owned cgroup launch oracles."""
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
import unittest

import cgroup_accounting as cg


class CounterTests(unittest.TestCase):
    def test_keyed_counters_do_not_depend_on_order(self):
        self.assertEqual(cg.flat_counters("system_usec 3\nusage_usec 9\n"),
                         {"system_usec": 3, "usage_usec": 9})
        with self.assertRaises(ValueError):
            cg.flat_counters("usage_usec 1\nusage_usec 2\n")

    def test_pressure_totals_remain_integer_microseconds(self):
        self.assertEqual(cg.pressure("some avg10=0.01 avg60=0.00 total=123456789123\n"),
                         {"some": {"avg10": .01, "avg60": .0, "total": 123456789123}})

    def test_delta_never_subtracts_memory_peaks_or_gauges(self):
        before = {"files": {"cpu.stat": {"usage_usec": 4}, "memory.peak": 100,
                            "memory.current": 50}}
        after = {"files": {"cpu.stat": {"usage_usec": 10}, "memory.peak": 150,
                           "memory.current": 0}}
        self.assertEqual(cg.delta(before, after),
                         {"cpu": {"usage_usec": 6}, "pressure_total_usec": {}})
        with self.assertRaises(ValueError):
            cg.delta(after, before)

    def test_mount_root_is_rejected_before_any_mutation(self):
        if platform.system() == "Linux":
            with self.assertRaises(ValueError):
                cg.OwnedCohort("/sys/fs/cgroup")


@unittest.skipUnless(platform.system() == "Linux" and os.environ.get("SKYWALKER_TEST_CGROUP_PARENT"),
                     "set an explicitly delegated owned cgroup parent for kernel tests")
class KernelAccountingTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix="skywalker-cgroup-tests-")
        cls.launcher = Path(cls.tmp.name) / "cgroup_launch"
        subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-Werror",
                        str(Path(__file__).with_name("cgroup_launch.c")), "-o", str(cls.launcher)],
                       check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def setUp(self):
        self.cohort = cg.OwnedCohort(os.environ["SKYWALKER_TEST_CGROUP_PARENT"])

    def tearDown(self):
        if self.cohort.populated():
            self.cohort.terminate_owned()
        self.cohort.close()

    def test_short_lived_children_cpu_survives_exit_without_process_polling(self):
        code = r'''
import json, os, resource, time
from pathlib import Path
placement = Path('/proc/self/cgroup').read_text().strip()
for i in range(12):
    child = os.fork()
    if child == 0:
        data = bytearray(512 * 1024)
        start = time.process_time_ns()
        while time.process_time_ns() - start < 5_000_000:
            data[0] = (data[0] + 1) % 256
        os._exit(0)
    os.waitpid(child, 0)
usage = resource.getrusage(resource.RUSAGE_CHILDREN)
print(json.dumps({'placement': placement,
                  'child_cpu_usec': int((usage.ru_utime + usage.ru_stime) * 1_000_000)}))
'''
        result = self.cohort.run(self.launcher, [sys.executable, "-c", code])
        self.assertEqual(result["returncode"], 0, result["stderr"])
        oracle = json.loads(result["stdout"])
        expected = str(self.cohort.groups["control"][0].relative_to(cg.CGROUP_MOUNT))
        self.assertEqual(oracle["placement"], "0::/" + expected)
        self.assertGreater(oracle["child_cpu_usec"], 40_000)
        self.assertGreaterEqual(result["delta"]["control"]["cpu"]["usage_usec"],
                                oracle["child_cpu_usec"] - 2000)
        self.assertEqual(result["delta"]["actions"]["cpu"]["usage_usec"], 0)
        self.assertGreater(result["after"]["control"]["files"]["memory.peak"], 0)
        self.assertEqual(result["after"]["cohort"]["files"]["cgroup.events"]["populated"], 0)
        self.assertIn("cpu.pressure", result["after"]["cohort"]["files"])

    def test_action_child_is_born_in_sibling_and_grandchildren_inherit(self):
        action_fd = self.cohort.directory_fd("actions")
        action = r'''
import json, os, time
from pathlib import Path
child = os.fork()
if child == 0:
    print(json.dumps({'kind': 'grandchild', 'placement': Path('/proc/self/cgroup').read_text().strip()}), flush=True)
    start = time.process_time_ns()
    while time.process_time_ns() - start < 10_000_000: pass
    os._exit(0)
os.waitpid(child, 0)
print(json.dumps({'kind': 'action', 'placement': Path('/proc/self/cgroup').read_text().strip()}))
'''
        control = r'''
import json, subprocess, sys
from pathlib import Path
print(json.dumps({'kind': 'control', 'placement': Path('/proc/self/cgroup').read_text().strip()}), flush=True)
fd = int(sys.argv[2])
subprocess.run([sys.argv[1], str(fd), '--', sys.executable, '-c', sys.argv[3]], pass_fds=(fd,), check=True)
'''
        try:
            result = self.cohort.run(self.launcher,
                [sys.executable, "-c", control, str(self.launcher), str(action_fd), action],
                pass_fds=(action_fd,))
        finally:
            os.close(action_fd)
        self.assertEqual(result["returncode"], 0, result["stderr"])
        rows = {row["kind"]: row["placement"] for row in
                map(json.loads, result["stdout"].splitlines())}
        for kind, group in (("control", "control"), ("action", "actions"), ("grandchild", "actions")):
            expected = str(self.cohort.groups[group][0].relative_to(cg.CGROUP_MOUNT))
            self.assertEqual(rows[kind], "0::/" + expected)
        self.assertGreater(result["delta"]["actions"]["cpu"]["usage_usec"], 10_000)
        self.assertGreater(result["delta"]["control"]["cpu"]["usage_usec"], 0)
        self.assertGreater(result["after"]["cohort"]["files"]["memory.peak"], 0)

    def test_timeout_kills_only_owned_descendants(self):
        result = self.cohort.run(self.launcher,
            [sys.executable, "-c", "import time; time.sleep(30)"], timeout=.1)
        self.assertTrue(result["timed_out"])
        self.assertFalse(self.cohort.populated())


if __name__ == "__main__":
    unittest.main()
