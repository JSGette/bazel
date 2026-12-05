"""Six fresh-requester attachments to one donor-owned completed disk cache.

Capability only. A newcomer has no preparation invocation, no copied donor output base, and no
private action-cache copy. Opaque/native graph persistence and performance remain unqualified.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import time
import types

SCHEMA = "skywalker-normalizer-newcomer-v1"
ARMS = ("upstream", "candidate", "candidate_action_paging_zero")
MODES = ("minimal", "toplevel")
CASES = tuple(arm + "-" + mode for arm in ARMS for mode in MODES)
REUSE_BUNDLE_SHA = "bb105c6cbd14ee8a552d1cdc95d914a147108afe1904038cc987c8065e86cf57"
TIMEOUTS = {"build_seconds": 900, "shutdown_seconds": 60, "behavior_seconds": 30}
OLD_FILES = ("benchmark.py", "m3_normalizer.py", "m3_normalizer_warm.py", "workload_commands.py",
             "workload_cache.py", "m3_normalizer_reuse.py", "test_m3_normalizer_reuse.py",
             "m3-normalizer-reuse-v1-template.json")
FILES = OLD_FILES + ("m3_normalizer_newcomer.py", "test_m3_normalizer_newcomer.py",
                     "m3-normalizer-newcomer-v1-template.json")
UNQUALIFIED = ["durable-publication-only endpoint", "semantic graph persistence", "live producer sharing",
               "whole-closure identity coverage", "performance", "M3 completion"]
ROLE_DIRECTORIES = ("tmp", "repo-cache", "repo-contents")
_REUSE = None


def reuse():
    """Compose the exact source of the unchanged v1 helper, never patch its APIs or trust a pyc."""
    global _REUSE
    if _REUSE is None:
        path = Path(__file__).with_name("m3_normalizer_reuse.py")
        module = types.ModuleType("newcomer_reuse_v1")
        module.__file__ = str(path)
        exec(compile(path.read_bytes(), str(path), "exec"), module.__dict__)
        _REUSE = module
    return _REUSE


def helpers():
    return reuse().helpers()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    return reuse().sha(path)


def read(path):
    return reuse().read(path)


def dump(path, value):
    reuse().dump(path, value)


def split_case(case):
    require(case in CASES, "unregistered newcomer case")
    return next((arm, mode) for arm in ARMS for mode in MODES if case == arm + "-" + mode)


def canonical(path):
    path = Path(path)
    require(path.is_absolute() and path.resolve() == path and not path.is_symlink(),
            "noncanonical or symlink-owned path: " + str(path))
    return path


def replace_flag(argv, flag, old, new):
    prefix = "--" + flag + "="
    require("--" + flag not in argv and sum(arg.startswith(prefix) for arg in argv) == 1
            and prefix + str(old) in argv, "base command flag differs: " + flag)
    return [prefix + str(new) if arg.startswith(prefix) else arg for arg in argv]


def phase_command(base, root, arm, mode, phase, binary):
    require(phase in ("donor", "newcomer", "late-retrieval"), "unknown newcomer phase")
    root = Path(root)
    role = root / ("donor" if phase == "donor" else "newcomer")
    evidence = {"donor": "preparation", "newcomer": "measured", "late-retrieval": "late-retrieval"}[phase]
    command = reuse().phase_command(base, role, arm,
                                   "toplevel" if phase == "late-retrieval" else mode, evidence, binary)
    command["argv"] = replace_flag(command["argv"], "disk_cache", role / "disk-cache", root / "shared-disk-cache")
    require(command["argv"][-2:] == ["--", helpers().m3_normalizer.LABEL], "target selection differs")
    require(command["create_new_directories"] == [str(role / name) for name in (*ROLE_DIRECTORIES, "disk-cache")],
            "base owned directory declarations differ")
    command["create_new_directories"] = [str(role / name) for name in ROLE_DIRECTORIES]
    command["shared_disk_cache"] = str(root / "shared-disk-cache")
    return command


def verify_runtime(manifest):
    require(set(manifest["runtime_files"]) == set(FILES), "runtime dependency closure differs")
    frozen = manifest["reuse_bundle"]
    require(frozen["sha256"] == REUSE_BUNDLE_SHA, "reuse helper bundle pin differs")
    reuse().verify_bundle(frozen["path"], REUSE_BUNDLE_SHA)
    originals = read(Path(frozen["path"]) / "bundle-sha256.json")["files"]
    for name in FILES:
        expected = manifest["runtime_files"][name]
        require(re.fullmatch(r"[0-9a-f]{64}", expected) is not None, "invalid runtime digest")
        require(sha(Path(__file__).with_name(name)) == expected, "runtime file changed: " + name)
        if name in OLD_FILES:
            require(expected == originals[name], "frozen v1 helper changed: " + name)


def validate(manifest, case):
    require(manifest.get("schema") == SCHEMA and manifest.get("status") == "PREPARED_NOT_EXECUTED",
            "registration is not prepared newcomer v1")
    require(manifest.get("cases") == list(CASES) and manifest.get("timeouts") == TIMEOUTS,
            "case matrix or watchdog changed")
    require(manifest.get("qualification") == "M3_HOLD" and manifest.get("performance_claim") is False
            and manifest.get("unqualified") == UNQUALIFIED, "qualification scope changed")
    require(manifest.get("protocol") == read(Path(__file__).with_name(
        "m3-normalizer-newcomer-v1-template.json"))["protocol"], "versioned protocol changed")
    verify_runtime(manifest)
    r, h = reuse(), helpers()
    seed = manifest["seed_bundle"]
    require(seed["sha256"] == r.SEED_BUNDLE_SHA, "immutable warm seed pin differs")
    frozen = canonical(seed["path"])
    r.verify_bundle(frozen, r.SEED_BUNDLE_SHA)
    proof = read(frozen / "provenance/seed-proof.json")
    require(proof["status"] == "PROVEN_SEED_NOT_A_WARM_COHORT_RESULT", "seed proof differs")
    original = read(frozen / "provenance/upstream-cold-prepared.json")
    require(len(original["commands"]) == 1, "seed command count differs")
    base = original["commands"][0]
    require(base["source_revision"] == r.SOURCE_REVISION and base["git_tree"] == r.SOURCE_TREE,
            "normalizer immutable source pin differs")
    candidate = manifest["candidate"]
    require(re.fullmatch(r"[0-9a-f]{40}", candidate["revision"]) is not None,
            "candidate needs an immutable source revision")
    provenance = candidate["provenance"]
    require(sha(canonical(provenance["path"])) == provenance["sha256"], "candidate provenance changed")
    binary_proof = read(provenance["path"])
    require(all(binary_proof.get(key) == candidate[key] for key in ("revision", "binary", "binary_sha256")),
            "candidate is not the registered source build")
    for binary, digest in ((original["binary"], original["binary_sha256"]),
                           (candidate["binary"], candidate["binary_sha256"])):
        require(sha(canonical(binary)) == digest, "binary pin changed")
    namespace = canonical(manifest["namespace"])
    require(re.fullmatch(r"/home/[^/]+/skywalker-m3-normalizer-newcomer-[^/]+/[^/]+", str(namespace)),
            "namespace must be an explicit owned home-root newcomer namespace")
    arm, mode = split_case(case)
    root = canonical(namespace / case)
    require(not root.exists(), "case root already used")
    baseline = proof["baseline"]
    baseline_root = canonical(baseline["root"])
    require(not root.is_relative_to(baseline_root) and not baseline_root.is_relative_to(namespace),
            "seed overlaps run namespace")
    inventory = frozen / "provenance/seed-disk-cache.jsonl"
    h.m3_normalizer_warm.verify_cache(baseline_root, inventory, baseline["inventory_sha256"], readonly=True)
    h.workload_commands.verify_snapshot({"snapshot": base["cwd"], "readonly": True,
        "inventory": base["inventory"], "inventory_sha256": base["inventory_sha256"]})
    binary = original["binary"] if arm == "upstream" else candidate["binary"]
    digest = original["binary_sha256"] if arm == "upstream" else candidate["binary_sha256"]
    commands = {phase: phase_command(base, root, arm, mode, phase, binary)
                for phase in ("donor", "newcomer", "late-retrieval")}
    return {"root": root, "arm": arm, "mode": mode, "commands": commands,
            "binary": binary, "binary_sha256": digest, "frozen": frozen, "proof": proof,
            "baseline": baseline, "inventory": inventory}


def create_role(root):
    canonical(root)
    root.mkdir(exist_ok=False)
    for name in ROLE_DIRECTORIES:
        (root / name).mkdir()


def seal_cache(root, donor_identity):
    h = helpers()
    shared = canonical(root / "shared-disk-cache")
    identity = h.workload_cache.identity(shared)
    require(identity == donor_identity, "donor shared cache directory was replaced")
    inventory = root / "shared-cache-before-newcomer.jsonl"
    captured = h.m3_normalizer_warm.capture_cache(shared, inventory)
    require(h.workload_cache.identity(shared) == identity, "shared cache changed during sealing")
    seal = {"identity": identity, "inventory": str(inventory), **captured,
            "scope": "Exact donor cache directory and full logical-byte inventory; no cache copy at attachment"}
    dump(root / "shared-cache-seal.json", seal)
    return seal


def verify_seal(seal):
    h = helpers()
    shared = canonical(seal["identity"]["path"])
    require(h.workload_cache.identity(shared) == seal["identity"], "shared cache directory identity changed")
    h.m3_normalizer_warm.verify_cache(shared, seal["inventory"], seal["inventory_sha256"])
    require(h.workload_cache.identity(shared) == seal["identity"], "shared cache changed during verification")


def fresh_boundary(role, phase):
    """Immediately before a first build: no output base/user root, daemon, or priming evidence."""
    h = helpers()
    canonical(role)
    require(set(p.name for p in role.iterdir()) == set(ROLE_DIRECTORIES) | {phase.name},
            "fresh requester has unexpected files or prior build evidence")
    for name in (*ROLE_DIRECTORIES, phase.name):
        child = canonical(role / name)
        require(child.is_dir() and not any(child.iterdir()), "fresh requester directory is not empty: " + name)
    absent = {name: not (role / name).exists() and not (role / name).is_symlink() for name in ("base", "user", "disk-cache")}
    require(all(absent.values()), "requester output/user/private-cache namespace already exists")
    foreign = h.benchmark.foreign_builds()
    require(foreign == [], "a Bazel process exists before first requester invocation")
    server = reuse().daemon_boundary(role)
    require(server is None, "requester already has a daemon identity")
    # Linux /proc process start_ticks use the boot clock. One tick covers sampling quantization.
    ticks = os.sysconf("SC_CLK_TCK")
    minimum = max(0, time.clock_gettime_ns(time.CLOCK_BOOTTIME) * ticks // 10**9 - 1)
    return {"absent": absent, "foreign_servers": foreign, "server": server,
            "minimum_start_ticks": minimum, "clock_ticks_per_second": ticks,
            "no_preparation_invocation": True, "output_base": str(role / "base")}


def check_fresh_process(boundary, identity, metrics):
    require(identity[2] >= boundary["minimum_start_ticks"], "server predates the sealed first-build boundary")
    require(metrics["num_builds"] == 1, "fresh requester performed an earlier build")


def inspect_phase(role, phase, artifact, mode, arm, allowed, seed_internal, *, late=False):
    r, h = reuse(), helpers()
    observed = h.m3_normalizer_warm.inspect_phase(role, phase, artifact, mode, require_link=not late)
    actions = r.reuse_actions(phase / "execution.json", allowed, empty=late, complete=not late)
    metrics = r.build_metrics(phase / "bep.jsonl")
    permitted = {"BazelWorkspaceStatusAction": 1} if late else seed_internal
    for mnemonic, count in metrics["actions"].items():
        require(mnemonic in permitted and count <= permitted[mnemonic], "unexpected logical action: " + mnemonic)
    return {"output": observed, "actions": actions, "metrics": metrics,
            "activation": h.m3_normalizer_warm.activation_evidence(phase, arm)}


def check_attachment(donor_process, newcomer_process, donor_metrics, newcomer_metrics):
    reuse().check_transition("restart_reuse", donor_process, newcomer_process, donor_metrics, newcomer_metrics)


def check_retrieval(first_process, next_process, first_metrics, next_metrics):
    reuse().check_transition("resident_noop", first_process, next_process, first_metrics, next_metrics)


def bindings(allowed):
    return [{"mnemonic": key[0], "target": key[1], "outputs": list(key[2]), "fingerprint": value}
            for key, value in sorted(allowed.items())]


def run(manifest, case, registration=None):
    r, h = reuse(), helpers()
    costs = r.Costs()
    context = costs.call("admission_and_immutable_inputs", lambda: validate(manifest, case))
    require(sys.platform == "linux", "native newcomer cases require Linux")
    root = context["root"]
    ancestor = root.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    free = shutil.disk_usage(ancestor).free
    require(free >= 25 * 1024**3 + context["baseline"]["logical_bytes"], "less than seed-copy capacity plus25GiB free")
    foreign = h.benchmark.foreign_builds()
    require(foreign == [], "another Bazel process is present or inventory unavailable")
    root.mkdir(parents=True, exist_ok=False)
    dump(root / "admission.json", {"free_disk_bytes": free, "foreign_servers": foreign,
        "os_cache": "warm/uncontrolled", "performance_claim": False})
    roles = {name: root / name for name in ("donor", "newcomer")}
    environments = {}
    for name in roles:
        env = {key: os.environ[key] for key in h.benchmark.SAFE_ENV if key in os.environ}
        env.update(context["commands"][name]["environment"])
        environments[name] = env
    dump(root / "manifest.json", {"registration": manifest, "registration_identity": registration,
        "case": case, "commands": context["commands"], "environments": environments,
        "seed_cost": context["proof"], "shared_cache": str(root / "shared-disk-cache")})
    result = {"status": "FAILED_OR_INCOMPLETE", "case": case, "qualification": "M3_HOLD",
              "performance_claim": False, "unqualified": UNQUALIFIED, "phases": {}, "shutdown": {}}
    launched, stopped, identities = set(), set(), {}
    source_before = None
    seal = None

    def recheck():
        if registration is not None:
            require(sha(registration["path"]) == registration["sha256"], "registration changed during case")
        require(sha(context["binary"]) == context["binary_sha256"], "binary changed before invocation")

    def execute(name, phase_name, *, first=False):
        role = "donor" if name == "donor" else "newcomer"
        directory = roles[role] / phase_name
        directory.mkdir(exist_ok=False)
        command = context["commands"][name]
        recheck()
        if seal is not None:
            costs.call(name + "_verify_shared_cache_before", lambda: verify_seal(seal))
        boundary = None
        if first:
            boundary = costs.call(name + "_first_build_boundary", lambda: fresh_boundary(roles[role], directory))
            dump(root / (name + "-before-invoke.json"), boundary)
        # No native process or output read occurs between the boundary and this first invocation.
        launched.add(role)
        native = costs.call(name + "_native_including_startup_and_client_finalization",
            lambda: h.benchmark.execute(command["argv"], command["cwd"], environments[role], directory,
                TIMEOUTS["build_seconds"], str(roles[role] / "base"), 0.5))
        dump(directory / "native-result.json", native)
        require((directory / "profile.json.gz").is_file() and (directory / "profile.json.gz").stat().st_size > 0,
                "missing native profile evidence")
        identity = r.server_identity(native, roles[role] / "base")
        identities[role] = identity
        return identity, boundary

    def shutdown(role, phase):
        directory = roles[role] / phase
        directory.mkdir(exist_ok=False)
        command = context["commands"][role]
        # Cleanup uses the exact admitted binary/argv even if registration subsequently changes.
        require(sha(context["binary"]) == context["binary_sha256"], "refused changed shutdown binary")
        native = costs.call(role + "_" + phase + "_including_retirement_and_publication_tail",
            lambda: h.benchmark.execute(command["shutdown_argv"], command["cwd"], environments[role], directory,
                TIMEOUTS["shutdown_seconds"], str(roles[role] / "base"), 0.5))
        dump(directory / "native-result.json", native)
        boundary = r.daemon_boundary(roles[role])
        gone = role not in identities or r.stopped_identity(identities[role])
        dump(directory / "daemon-boundary.json", {"server": boundary, "old_identity_gone": gone})
        require(native["returncode"] == 0 and not native["timed_out"] and gone
                and not native.get("accounting_errors") and (boundary is None or boundary.get("status") == "stale"),
                "owned " + role + " daemon did not stop")
        stopped.add(role)
        return native

    try:
        source_before = costs.call("source_capture_before", lambda: h.benchmark.snapshot(context["commands"]["donor"]["cwd"]))
        dump(root / "sources-before.json", source_before)
        allowed = r.seed_actions(context["frozen"] / "provenance/seed/execution.json")
        seed_internal = r.build_metrics(context["frozen"] / "provenance/seed/bep.jsonl")["actions"]
        clone = costs.call("seed_copy_and_verification", lambda: h.m3_normalizer_warm.clone_cache(
            context["baseline"]["root"], root / "shared-disk-cache", context["inventory"],
            context["baseline"]["inventory_sha256"]))
        dump(root / "cache-clone.json", clone)
        donor_cache_identity = h.workload_cache.identity(root / "shared-disk-cache")
        dump(root / "shared-cache-before-donor.json", donor_cache_identity)
        costs.call("donor_empty_directory_setup", lambda: create_role(roles["donor"]))
        donor_process, donor_boundary = execute("donor", "preparation", first=True)
        donor = costs.call("donor_observation_and_oracles", lambda: inspect_phase(
            roles["donor"], roles["donor"] / "preparation", context["proof"]["artifact"],
            context["mode"], context["arm"], allowed, seed_internal))
        result["phases"]["donor"] = donor
        check_fresh_process(donor_boundary, donor_process, donor["metrics"])
        donor_allowed = r.seed_actions(roles["donor"] / "preparation/execution.json")
        require(donor_allowed == allowed, "donor action bindings differ from immutable seed")
        dump(root / "donor-action-bindings.json", bindings(donor_allowed))
        result["shutdown"]["donor"] = shutdown("donor", "shutdown")
        costs.call("donor_shared_cache_seed_reverification", lambda: h.m3_normalizer_warm.verify_cache(
            root / "shared-disk-cache", context["inventory"], context["baseline"]["inventory_sha256"]))
        seal = costs.call("seal_shared_cache_after_donor_shutdown", lambda: seal_cache(root, donor_cache_identity))
        require(not roles["newcomer"].exists() and not roles["newcomer"].is_symlink(),
                "newcomer was primed before attachment")
        costs.call("newcomer_empty_directory_setup", lambda: create_role(roles["newcomer"]))
        newcomer_process, newcomer_boundary = execute("newcomer", "measured", first=True)
        newcomer = costs.call("newcomer_observation_and_oracles", lambda: inspect_phase(
            roles["newcomer"], roles["newcomer"] / "measured", context["proof"]["artifact"],
            context["mode"], context["arm"], donor_allowed, seed_internal))
        result["phases"]["newcomer"] = newcomer
        check_fresh_process(newcomer_boundary, newcomer_process, newcomer["metrics"])
        check_attachment(donor_process, newcomer_process, donor["metrics"], newcomer["metrics"])
        costs.call("newcomer_verify_shared_cache_after", lambda: verify_seal(seal))
        attachment = {"status": "PASS", "donor_process": donor_process, "newcomer_process": newcomer_process,
            "donor_output_base": str(roles["donor"] / "base"), "newcomer_output_base": str(roles["newcomer"] / "base"),
            "shared_cache": seal, "donor_bindings_sha256": sha(root / "donor-action-bindings.json"),
            "newcomer_boundary_sha256": sha(root / "newcomer-before-invoke.json"),
            "newcomer_preparation_invocations": 0, "scope": "Completed disk-action-cache attachment only"}
        dump(root / "attachment.json", attachment)
        result["attachment"] = attachment
        if context["mode"] == "minimal":
            late_process, _ = execute("late-retrieval", "late-retrieval")
            late = costs.call("late_retrieval_observation_and_oracles", lambda: inspect_phase(
                roles["newcomer"], roles["newcomer"] / "late-retrieval", context["proof"]["artifact"],
                "toplevel", context["arm"], donor_allowed, seed_internal, late=True))
            result["phases"]["late-retrieval"] = late
            check_retrieval(newcomer_process, late_process, newcomer["metrics"], late["metrics"])
            costs.call("late_retrieval_verify_shared_cache_after", lambda: verify_seal(seal))
        recheck()
        result["behavior"] = costs.call("newcomer_final_behavior", lambda: h.m3_normalizer_warm.run_behavior(
            roles["newcomer"], context["proof"]["artifact"], environments["newcomer"]))
        expected = read(context["frozen"] / "provenance/seed/normalizer-behavior/result.json")
        require(result["behavior"]["status"] == "PASS" and result["behavior"]["output"] == expected["output"]
                and result["behavior"]["output_sha256"] == expected["output_sha256"], "behavior bytes differ from seed")
        result["checks_passed"] = True
    except Exception as error:
        result["error"] = type(error).__name__ + ": " + str(error)
    finally:
        errors = []
        for role in ("newcomer", "donor"):
            if role in launched and role not in stopped:
                try:
                    result["shutdown"][role] = shutdown(role, "final-shutdown")
                except Exception as error:
                    errors.append(role + " cleanup: " + type(error).__name__ + ": " + str(error))
        try:
            after = costs.call("source_capture_after", lambda: h.benchmark.snapshot(context["commands"]["donor"]["cwd"]))
            dump(root / "sources-after.json", after)
            require(source_before is not None and after == source_before, "source snapshot changed or was not captured")
            recheck()
            costs.call("runtime_reverification", lambda: verify_runtime(manifest))
            costs.call("seed_reverification", lambda: h.m3_normalizer_warm.verify_cache(
                context["baseline"]["root"], context["inventory"], context["baseline"]["inventory_sha256"], readonly=True))
            costs.call("seed_bundle_reverification", lambda: r.verify_bundle(context["frozen"], r.SEED_BUNDLE_SHA))
            if seal is not None:
                costs.call("final_shared_cache_verification", lambda: verify_seal(seal))
            require(h.benchmark.foreign_builds() == [], "Bazel process remains after cohort shutdown")
        except Exception as error:
            errors.append("provenance: " + type(error).__name__ + ": " + str(error))
        result["cleanup_or_provenance_errors"] = errors
        result["provenance_and_shutdown_passed"] = not errors and launched == stopped
        if result.get("checks_passed") and result["provenance_and_shutdown_passed"]:
            result["status"] = "NORMALIZER_NEWCOMER_CAPABILITY_PASS"
        result["costs"] = costs.spans
        result["lifecycle_seconds"] = (time.monotonic_ns() - costs.start) / 1e9
        result["cost_scope"] = ("Seed verification/copy, donor, shutdown, shared-cache sealing/attachment, newcomer first build,"
            " evidence, late retrieval, behavior and retirement remain separately charged within this lifecycle."
            " Publication can overlap spans; no exclusive durable endpoint or complete CPU/heap attribution is inferred.")
        dump(root / "result.json", result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--case", required=True, choices=CASES)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    data = args.manifest.read_bytes()
    require(hashlib.sha256(data).hexdigest() == args.sha256, "registration changed")
    manifest = reuse().loads(data)
    if args.check:
        context = validate(manifest, args.case)
        print(json.dumps({"status": "REGISTRATION_VALIDATED_NOT_RUN", "case": args.case,
                          "root": str(context["root"]), "commands": context["commands"]}))
        return 0
    result = run(manifest, args.case, {"path": str(args.manifest.resolve()), "sha256": args.sha256})
    print(json.dumps({"status": result["status"], "case": args.case, "qualification": "M3_HOLD"}))
    return 0 if result["status"] == "NORMALIZER_NEWCOMER_CAPABILITY_PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
