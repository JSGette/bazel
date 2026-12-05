"""Freeze current-binary normalizer capability inputs using the original strict oracle."""
import copy
import datetime
import json
from pathlib import Path
import shutil
import sys
import types

sys.dont_write_bytecode = True
import run_verified_normalizer_f862_v3 as gate


def main():
    gate.require(sys.platform == "linux", "preparation requires Linux snapshot paths")
    work = Path(__file__).resolve().parent
    prior = work / "results/skywalker-m3-normalizer/frozen-harness-2ff10938-r2"
    output = work / "results/skywalker-m3-normalizer/f862b1ba-v3"
    frozen = output / "frozen"
    gate.require(not output.exists(), "normalizer v3 output must be unused")
    bundle = gate.verify_files(prior, gate.ORIGINAL_BUNDLE_SHA, legacy_bytecode=True)
    original_path = prior / "upstream-normalizer-prepared.json"
    gate.require(gate.sha(original_path) == gate.ORIGINAL_MANIFEST_SHA, "original registration differs")
    original = gate.read(original_path)
    # Execute verified source directly; -B alone would still read historical unregistered .pyc files.
    helpers = {}
    for name in ("benchmark", "workload_commands", "m3_normalizer"):
        module = types.ModuleType(name)
        module.__file__ = str(prior / "skywalker/scripts/skywalker" / (name + ".py"))
        sys.modules[name] = module
        exec(compile(Path(module.__file__).read_bytes(), module.__file__, "exec"), module.__dict__)
        helpers[name] = module
    m3_normalizer, workload_commands = helpers["m3_normalizer"], helpers["workload_commands"]
    command = original["commands"][0]
    workload_commands.verify_snapshot({"snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    gate.require(original["oracle_input"] == m3_normalizer.INPUT.decode()
                 and original["oracle_fields"] == m3_normalizer.EXPECTED
                 and m3_normalizer.LABEL == gate.LABEL, "original behavior oracle differs")
    candidate_path = work / "results/skywalker-paging/paging160-binary.json"
    candidate = gate.read(candidate_path)
    gate.require(candidate["revision"] == gate.REVISION and candidate["binary"] == gate.CANDIDATE
                 and candidate["binary_sha256"] == gate.CANDIDATE_SHA, "candidate provenance differs")
    for binary, digest in ((original["binary"], original["binary_sha256"]), (gate.CANDIDATE, gate.CANDIDATE_SHA)):
        gate.require(gate.sha(binary) == digest, "registered binary changed")
    protocol = {"protocol_version": 3, "status": "REGISTERED_BEFORE_WORKLOAD_EXECUTION",
        "arm_order": list(gate.ARMS), "prior_bundle_sha256": gate.ORIGINAL_BUNDLE_SHA,
        "source_pin": original["source_pin"], "candidate_revision": gate.REVISION,
        "excluded_original_bytecode": bundle["excluded_legacy_bytecode"],
        "configuration": "Original pure-Go normalizer configuration; only namespaces, candidate binary, and candidate flags change",
        "cache_state": "Fresh isolated repository/application/action namespaces; OS cache warm/uncontrolled",
        "resource_envelope": {"jobs": 1, "local_cpu": 1, "local_memory_mib": 1024,
            "jvm_heap_mib": 512, "active_processor_count": 1, "worker_max_instances": 1,
            "build_timeout_seconds": 900, "shutdown_timeout_seconds": 60, "behavior_timeout_seconds": 30,
            "minimum_free_disk_gib": 25, "enforcement_scope": "Scheduling/JVM flags only; no hard cgroup ceilings"},
        "behavior": original["required"], "activation": ["One contiguous traced window-one candidate request",
            "Exactly one admission and completion for the normalizer target",
            "Paging arm: one snapshot, positive hydration/eviction, zero payload target and failure counters; unsupported counts retained"],
        "not_proven": original["not_proven"] + ["All cache/edit/newcomer cohorts", "Minimal-output materialization bytes",
            "Cross-arm byte equality", "Full toolchain attestation"],
        "qualification": "M3_HOLD", "performance_claim": False}
    manifests = {}
    for arm in gate.ARMS:
        manifest = copy.deepcopy(original)
        manifest.update(schema_version=3, arm=arm, run_root=str(gate.NAMESPACE / arm),
            binary=original["binary"] if arm == "upstream" else gate.CANDIDATE,
            binary_sha256=original["binary_sha256"] if arm == "upstream" else gate.CANDIDATE_SHA,
            candidate_commit=None if arm == "upstream" else gate.REVISION,
            candidate_provenance_sha256=None if arm == "upstream" else gate.sha(candidate_path),
            commands=[gate.command_from_original(original, arm)], build_timeout_seconds=900,
            differences_from_upstream_control=gate.flags(arm), capability_protocol=protocol,
            prior_bundle_sha256=gate.ORIGINAL_BUNDLE_SHA, prior_manifest_sha256=gate.ORIGINAL_MANIFEST_SHA)
        gate.validate_manifest(manifest, original, arm)
        manifests[arm] = manifest
    provenance = {"original-upstream.json": original_path, "original-bundle-sha256.json": prior / "bundle-sha256.json",
                  "candidate-binary.json": candidate_path}
    for field in ("build_log", "commit_proof", "source_verification"):
        path = Path(candidate[field])
        gate.require(gate.sha(path) == candidate[field + "_sha256"], "candidate proof changed: " + field)
        provenance["candidate-" + field.replace("_", "-") + path.suffix] = path
    frozen.mkdir(parents=True, exist_ok=False)
    gate.dump(frozen / "protocol-registration-v3.json", protocol)
    for arm, manifest in manifests.items():
        manifest["protocol_sha256"] = gate.sha(frozen / "protocol-registration-v3.json")
        gate.dump(frozen / (arm + "-prepared.json"), manifest)
    for name in bundle["files"]:
        if name.startswith("skywalker/"):
            destination = frozen / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(prior / name, destination)
    for name in ("prepare_normalizer_f862_v3.py", "run_verified_normalizer_f862_v3.py"):
        shutil.copyfile(work / name, frozen / name)
    for name, path in provenance.items():
        destination = frozen / "provenance" / name
        destination.parent.mkdir(exist_ok=True)
        shutil.copyfile(path, destination)
    hashes = {p.relative_to(frozen).as_posix(): gate.sha(p) for p in sorted(frozen.rglob("*")) if p.is_file()}
    gate.dump(frozen / "bundle-sha256.json", {"files": hashes, "qualification": "M3_HOLD", "performance_claim": False,
        "prepared_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "arm_order": list(gate.ARMS),
        "scope": "Frozen original workload helpers/oracle and new admissions; no workload or behavior executed",
        "prior_bundle_sha256": gate.ORIGINAL_BUNDLE_SHA,
        "dynamic_evidence_location": "Sibling admission/result files and each registered /home run root"})
    print(json.dumps({"prepared": list(manifests), "frozen": str(frozen),
        "bundle_sha256": gate.sha(frozen / "bundle-sha256.json"), "qualification": "M3_HOLD"}), flush=True)


if __name__ == "__main__":
    main()
