"""Preregister and assess M0 paired instrumentation overhead; never infer attribution.

The coarse boundary is independent of the optional observer. A passing statistical
gate qualifies only the declared measurement path and fixture, not M0 or M3 as a
whole. Preparation/attachment/publication costs must be recorded, not discarded.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path
import time

import benchmark


ARMS = ("boundary_only", "observed")
ROLES = ("control", "actions", "observer", "launcher")
ENDPOINTS = ("invocation_start", "source_ready", "demand_established", "first_action_start",
             "last_action_finish", "client_return", "durable_completion", "maintenance_quiescence")
SCHEMA = "skywalker-m0-instrumentation-v1"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def json_digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def write_new(path, value):
    with Path(path).open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def registration(config, confirmation_blocks=20, seed=20261114, created_ns=None):
    """Freeze the default sample up front; pilots never authorize extending confirmation."""
    require(type(confirmation_blocks) is int and 12 <= confirmation_blocks <= 30,
            "Confirmation count must be fixed between 12 and 30")
    require(type(seed) is int, "Seed must be an integer")
    result = {
        "schema": SCHEMA,
        "created_unix_ns": time.time_ns() if created_ns is None else created_ns,
        "pilot_blocks": 6,
        "confirmation_blocks": confirmation_blocks,
        "confirmation_count_frozen_before_pilot": True,
        "sampling_policy": "Six pilots precede the fixed confirmation. No sample-count adaptation, extension, exclusions or stopping on a favorable result.",
        "seed": seed,
        "arms": list(ARMS),
        "ceiling": 1.05,
        "familywise_alpha": 0.05,
        "primary_metrics": ["wall_seconds", "charged_cpu_usec"],
        "resamples": 10000,
        "schedule": {
            "pilot": benchmark.schedule(ARMS, 6, seed),
            "confirmation": benchmark.schedule(ARMS, confirmation_blocks, seed + 1),
        },
        "config": config,
        "performance_advantage_claim": False,
    }
    validate_registration(result)
    return result


def validate_registration(value):
    require(value.get("schema") == SCHEMA, "Wrong registration schema")
    require(value.get("pilot_blocks") == 6, "Exactly six pilot blocks are required")
    count = value.get("confirmation_blocks")
    require(type(count) is int and 12 <= count <= 30, "Invalid frozen confirmation count")
    require(value.get("confirmation_count_frozen_before_pilot") is True, "Sample count not frozen")
    require(value.get("arms") == list(ARMS), "Unexpected arms")
    require(value.get("ceiling") == 1.05 and value.get("familywise_alpha") == 0.05,
            "The original 1.05/95% acceptance threshold cannot be changed")
    require(value.get("primary_metrics") == ["wall_seconds", "charged_cpu_usec"], "Metric selection changed")
    require(type(value.get("created_unix_ns")) is int and value["created_unix_ns"] > 0,
            "Registration timestamp missing")
    require(type(value.get("resamples")) is int and value["resamples"] >= 10000,
            "Insufficient resamples")
    for stage, blocks, seed in (("pilot", 6, value["seed"]),
                                ("confirmation", count, value["seed"] + 1)):
        require(value["schedule"][stage] == benchmark.schedule(ARMS, blocks, seed),
                "Frozen balanced randomized schedule changed")
    config = value["config"]
    for name in ("binary", "launcher", "python", "harness", "fixture"):
        pin = config.get("pins", {}).get(name, {})
        require(isinstance(pin.get("sha256"), str) and len(pin["sha256"]) == 64
                and all(c in "0123456789abcdef" for c in pin["sha256"]), "Missing pin: " + name)
    require(config.get("execution_scope") == "local-linux-sandbox", "Unqualified executor scope")
    require(config.get("os_cache") in ("warm", "uncontrolled"), "No global cache flush is supported")
    resources = config.get("resources", {})
    for name in ("cpu_quota_us", "cpu_period_us", "memory_max_bytes", "timeout_seconds"):
        require(type(resources.get(name)) is int and resources[name] > 0, "Missing resource: " + name)
    require(resources["cpu_quota_us"] <= 4 * resources["cpu_period_us"], "Fixture CPU limit exceeds four CPUs")
    require(resources["memory_max_bytes"] <= 4 * 1024**3, "Fixture memory limit exceeds 4 GiB")
    require(config.get("accounting_boundary") == "fresh-cgroup-lifetime-and-independent-monotonic-clock",
            "Unqualified coarse boundary")
    require(config.get("observer_scope") == "inside-charged-cohort", "Observer CPU cannot be excluded")
    require(config.get("launcher_scope") == "inside-charged-cohort", "Launcher CPU cannot be excluded")
    require(config.get("lifecycle_costs") == ["capture", "attachment", "validation", "publication", "shutdown"],
            "Lifecycle cost scope is incomplete")
    if "observer_mode" in config:
        mode = config["observer_mode"]
        require(mode in ("cgroup-placement", "process-pss"), "Unknown observer mode")
        interval = config.get("observer_interval_seconds")
        require(type(interval) in (int, float) and 0.05 <= interval <= 1.0,
                "Observer cadence outside registered bounds")
        require(config.get("observer_stop") == "inherited-pipe", "Observer stop path changed")
        expected_logs = ["execution.json"] + (["bep.jsonl"] if mode == "process-pss" else [])
        require(config.get("observed_logs") == expected_logs, "Native execution logging scope changed")


def validate_counters(row, config):
    """Use fresh lifetime counters after quiescence, never sampled PID sums or peak sums."""
    snapshots = row["final_counters"]
    ordinary = (config.get("comparison") == "ordinary-cleanup-vs-observed-retention"
                and row["arm"] == "boundary_only")
    roles = tuple(role for role in ROLES if not (ordinary and role == "actions"))
    require(set(snapshots) == {"whole", *roles}, "Independent role counters missing")
    if ordinary:
        require(row.get("action_partition") == "unavailable-after-ordinary-cleanup",
                "Do not fabricate a baseline action counter from whole minus control")
    cpu = {}
    for role, snapshot in snapshots.items():
        require(snapshot.get("fresh") is True and snapshot.get("quiescent") is True,
                "Counters are not fresh quiescent lifetime values: " + role)
        require(type(snapshot.get("inode")) is int and snapshot["inode"] > 0, "Cgroup identity missing")
        value = snapshot.get("cpu_usage_usec")
        require(type(value) is int and value >= 0, "Invalid CPU counter")
        cpu[role] = value
        require(type(snapshot.get("memory_peak_bytes")) is int and snapshot["memory_peak_bytes"] >= 0,
                "Independent memory peak missing")
        require(snapshot.get("oom") == 0 and snapshot.get("oom_kill") == 0, "OOM invalidates the run")
    require(len({s["inode"] for s in snapshots.values()}) == len(snapshots), "Role cgroups alias")
    residual = cpu["whole"] - sum(cpu[role] for role in roles)
    require(residual >= -1000 if ordinary else abs(residual) <= 1000,
            "CPU partition has unaccounted work")
    require((ordinary or cpu["actions"] > 0) and cpu["control"] > 0 and cpu["launcher"] > 0,
            "Declared work/launcher scope is empty")
    require(row["arm"] != "observed" or cpu["observer"] > 0, "Observed arm omitted observer CPU")
    require(row.get("excluded_processes") == [], "Required process CPU was excluded")
    require(row.get("unmeasured_costs") == [], "Lifecycle costs remain unmeasured")
    require(row.get("effective_resources") == config["resources"], "Effective resource limits changed")
    require(snapshots["whole"]["memory_peak_bytes"] <= config["resources"]["memory_max_bytes"],
            "Whole-cohort peak exceeds the registered limit")
    return cpu["whole"], residual


def validate_row(row, registered):
    require(row.get("registration_sha256") == json_digest(registered), "Run registration changed")
    require(row.get("started_unix_ns", 0) > registered["created_unix_ns"], "Run predates registration")
    require(row.get("arm") in ARMS, "Unknown arm")
    require(row.get("returncode") == 0 and row.get("timed_out") is False, "Workload/lifecycle failed")
    require(row.get("oracle_errors") == [], "Output, producer, discovery or helper oracle failed")
    require(row.get("source_unchanged") is True and row.get("pins_unchanged") is True,
            "Inputs/toolchain changed")
    require(row.get("observed_runners") == ["linux-sandbox"], "Executor fallback is unqualified")
    require(row.get("cache_state_id") == registered["config"]["cache_state_id"], "Cache-state registration changed")
    require(row.get("host_contention") is False, "Host contention prevents qualification")
    if "observer_mode" in registered["config"]:
        require(row.get("observer_mode") == registered["config"]["observer_mode"],
                "Run observer mode differs from registration")
    endpoints = row.get("endpoints_monotonic_ns", {})
    require(set(endpoints) == set(ENDPOINTS), "Lifecycle endpoint missing")
    require(all(type(endpoints[name]) is int for name in ENDPOINTS), "Noninteger endpoint")
    require(all(endpoints["invocation_start"] <= value <= endpoints["maintenance_quiescence"]
                for value in endpoints.values()), "Lifecycle endpoints outside invocation")
    ordered = ENDPOINTS[:6]
    require(all(endpoints[a] <= endpoints[b] for a, b in zip(ordered, ordered[1:])),
            "Causal lifecycle endpoints out of order")
    require(endpoints["last_action_finish"] <= endpoints["durable_completion"],
            "Final durability precedes required work")
    wall = (endpoints["maintenance_quiescence"] - endpoints["invocation_start"]) / 1e9
    require(math.isfinite(wall) and wall > 0, "Invalid lifecycle wall time")
    cpu, residual = validate_counters(row, registered["config"])
    return {"wall_seconds": wall, "charged_cpu_usec": cpu, "cpu_residual_usec": residual}


def assess(registered, rows):
    validate_registration(registered)
    expected = [(stage, block, arm)
                for stage in ("pilot", "confirmation")
                for block, arms in enumerate(registered["schedule"][stage]) for arm in arms]
    actual = [(row.get("stage"), row.get("block"), row.get("arm")) for row in rows]
    base = {"schema": SCHEMA, "registration_sha256": json_digest(registered),
            "performance_advantage_claim": False, "M0_complete": False,
            "scope": "Only the registered local instrumentation path/fixture; no whole-project gate upgrade."}
    if actual != expected:
        return {**base, "status": "HOLD", "reasons": ["Missing, duplicate, reordered or extra runs; fixed sample not complete"]}
    values = {}
    errors = []
    for row in rows:
        try:
            values[(row["stage"], row["block"], row["arm"])] = validate_row(row, registered)
        except (ValueError, KeyError, TypeError) as error:
            errors.append({"stage": row["stage"], "block": row["block"], "arm": row["arm"],
                           "reason": str(error)})
    if errors:
        return {**base, "status": "HOLD", "reasons": errors,
                "note": "Failed/missing attribution is never removed from the sample or treated as zero cost."}
    comparisons = []
    alpha = registered["familywise_alpha"] / len(registered["primary_metrics"])
    for metric in registered["primary_metrics"]:
        pairs = [(values[("confirmation", block, ARMS[0])][metric],
                  values[("confirmation", block, ARMS[1])][metric])
                 for block in range(registered["confirmation_blocks"])]
        interval = benchmark.ratio_interval(pairs, seed=registered["seed"],
                                            resamples=registered["resamples"], alpha=alpha)
        status = benchmark.ceiling_gate(interval, registered["ceiling"])
        comparisons.append({"metric": metric, **interval,
                            "status": "HOLD" if status == "INCONCLUSIVE" else status})
    decision = "FAIL" if any(r["status"] == "FAIL" for r in comparisons) else (
        "PASS" if all(r["status"] == "PASS" for r in comparisons) else "HOLD")
    scaffold = (registered["config"].get("common_path_overhead_qualified") is True
                or registered["config"].get("comparison") == "ordinary-cleanup-vs-observed-retention")
    return {**base, "status": decision if scaffold else "HOLD", "comparisons": comparisons,
            "instrumentation_comparison_gate": decision,
            "comparison_scope": registered["config"].get("comparison", "incremental-observer"),
            "common_path_overhead_qualified": scaffold,
            "remaining_holds": [] if scaffold else [
                "Common coarse boundary/native action-parent retention overhead is not independently qualified against ordinary execution"],
            "pilot_blocks": 6, "confirmation_blocks": registered["confirmation_blocks"],
            "familywise_procedure": "Bonferroni: two two-sided percentile-bootstrap intervals, alpha=0.025 each",
            "decision": "Both upper simultaneous interval bounds must be <=1.05; no optional continuation."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)
    freeze = subparsers.add_parser("register")
    freeze.add_argument("--config", type=Path, required=True)
    freeze.add_argument("--confirmation-blocks", type=int, default=20)
    freeze.add_argument("--seed", type=int, default=20261114)
    freeze.add_argument("--output", type=Path, required=True)
    check = subparsers.add_parser("assess")
    check.add_argument("--registration", type=Path, required=True)
    check.add_argument("--runs", type=Path, required=True)
    check.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "register":
        result = registration(json.loads(args.config.read_text()), args.confirmation_blocks, args.seed)
    else:
        result = assess(json.loads(args.registration.read_text()), json.loads(args.runs.read_text()))
    write_new(args.output, result)
    print(json.dumps({"output": str(args.output), "status": result.get("status", "REGISTERED_NOT_RUN")}))


if __name__ == "__main__":
    main()
