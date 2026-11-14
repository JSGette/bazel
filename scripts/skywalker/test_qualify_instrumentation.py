"""Protocol/fault tests only: synthetic numbers never establish a measurement claim."""

from copy import deepcopy
import unittest

import qualify_instrumentation as q


def config():
    return {
        "pins": {name: {"sha256": "a" * 64} for name in
                 ("binary", "launcher", "python", "harness", "fixture")},
        "execution_scope": "local-linux-sandbox",
        "os_cache": "uncontrolled",
        "resources": {"cpu_quota_us": 200000, "cpu_period_us": 100000,
                      "memory_max_bytes": 2 * 1024**3, "timeout_seconds": 120},
        "accounting_boundary": "fresh-cgroup-lifetime-and-independent-monotonic-clock",
        "observer_scope": "inside-charged-cohort",
        "launcher_scope": "inside-charged-cohort",
        "lifecycle_costs": ["capture", "attachment", "validation", "publication", "shutdown"],
        "cache_state_id": "fresh-application-frozen-repository-seed-v1",
        "common_path_overhead_qualified": True,
    }


def evidence(registration, ratio=1.01):
    rows = []
    for stage in ("pilot", "confirmation"):
        for block, arms in enumerate(registration["schedule"][stage]):
            for arm in arms:
                scale = ratio if arm == "observed" else 1
                snapshots = {
                    role: {"fresh": True, "quiescent": True, "inode": i + 1,
                           "cpu_usage_usec": 100000, "memory_peak_bytes": 100000,
                           "oom": 0, "oom_kill": 0}
                    for i, role in enumerate(("whole", *q.ROLES))
                }
                snapshots["observer"]["cpu_usage_usec"] = 0 if arm == "boundary_only" else 3000
                snapshots["whole"]["cpu_usage_usec"] = int(300000 * scale)
                snapshots["control"]["cpu_usage_usec"] = (
                    snapshots["whole"]["cpu_usage_usec"] - 200000
                    - snapshots["observer"]["cpu_usage_usec"])
                endpoints = {name: i * 1000 for i, name in enumerate(q.ENDPOINTS)}
                endpoints["maintenance_quiescence"] = int(1e9 * scale)
                rows.append({
                    "stage": stage, "block": block, "arm": arm,
                    "registration_sha256": q.json_digest(registration), "started_unix_ns": 2,
                    "returncode": 0, "timed_out": False, "oracle_errors": [],
                    "source_unchanged": True, "pins_unchanged": True,
                    "observed_runners": ["linux-sandbox"], "cache_state_id": config()["cache_state_id"],
                    "host_contention": False, "excluded_processes": [], "unmeasured_costs": [],
                    "effective_resources": config()["resources"],
                    "endpoints_monotonic_ns": endpoints, "final_counters": snapshots,
                })
    return rows


class QualificationTests(unittest.TestCase):
    def setUp(self):
        self.registration = q.registration(config(), 12, created_ns=1)
        self.rows = evidence(self.registration)

    def hold(self, rows=None):
        result = q.assess(self.registration, self.rows if rows is None else rows)
        self.assertEqual(result["status"], "HOLD", result)
        self.assertFalse(result["M0_complete"])

    def test_fixed_default_freezes_all_52_runs(self):
        value = q.registration(config(), created_ns=1)
        self.assertEqual(sum(len(x) for schedule in value["schedule"].values() for x in schedule), 52)
        self.assertEqual(value["confirmation_blocks"], 20)
        for schedule in value["schedule"].values():
            for start in range(0, len(schedule) - 1, 2):
                self.assertEqual(set(schedule[start] + schedule[start + 1]), set(q.ARMS))
                self.assertNotEqual(schedule[start], schedule[start + 1])

    def test_count_boundaries_and_original_threshold_cannot_be_relaxed(self):
        for count in (0, 6, 11, 31, True):
            with self.assertRaises(ValueError):
                q.registration(config(), count)
        changed = deepcopy(self.registration)
        changed["ceiling"] = 1.1
        with self.assertRaises(ValueError):
            q.validate_registration(changed)

    def test_same_work_small_overhead_passes_only_local_gate(self):
        result = q.assess(self.registration, self.rows)
        self.assertEqual(result["status"], "PASS")
        self.assertFalse(result["M0_complete"])
        self.assertFalse(result["performance_advantage_claim"])
        self.assertEqual({r["alpha"] for r in result["comparisons"]}, {0.025})
        self.assertTrue(all(r["high"] <= 1.05 for r in result["comparisons"]))

    def test_observer_mode_and_native_log_scope_are_frozen(self):
        self.registration["config"].update(observer_mode="cgroup-placement",
            observer_stop="inherited-pipe", observer_interval_seconds=0.25,
            observed_logs=["execution.json"])
        q.validate_registration(self.registration)
        for row in self.rows:
            row.update(registration_sha256=q.json_digest(self.registration),
                       observer_mode="cgroup-placement")
        self.assertEqual(q.assess(self.registration, self.rows)["status"], "PASS")
        self.rows[0]["observer_mode"] = "process-pss"
        self.hold()
        self.registration["config"]["observed_logs"] = []
        with self.assertRaisesRegex(ValueError, "logging scope changed"):
            q.validate_registration(self.registration)

    def test_clear_overhead_regression_fails(self):
        result = q.assess(self.registration, evidence(self.registration, ratio=1.1))
        self.assertEqual(result["status"], "FAIL")

    def test_interval_overlap_holds_without_optional_extension(self):
        for row in self.rows:
            if row["stage"] == "confirmation" and row["arm"] == "observed":
                row["endpoints_monotonic_ns"]["maintenance_quiescence"] = (
                    900000000 if row["block"] % 2 else 1200000000)
        self.hold()

    def test_pilots_never_enter_confirmation_statistic(self):
        for row in self.rows:
            if row["stage"] == "pilot" and row["arm"] == "observed":
                row["endpoints_monotonic_ns"]["maintenance_quiescence"] *= 100
        self.assertEqual(q.assess(self.registration, self.rows)["status"], "PASS")

    def test_missing_extra_duplicate_and_reordered_rows_hold(self):
        for rows in (self.rows[:-1], self.rows + [self.rows[-1]],
                     [self.rows[0], *self.rows[:-1]], list(reversed(self.rows))):
            with self.subTest(length=len(rows)):
                self.hold(rows)

    def test_wrong_output_duplicate_producer_missing_package_and_helper_faults_hold(self):
        for fault in ("wrong output", "duplicate action", "missed package addition", "omitted helper"):
            rows = deepcopy(self.rows)
            rows[0]["oracle_errors"] = [fault]
            self.hold(rows)

    def test_missing_observer_or_launcher_accounting_holds(self):
        for field, value in (("excluded_processes", ["outer observer"]),
                             ("excluded_processes", ["clone3 launcher"]),
                             ("unmeasured_costs", ["publication"])):
            rows = deepcopy(self.rows)
            rows[0][field] = value
            self.hold(rows)

    def test_no_residual_substitution_for_independent_action_counter(self):
        del self.rows[0]["final_counters"]["actions"]
        self.hold()

    def test_zero_observer_cpu_is_not_counted_as_measured(self):
        row = next(r for r in self.rows if r["arm"] == "observed")
        row["final_counters"]["control"]["cpu_usage_usec"] += 3000
        row["final_counters"]["observer"]["cpu_usage_usec"] = 0
        self.hold()

    def test_unaccounted_helper_cpu_holds(self):
        self.rows[0]["final_counters"]["whole"]["cpu_usage_usec"] += 1001
        self.hold()

    def test_peak_is_not_sum_of_child_peaks(self):
        self.rows[0]["final_counters"]["whole"]["memory_peak_bytes"] = 150000
        q.validate_row(self.rows[0], self.registration)

    def test_cgroup_oom_budget_limit_and_changed_resources_hold(self):
        mutations = (
            lambda r: r["final_counters"]["whole"].update(oom=1),
            lambda r: r["final_counters"]["whole"].update(memory_peak_bytes=2 * 1024**3 + 1),
            lambda r: r["effective_resources"].update(cpu_quota_us=400000),
            lambda r: r["final_counters"]["actions"].update(quiescent=False),
            lambda r: r["final_counters"]["actions"].update(inode=1),
        )
        for mutate in mutations:
            rows = deepcopy(self.rows)
            mutate(rows[0])
            self.hold(rows)

    def test_lifecycle_failure_and_unknown_executor_hold(self):
        for field, value in (("returncode", 1), ("timed_out", True),
                             ("observed_runners", ["local"]), ("pins_unchanged", False),
                             ("host_contention", True), ("cache_state_id", "later-warmed-cache")):
            rows = deepcopy(self.rows)
            rows[0][field] = value
            self.hold(rows)

    def test_missing_or_reversed_endpoint_holds(self):
        rows = deepcopy(self.rows)
        del rows[0]["endpoints_monotonic_ns"]["durable_completion"]
        self.hold(rows)
        self.rows[0]["endpoints_monotonic_ns"]["client_return"] = -1
        self.hold()

    def test_changed_registration_or_run_before_registration_holds(self):
        for field, value in (("registration_sha256", "b" * 64), ("started_unix_ns", 1)):
            rows = deepcopy(self.rows)
            rows[0][field] = value
            self.hold(rows)

    def test_unknown_observer_placement_rejected_at_registration(self):
        for role in ("observer_scope", "launcher_scope"):
            value = config()
            value[role] = "excluded"
            with self.assertRaises(ValueError):
                q.registration(value)

    def test_unknown_common_scaffold_overhead_does_not_pass_full_gate(self):
        value = config()
        value["common_path_overhead_qualified"] = False
        registered = q.registration(value, 12, created_ns=1)
        result = q.assess(registered, evidence(registered))
        self.assertEqual(result["status"], "HOLD")
        self.assertEqual(result["instrumentation_comparison_gate"], "PASS")

    def test_durability_can_precede_client_return(self):
        self.rows[0]["endpoints_monotonic_ns"]["durable_completion"] = 4500
        q.validate_row(self.rows[0], self.registration)

    def test_ordinary_cleanup_comparison_requires_action_counter_only_for_observed(self):
        value = config()
        value["common_path_overhead_qualified"] = False
        value["comparison"] = "ordinary-cleanup-vs-observed-retention"
        registered = q.registration(value, 12, created_ns=1)
        rows = evidence(registered)
        for row in rows:
            if row["arm"] == "boundary_only":
                del row["final_counters"]["actions"]
                row["action_partition"] = "unavailable-after-ordinary-cleanup"
        self.assertEqual(q.assess(registered, rows)["status"], "PASS")
        del next(r for r in rows if r["arm"] == "observed")["final_counters"]["actions"]
        self.assertEqual(q.assess(registered, rows)["status"], "HOLD")


if __name__ == "__main__":
    unittest.main()
