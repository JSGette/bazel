"""Twelve preregistered normalizer reuse cases; capability only, never M3 qualification.

Only preparation -> resident no-op, or preparation -> owned shutdown -> restart are supported.
Minimal outputs stay unread through the measured boundary. All publication work remains charged
to the full lifecycle; client completion is not a durable-publication or graph-persistence proof.
"""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import time
import types
import uuid

SCHEMA = "skywalker-normalizer-reuse-v1"
STATES = ("resident_noop", "restart_reuse")
ARMS = ("upstream", "candidate", "candidate_action_paging_zero")
MODES = ("minimal", "toplevel")
CASES = tuple(f"{state}-{arm}-{mode}" for state in STATES for arm in ARMS for mode in MODES)
SEED_BUNDLE_SHA = "5b8cd56c3ef5b3bc0f08d8d21122fc1017d9e43d889f01763cca556d9646c23c"
SOURCE_REVISION = "85ad968bca856fa3d4e07b4d8e11961dabe6866f"
SOURCE_TREE = "339baa003d7ec90ef6d09618b53eeb4aa6aa1b4d"
TIMEOUTS = {"build_seconds": 900, "shutdown_seconds": 60, "behavior_seconds": 30}
DEPENDENCIES = ("benchmark", "m3_normalizer", "m3_normalizer_warm", "workload_commands", "workload_cache")
FILES = tuple(name + ".py" for name in DEPENDENCIES) + (
    "m3_normalizer_reuse.py", "test_m3_normalizer_reuse.py", "m3-normalizer-reuse-v1-template.json")
UNQUALIFIED = ["durable-publication-only endpoint", "semantic graph persistence",
               "whole-closure identity coverage", "performance", "M3 completion"]
_HELPERS = None


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def loads(data):
    def unique(pairs):
        value = {}
        for key, item in pairs:
            require(key not in value, "duplicate registration field")
            value[key] = item
        return value
    return json.loads(data, object_pairs_hook=unique,
                      parse_constant=lambda value: (_ for _ in ()).throw(ValueError(value)))


def read(path):
    return loads(Path(path).read_bytes())


def dump(path, value):
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def helpers():
    """Load exact source, never a historical .pyc; don't monkeypatch existing helper functions."""
    global _HELPERS
    if _HELPERS is None:
        loaded, previous = {}, {name: sys.modules.get(name) for name in DEPENDENCIES}
        try:
            for name in DEPENDENCIES:
                path = Path(__file__).resolve().parent / (name + ".py")
                module = types.ModuleType(name)
                module.__file__ = str(path)
                sys.modules[name] = module
                exec(compile(path.read_bytes(), str(path), "exec"), module.__dict__)
                loaded[name] = module
        finally:
            for name, old in previous.items():
                if old is None:
                    sys.modules.pop(name, None)
                else:
                    sys.modules[name] = old
        _HELPERS = types.SimpleNamespace(**loaded)
    return _HELPERS


def verify_bundle(root, expected):
    root = Path(root)
    require(root.is_absolute() and root.resolve() == root, "noncanonical seed bundle")
    require(sha(root / "bundle-sha256.json") == expected, "seed bundle index changed")
    files = read(root / "bundle-sha256.json")["files"]
    for name, digest in files.items():
        path = root / name
        require(not Path(name).is_absolute() and ".." not in Path(name).parts
                and path.resolve().is_relative_to(root) and not path.is_symlink(), "unsafe seed member")
        require(sha(path) == digest, "seed member changed: " + name)
    actual = {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file()}
    require(actual == set(files) | {"bundle-sha256.json"}, "unregistered seed files")


def verify_runtime(manifest):
    require(set(manifest["runtime_files"]) == set(FILES), "runtime dependency closure differs")
    for name, expected in manifest["runtime_files"].items():
        require(sha(Path(__file__).resolve().parent / name) == expected, "runtime file changed: " + name)


def flags(arm):
    require(arm in ARMS, "unknown arm")
    if arm == "upstream":
        return []
    result = ["--experimental_skywalker", "--experimental_skywalker_trace",
              "--experimental_skywalker_target_window=1"]
    if arm == "candidate_action_paging_zero":
        result += ["--experimental_skywalker_page_action_values",
                   "--experimental_skywalker_action_payload_target_bytes=0"]
    return result


def split_case(case):
    require(case in CASES, "unregistered reuse case")
    return next((state, arm, mode) for state in STATES for arm in ARMS for mode in MODES
                if case == f"{state}-{arm}-{mode}")


def phase_command(base, root, arm, mode, phase, binary):
    require(phase in ("preparation", "measured", "late-retrieval"), "unknown phase")
    command = helpers().m3_normalizer_warm.phase_command(base, root, mode, phase)
    for field in ("argv", "shutdown_argv"):
        command[field][0] = binary
    at = command["argv"].index("--")
    command["argv"][at:at] = flags(arm)
    return command


def validate(manifest, case):
    require(manifest.get("schema") == SCHEMA and manifest.get("status") == "PREPARED_NOT_EXECUTED",
            "registration is not prepared reuse v1")
    require(manifest.get("cases") == list(CASES) and manifest.get("timeouts") == TIMEOUTS,
            "case matrix or fixed watchdogs changed")
    require(manifest.get("qualification") == "M3_HOLD" and manifest.get("performance_claim") is False
            and manifest.get("unqualified") == UNQUALIFIED, "qualification scope changed")
    verify_runtime(manifest)
    require(manifest.get("protocol") == read(Path(__file__).with_name(
        "m3-normalizer-reuse-v1-template.json"))["protocol"], "versioned protocol text changed")
    h = helpers()
    seed = manifest["seed_bundle"]
    require(seed["sha256"] == SEED_BUNDLE_SHA, "reuse v1 requires the verified immutable seed")
    frozen = Path(seed["path"])
    verify_bundle(frozen, seed["sha256"])
    proof = read(frozen / "provenance/seed-proof.json")
    require(proof["status"] == "PROVEN_SEED_NOT_A_WARM_COHORT_RESULT", "seed proof differs")
    original = read(frozen / "provenance/upstream-cold-prepared.json")
    base = original["commands"][0]
    require(base["source_revision"] == SOURCE_REVISION and base["git_tree"] == SOURCE_TREE,
            "normalizer source pin differs")
    candidate = manifest["candidate"]
    require(re.fullmatch(r"[0-9a-f]{40}", candidate["revision"]) is not None,
            "candidate needs an immutable source revision")
    require(sha(candidate["provenance"]["path"]) == candidate["provenance"]["sha256"],
            "candidate provenance changed")
    provenance = read(candidate["provenance"]["path"])
    require(all(provenance.get(key) == candidate[key] for key in ("revision", "binary", "binary_sha256")),
            "candidate binary is not the registered source build")
    for binary, digest in ((original["binary"], original["binary_sha256"]),
                           (candidate["binary"], candidate["binary_sha256"])):
        require(Path(binary).resolve() == Path(binary) and sha(binary) == digest, "binary pin changed")
    namespace = Path(manifest["namespace"])
    require(namespace.is_absolute() and namespace.resolve() == namespace and not namespace.is_symlink()
            and re.fullmatch(r"/home/[^/]+/skywalker-m3-normalizer-reuse-[^/]+/[^/]+", str(namespace)),
            "namespace must be an explicit canonical owned home-root namespace")
    root = namespace / case
    require(root.resolve() == root and not root.exists() and not root.is_symlink(), "case root already used")
    state, arm, mode = split_case(case)
    binary = original["binary"] if arm == "upstream" else candidate["binary"]
    digest = original["binary_sha256"] if arm == "upstream" else candidate["binary_sha256"]
    inventory = frozen / "provenance/seed-disk-cache.jsonl"
    baseline = proof["baseline"]
    require(Path(baseline["root"]).resolve() == Path(baseline["root"])
            and not root.is_relative_to(Path(baseline["root"]))
            and not Path(baseline["root"]).is_relative_to(namespace), "seed overlaps run namespace")
    h.m3_normalizer_warm.verify_cache(baseline["root"], inventory, baseline["inventory_sha256"], readonly=True)
    h.workload_commands.verify_snapshot({"snapshot": base["cwd"], "readonly": True,
        "inventory": base["inventory"], "inventory_sha256": base["inventory_sha256"]})
    commands = {phase: phase_command(base, root, arm, mode if phase != "late-retrieval" else "toplevel",
                                    phase, binary) for phase in ("preparation", "measured", "late-retrieval")}
    return {"root": root, "state": state, "arm": arm, "mode": mode, "commands": commands,
            "binary": binary, "binary_sha256": digest, "proof": proof, "inventory": inventory,
            "frozen": frozen, "baseline": baseline}


def integer(value):
    require(type(value) is int and value >= 0 or isinstance(value, str)
            and re.fullmatch(r"0|[1-9][0-9]*", value), "invalid nonnegative metric")
    return int(value)


def build_metrics(path):
    metrics, starts = [], []
    for event in helpers().m3_normalizer_warm.records(path):
        require(isinstance(event, dict), "malformed BEP event")
        if "buildMetrics" in event:
            metrics.append(event["buildMetrics"])
        if "started" in event:
            starts.append(event["started"])
    require(len(metrics) == len(starts) == 1, "expected one build metrics and invocation record")
    value, started = metrics[0], starts[0]
    cumulative = value["cumulativeMetrics"]
    for identity in (started["uuid"], cumulative["instanceId"]):
        require(str(uuid.UUID(identity)) == identity, "invalid invocation or daemon UUID")
    actions = {}
    for row in value.get("actionSummary", {}).get("actionData", []):
        name, count = row["mnemonic"], integer(row.get("actionsExecuted", 0))
        require(name not in actions, "duplicate action mnemonic metric")
        if count:
            actions[name] = count
    return {"invocation": started["uuid"], "instance_id": cumulative["instanceId"],
            "num_builds": integer(cumulative["numBuilds"]), "actions": actions,
            "raw_metrics": value}


def action_id(row):
    require(isinstance(row, dict) and type(row.get("exitCode", 0)) is int
            and row.get("exitCode", 0) == 0 and not row.get("status", ""), "failed/malformed spawn")
    listed = row.get("listedOutputs")
    require(isinstance(listed, list) and listed and len(set(listed)) == len(listed), "invalid spawn outputs")
    for path in listed:
        helpers().m3_normalizer_warm.safe_relative(path)
    require(isinstance(row.get("mnemonic"), str) and row["mnemonic"]
            and isinstance(row.get("targetLabel"), str) and row["targetLabel"], "missing spawn identity")
    return row["mnemonic"], row["targetLabel"], tuple(sorted(listed))


def seed_actions(path):
    result = {}
    for row in helpers().m3_normalizer_warm.records(path):
        identity = action_id(row)
        require(identity not in result and len(result) < 16, "seed action set differs")
        result[identity] = output_fingerprint(row)
    require(len(result) == 16, "expected the frozen 16-spawn normalizer seed")
    return result


def output_fingerprint(row):
    outputs = row.get("actualOutputs")
    require(isinstance(outputs, list) and outputs and len(outputs) <= 10000, "invalid actual outputs")
    paths = set()
    for output in outputs:
        require(isinstance(output, dict), "malformed actual output")
        path = output.get("path")
        helpers().m3_normalizer_warm.safe_relative(path)
        require(path not in paths, "duplicate actual output")
        paths.add(path)
        digest = output.get("digest", {})
        require(isinstance(digest, dict) and digest.get("hashFunctionName") in ("SHA-256", "SHA256")
                and re.fullmatch(r"[0-9a-f]{64}", digest.get("hash", "")), "invalid actual output digest")
        integer(digest.get("sizeBytes"))
    encoded = json.dumps(sorted(outputs, key=lambda output: output["path"]), sort_keys=True,
                         separators=(",", ":"), allow_nan=False).encode()
    return hashlib.sha256(encoded).hexdigest()


def reuse_actions(path, allowed, *, empty=False, complete=False):
    """No uncached spawn is allowed; a disk-cache result is not a physical producer."""
    seen = set()
    for row in helpers().m3_normalizer_warm.records(path):
        identity = action_id(row)
        require(not empty, "resident no-op or late retrieval re-entered spawn execution")
        require(identity in allowed and identity not in seen, "unregistered or duplicate cached action")
        require(row.get("cacheHit") is True and row.get("runner") == "disk cache hit",
                "reuse re-executed an action or used an unregistered cache")
        require(output_fingerprint(row) == allowed[identity], "cached action outputs differ from the proven seed")
        seen.add(identity)
    require(not complete or seen == set(allowed), "preparation did not establish the complete cached action set")
    return {"logged_spawns": len(seen), "disk_cache_hits": len(seen), "physical_spawns": 0,
            "uncached_GoLink": 0, "cached_GoLink": sum(item[0] == "GoLink" for item in seen)}


def server_identity(result, output_base):
    require(result["returncode"] == 0 and result.get("timed_out") is False, "native command failed")
    require(not result.get("accounting_errors"), "process identity/accounting errors")
    identities = set()
    for row in result["instance"]["servers"]:
        if row.get("status") != "validated":
            continue
        require(row.get("output_base") == str(output_base)
                and type(row.get("pid")) is int and row["pid"] > 0
                and type(row.get("start_ticks")) is int and row["start_ticks"] > 0
                and re.fullmatch(r"pid:\[[0-9]+\]", row.get("pid_namespace", "")), "invalid server identity")
        identities.add((row["pid_namespace"], row["pid"], row["start_ticks"]))
    require(len(identities) == 1, "expected one verified server for this invocation")
    return next(iter(identities))


def check_transition(state, prepared, measured, first, second):
    require(first["invocation"] != second["invocation"], "build invocation was reused")
    require(first["num_builds"] == 1, "preparation daemon was not fresh")
    if state == "resident_noop":
        require(prepared == measured and first["instance_id"] == second["instance_id"]
                and second["num_builds"] == 2, "resident no-op changed/restarted its daemon")
    else:
        require(state == "restart_reuse" and prepared != measured
                and first["instance_id"] != second["instance_id"] and second["num_builds"] == 1,
                "restart did not create a different daemon instance")


def paging_delta(state, first, second):
    if first is None or second is None:
        require(first is second, "paging telemetry changed within case")
        return None
    if state == "restart_reuse":
        return {"scope": "Fresh daemon counters; no subtraction across runtime generations"}
    names = ("serializations", "deserializations", "publications", "evictions", "failures",
             "synchronousColdReads", "cleanupFailures", "pressureEvictions")
    delta = {name: integer(second[name]) - integer(first[name]) for name in names}
    require(all(value >= 0 for value in delta.values()), "same-daemon cumulative paging counters decreased")
    return {"scope": "Cumulative operation deltas only; gauges/peaks stay separate", "delta": delta}


def daemon_boundary(root):
    return helpers().benchmark.process_sample(None, set(), str(root / "base"))["server"]


def stopped_identity(identity):
    """The recorded PID disappearing or being reused means the exact old process is gone."""
    path = Path("/proc") / str(identity[1]) / "stat"
    try:
        value = path.read_text()
        return int(value[value.rfind(")") + 2:].split()[19]) != identity[2]
    except FileNotFoundError:
        return True


def cache_identity(root):
    h = helpers()
    return {name: h.workload_cache.identity(root / name)
            for name in ("base", "user", "tmp", "repo-cache", "repo-contents", "disk-cache")}


def inspect_phase(root, phase, artifact, mode, arm, allowed, kind, seed_internal):
    h = helpers()
    # This helper seals lstat before hashing/behavior and authenticates reachable output metadata.
    observed = h.m3_normalizer_warm.inspect_phase(root, phase, artifact, mode,
                                                require_link=kind == "preparation")
    actions = reuse_actions(phase / "execution.json", allowed,
                           empty=kind in ("resident_noop", "late-retrieval"),
                           complete=kind == "preparation")
    metrics = build_metrics(phase / "bep.jsonl")
    permitted = {"BazelWorkspaceStatusAction": 1} if kind in ("resident_noop", "late-retrieval") else seed_internal
    for name, count in metrics["actions"].items():
        require(name in permitted and count <= permitted[name], "unexpected logical action execution: " + name)
    activation = h.m3_normalizer_warm.activation_evidence(phase, arm)
    return {"output": observed, "actions": actions, "metrics": metrics, "activation": activation}


class Costs:
    def __init__(self):
        self.start = time.monotonic_ns()
        self.spans = []

    def call(self, name, operation):
        start = time.monotonic_ns()
        try:
            return operation()
        finally:
            end = time.monotonic_ns()
            self.spans.append({"operation": name, "start_ns": start - self.start,
                               "end_ns": end - self.start, "seconds": (end - start) / 1e9})


def run(manifest, case, registration=None):
    costs = Costs()
    context = costs.call("admission_and_seed_verification", lambda: validate(manifest, case))
    h, root = helpers(), context["root"]
    require(sys.platform == "linux", "native reuse cases require Linux")
    ancestor = root.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    free = shutil.disk_usage(ancestor).free
    require(free >= 25 * 1024**3 + context["baseline"]["logical_bytes"],
            "less than seed-copy capacity plus25GiB free")
    foreign = h.benchmark.foreign_builds()
    require(foreign == [], "another Bazel server/build is present or inventory unavailable")
    root.mkdir(parents=True, exist_ok=False)
    dump(root / "admission.json", {"free_disk_bytes": free, "foreign_servers": foreign,
                                  "os_cache": "warm/uncontrolled", "performance_claim": False})
    for name in ("tmp", "repo-cache", "repo-contents"):
        (root / name).mkdir()
    command = context["commands"]["preparation"]
    env = {key: os.environ[key] for key in h.benchmark.SAFE_ENV if key in os.environ}
    env.update(command["environment"])
    dump(root / "manifest.json", {"registration": manifest, "registration_identity": registration,
                                  "case": case, "commands": context["commands"],
                                  "environment": env, "seed_cost": context["proof"]})
    source_before = costs.call("source_capture_before", lambda: h.benchmark.snapshot(command["cwd"]))
    dump(root / "sources-before.json", source_before)
    allowed = seed_actions(context["frozen"] / "provenance/seed/execution.json")
    seed_internal = build_metrics(context["frozen"] / "provenance/seed/bep.jsonl")["actions"]
    result = {"status": "FAILED_OR_INCOMPLETE", "case": case, "qualification": "M3_HOLD",
              "performance_claim": False, "unqualified": UNQUALIFIED, "phases": {}}
    last_identity = None

    def registration_unchanged():
        if registration is not None:
            require(sha(registration["path"]) == registration["sha256"], "registration changed during case")

    def execute(phase, selected=None):
        selected = selected or context["commands"][phase]
        directory = root / phase
        directory.mkdir()
        registration_unchanged()
        require(sha(context["binary"]) == context["binary_sha256"], "binary changed before command")
        native = costs.call(phase + "_native_including_startup_and_client_finalization",
            lambda: h.benchmark.execute(selected["argv"], selected["cwd"], env, directory,
                TIMEOUTS["build_seconds"], str(root / "base"), 0.5))
        dump(directory / "native-result.json", native)
        require((directory / "profile.json.gz").is_file()
                and (directory / "profile.json.gz").stat().st_size > 0, "missing native profile evidence")
        return native

    def shutdown(phase):
        directory = root / phase
        directory.mkdir()
        # Stop the already owned daemon with the captured command even if registration drifts.
        # The binary pin still prevents executing an untrusted replacement during cleanup.
        require(sha(context["binary"]) == context["binary_sha256"], "refused changed shutdown binary")
        native = costs.call(phase + "_including_retirement_and_publication_tail",
            lambda: h.benchmark.execute(command["shutdown_argv"], command["cwd"], env, directory,
                TIMEOUTS["shutdown_seconds"], str(root / "base"), 0.5))
        dump(directory / "native-result.json", native)
        boundary = daemon_boundary(root)
        gone = last_identity is None or stopped_identity(last_identity)
        dump(directory / "daemon-boundary.json", {"server": boundary, "old_identity_gone": gone})
        require(native["returncode"] == 0 and not native["timed_out"] and gone
                and (boundary is None or boundary.get("status") == "stale"), "owned daemon did not stop")
        return native

    try:
        clone = costs.call("seed_copy_and_verification", lambda: h.m3_normalizer_warm.clone_cache(
            context["baseline"]["root"], root / "disk-cache", context["inventory"],
            context["baseline"]["inventory_sha256"]))
        dump(root / "cache-clone.json", clone)
        prepared = execute("preparation")
        first_identity = last_identity = server_identity(prepared, root / "base")
        result["phases"]["preparation"] = costs.call("preparation_observation_and_oracles", lambda: inspect_phase(
            root, root / "preparation", context["proof"]["artifact"], context["mode"], context["arm"],
            allowed, "preparation", seed_internal))
        before_cache = cache_identity(root)
        dump(root / "cache-identities-after-preparation.json", before_cache)
        if context["state"] == "restart_reuse":
            shutdown("preparation-shutdown")
        else:
            boundary = daemon_boundary(root)
            require(boundary is not None and boundary.get("status") == "validated", "resident daemon disappeared")
        require(cache_identity(root) == before_cache, "a cache/output namespace was reset between builds")
        measured = execute("measured")
        last_identity = server_identity(measured, root / "base")
        result["phases"]["measured"] = costs.call("measured_observation_and_oracles", lambda: inspect_phase(
            root, root / "measured", context["proof"]["artifact"], context["mode"], context["arm"],
            allowed, context["state"], seed_internal))
        check_transition(context["state"], first_identity, last_identity,
                         result["phases"]["preparation"]["metrics"], result["phases"]["measured"]["metrics"])
        result["paging_delta"] = paging_delta(context["state"],
            result["phases"]["preparation"]["activation"]["action_payload_snapshot"],
            result["phases"]["measured"]["activation"]["action_payload_snapshot"])
        require(cache_identity(root) == before_cache, "cache/output namespace identity changed")
        dump(root / "daemon-transition.json", {"state": context["state"], "before": first_identity,
                                               "after": last_identity, "status": "PASS"})
        if context["mode"] == "minimal":
            late = execute("late-retrieval")
            require(server_identity(late, root / "base") == last_identity, "late retrieval changed daemon")
            result["phases"]["late-retrieval"] = costs.call("late_retrieval_observation_and_oracles", lambda: inspect_phase(
                root, root / "late-retrieval", context["proof"]["artifact"], "toplevel", context["arm"],
                allowed, "late-retrieval", seed_internal))
        result["behavior"] = costs.call("final_behavior", lambda: h.m3_normalizer_warm.run_behavior(
            root, context["proof"]["artifact"], env))
        expected = read(context["frozen"] / "provenance/seed/normalizer-behavior/result.json")
        require(result["behavior"]["output"] == expected["output"]
                and result["behavior"]["output_sha256"] == expected["output_sha256"], "behavior bytes differ from seed")
        result["checks_passed"] = True
    except Exception as error:
        result["error"] = type(error).__name__ + ": " + str(error)
    finally:
        try:
            result["shutdown"] = shutdown("final-shutdown")
            after = costs.call("source_capture_after", lambda: h.benchmark.snapshot(command["cwd"]))
            dump(root / "sources-after.json", after)
            require(after == source_before, "source snapshot changed")
            require(sha(context["binary"]) == context["binary_sha256"], "binary changed")
            registration_unchanged()
            costs.call("runtime_reverification", lambda: verify_runtime(manifest))
            costs.call("seed_reverification", lambda: h.m3_normalizer_warm.verify_cache(
                context["baseline"]["root"], context["inventory"], context["baseline"]["inventory_sha256"], readonly=True))
            costs.call("seed_bundle_reverification", lambda: verify_bundle(context["frozen"], SEED_BUNDLE_SHA))
            result["provenance_and_shutdown_passed"] = True
        except Exception as error:
            result["cleanup_or_provenance_error"] = type(error).__name__ + ": " + str(error)
        if result.get("checks_passed") and result.get("provenance_and_shutdown_passed"):
            result["status"] = "NORMALIZER_REUSE_CAPABILITY_PASS"
        result["costs"] = costs.spans
        result["lifecycle_seconds"] = (time.monotonic_ns() - costs.start) / 1e9
        result["cost_scope"] = ("Preparation, startup, evidence/oracle capture, measured invocation, late retrieval, behavior and"
            " shutdown are separate spans within this inclusive lifecycle. Background publication may overlap spans;"
            " no exclusive publication latency or complete CPU/heap attribution is inferred. Seed creation cost is retained in manifest.")
        dump(root / "result.json", result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--case", choices=CASES, required=True)
    parser.add_argument("--check", action="store_true", help="Verify registration only; execute no workload")
    args = parser.parse_args()
    data = args.manifest.read_bytes()
    require(hashlib.sha256(data).hexdigest() == args.sha256, "registration changed")
    manifest = loads(data)
    if args.check:
        context = validate(manifest, args.case)
        print(json.dumps({"status": "REGISTRATION_VALIDATED_NOT_RUN", "case": args.case,
                          "commands": context["commands"], "root": str(context["root"])}))
        return 0
    result = run(manifest, args.case, {"path": str(args.manifest.resolve()), "sha256": args.sha256})
    print(json.dumps({"status": result["status"], "case": args.case, "qualification": "M3_HOLD"}))
    return 0 if result["status"] == "NORMALIZER_REUSE_CAPABILITY_PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
