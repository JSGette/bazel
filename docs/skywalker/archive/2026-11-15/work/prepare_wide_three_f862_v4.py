"""Register the pinned Linux host-link correction; never execute preparation builds."""
import copy
import datetime
import hashlib
import json
from pathlib import Path
import shutil
import sys
import types

sys.dont_write_bytecode = True
WORK = Path(__file__).resolve().parent
V3_SHA = "bf977941ce6e49766ff1ce9c66904a78ce08e9dd4b85b799e0666cdd83a267d7"
BAZELRC_SHA = "652eee4e7be84685ca7a4ad8d82deb68a4e6b039dbfae1874f42bb623005801f"
OLD_NAMESPACE = "/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v3"
NEW_NAMESPACE = "/home/jgett/skywalker-m3-wide-20261114/f862b1ba-v4"
ARMS = ("upstream", "candidate", "candidate_action_paging_zero")
FAILED_TARGET = "@@rules_cc_autoconf+//autoconf/macros/AC_C_INLINE:inline_resolver"
FAILED_ACTION_SHA = "15b17004e5e39ab1ab761582eaa0559a2490b3d6432d643c014623cf793a8c9a"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def dump(path, value):
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def records(path):
    """Decode concatenated spawn records without reading the 447 MB log at once."""
    decoder, buffer, eof = json.JSONDecoder(), "", False
    with Path(path).open(encoding="utf-8") as stream:
        while True:
            buffer = buffer.lstrip()
            if not buffer and eof:
                return
            try:
                value, end = decoder.raw_decode(buffer)
            except json.JSONDecodeError:
                if eof:
                    raise ValueError("truncated or invalid execution evidence")
                chunk = stream.read(1024 * 1024)
                eof = not chunk
                buffer += chunk
                continue
            yield value
            buffer = buffer[end:]


def replace_once(text, old, new):
    require(text.count(old) == 1, "runner adaptation anchor changed: " + old)
    return text.replace(old, new, 1)


def main():
    require(sys.platform == "linux", "preparation requires Linux source/evidence paths")
    prior_output = WORK / "results/skywalker-m3-wide-three/f862b1ba-v3"
    prior = prior_output / "frozen"
    output = WORK / "results/skywalker-m3-wide-three/f862b1ba-v4"
    frozen = output / "frozen"
    require(not output.exists(), "v4 evidence directory must be unused")
    require(sha(prior / "bundle-sha256.json") == V3_SHA, "v3 bundle index differs from pinned bytes")
    bundle = read(prior / "bundle-sha256.json")
    for name, digest in bundle["files"].items():
        relative = Path(name)
        require(not relative.is_absolute() and ".." not in relative.parts, "unsafe v3 bundle path")
        path = prior / relative
        require(path.resolve().is_relative_to(prior.resolve()), "v3 bundle member escapes bundle")
        require(sha(path) == digest, "v3 frozen member changed: " + name)
    actual = {path.relative_to(prior).as_posix() for path in prior.rglob("*")
              if path.is_file() and path.name != "bundle-sha256.json"}
    require(actual == set(bundle["files"]), "v3 frozen bundle has unregistered or missing files")
    # Imports occur only after every frozen helper has been verified; mutable work scripts are unused.
    sys.path.insert(0, str(prior / "skywalker/scripts/skywalker"))
    import workload_commands
    import workload_smoke

    old_manifests = {arm: read(prior / (arm + "-prepared.json")) for arm in ARMS}
    command = old_manifests["upstream"]["commands"][0]
    workload_commands.verify_snapshot({"snapshot": command["cwd"], "readonly": True,
        "inventory": command["inventory"], "inventory_sha256": command["inventory_sha256"]})
    for manifest in old_manifests.values():
        require(sha(manifest["binary"]) == manifest["binary_sha256"], "registered executable changed")
        require(manifest["commands"][0]["cwd"] == command["cwd"], "v3 arms use different sources")
    source = Path(command["cwd"])
    bazelrc = source / ".bazelrc"
    require(sha(bazelrc) == BAZELRC_SHA, "pinned .bazelrc changed")
    rc_lines = bazelrc.read_text().splitlines()
    require(rc_lines[25].startswith("common --enable_platform_specific_config ")
            and rc_lines[76] == "common:linux --host_linkopt=-lstdc++ # to build `gawk`, hindered by https://github.com/f0rmiga/gcc-toolchain/issues/221",
            "pinned Linux host-link justification differs")
    evidence_files = ["manifest.json", "result.json", "console.log", "bep.jsonl", "execution.json",
                      "profile.json.gz", "process-samples.json", "sources-before.json", "sources-after.json",
                      "shutdown/result.json", "shutdown/console.log", "shutdown/process-samples.json"]
    failures, evidence_copies = {}, {}
    for arm in ("candidate", "upstream"):
        root = Path(OLD_NAMESPACE) / arm
        result = read(root / "result.json")
        wrapper_path = prior_output / (arm + "-registered-result.json")
        wrapper = read(wrapper_path)
        require(result["status"] == "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE"
                and result["returncode"] == 1 and result["timed_out"] is False
                and result["inputs_unchanged"] is True and result["binary_unchanged"] is True
                and result["shutdown_returncode"] == 0 and result["output_oracle"]["status"] == "NOT_RUN"
                and read(root / "shutdown/result.json")["returncode"] == 0,
                "v3 failed outcome/lifecycle differs: " + arm)
        require(wrapper["status"] == "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE"
                and wrapper["runner_returncode"] == 1
                and wrapper["workload_result_sha256"] == sha(root / "result.json"),
                "v3 wrapper does not bind failed workload result: " + arm)
        require(sha(root / "sources-before.json") == sha(root / "sources-after.json"),
                "v3 source inventories differ: " + arm)
        run_manifest = read(root / "manifest.json")
        require(run_manifest["prepared"] == old_manifests[arm], "v3 executed registration differs: " + arm)
        console = (root / "console.log").read_text(errors="replace")
        if arm == "candidate":
            require(FAILED_TARGET in console and "undefined reference" in console
                    and "CppLink" in console, "candidate link failure not present")
            diagnosis = "C++ exec-tool link lacks the pinned Linux --host_linkopt=-lstdc++ setting"
        else:
            require("TLS handshake timeout" in console and "go.etcd.io/bbolt@v1.5.0" in console
                    and "Analysis of target" in console, "upstream fetch failure not present")
            require((root / "execution.json").stat().st_size == 0, "upstream unexpectedly executed spawns")
            diagnosis = "Repository fetch TLS timeout before action execution; not a differential link outcome"
        inventory = {name: {"path": str(root / name), "bytes": (root / name).stat().st_size,
                            "sha256": sha(root / name)} for name in evidence_files}
        failures[arm] = {"status": result["status"], "returncode": 1, "timed_out": False,
            "wall_seconds": result["wall_seconds"], "shutdown_returncode": 0,
            "inputs_unchanged": True, "binary_unchanged": True, "behavior": "NOT_RUN",
            "diagnosis": diagnosis, "raw_evidence": inventory,
            "wrapper_sha256": sha(wrapper_path), "raw_preservation": "Original v3 evidence remains in place; no cache/output deletion or reuse"}
        for name in ("manifest.json", "result.json", "console.log", "bep.jsonl", "shutdown/result.json"):
            evidence_copies["v3-failures/" + arm + "/" + name] = root / name
        evidence_copies["v3-failures/" + arm + "/registered-result.json"] = wrapper_path
        evidence_copies["v3-failures/" + arm + "/resource-admission.json"] = prior_output / (arm + "-resource-admission.json")
    failed = [row for row in records(Path(OLD_NAMESPACE) / "candidate/execution.json")
              if row.get("exitCode", 0) != 0]
    require(len(failed) == 1 and failed[0]["mnemonic"] == "CppLink"
            and failed[0]["targetLabel"] == FAILED_TARGET
            and failed[0]["digest"]["hash"] == FAILED_ACTION_SHA
            and "-lstdc++" not in failed[0]["commandArgs"]
            and failed[0]["commandArgs"][0].endswith("/xbin/gcc"), "recorded failed C++ link differs")
    require(any(item["path"].endswith("/libstdc++.a") and item["digest"]["hash"] ==
                "8bedc509ca8fa0d3c8869b6790899f6e198e465f97de5de387695b2a401600c9"
                for item in failed[0]["inputs"]), "failed link did not declare the pinned C++ runtime")
    third = "candidate_action_paging_zero"
    require(not (Path(OLD_NAMESPACE) / third).exists()
            and not (prior_output / (third + "-resource-admission.json")).exists()
            and not (prior_output / (third + "-registered-result.json")).exists(),
            "third v3 arm has execution evidence and cannot be classified as not run")
    failures[third] = {"status": "NOT_RUN_AFTER_CONFIGURATION_DEFECT", "build_outcome": "NOT_RUN",
        "prepared_manifest_sha256": sha(prior / (third + "-prepared.json")),
        "decision": "Do not execute another arm with the known omitted pinned Linux host-link flag; register the correction equally for v4",
        "is_build_failure": False}
    correction = {"matched_added_flag": "--host_linkopt=-lstdc++", "source": str(bazelrc),
        "source_sha256": BAZELRC_SHA, "source_lines": {"26": rc_lines[25], "77": rc_lines[76]},
        "classification": "Strongly source-supported configuration omission; correction untested",
        "candidate_specific_regression_ruled_out": False,
        "reason": "v3 candidate omitted the source's Linux exec-link runtime flag; upstream stopped earlier on a repository TLS timeout",
        "source_or_toolchain_modified": False, "all_other_build_flags_unchanged": True}
    runner_source = prior / "run_verified_wide_f862_v3.py"
    runner = runner_source.read_text(encoding="utf-8")
    adaptations = [
        ('NAMESPACE = Path("' + OLD_NAMESPACE + '")', 'NAMESPACE = Path("' + NEW_NAMESPACE + '")'),
        ('ARMS = ("candidate", "upstream", "candidate_action_paging_zero")',
         'ARMS = ("upstream", "candidate", "candidate_action_paging_zero")'),
        ('bundle["files"]["run_verified_wide_f862_v3.py"]', 'bundle["files"]["run_verified_wide_f862_v4.py"]'),
        ('    require([arg for arg in argv if arg.startswith("--local_resources=")] == [',
         '    exact_option(argv, "host_linkopt", "-lstdc++")\n'
         '    require([arg for arg in argv if arg.startswith("--local_resources=")] == ['),
    ]
    for old, new in adaptations:
        runner = replace_once(runner, old, new)
    compile(runner, "run_verified_wide_f862_v4.py", "exec")
    admission = types.ModuleType("frozen_v4_admission")
    admission.__file__ = str(frozen / "run_verified_wide_f862_v4.py")
    exec(compile(runner, admission.__file__, "exec"), admission.__dict__)
    protocol = copy.deepcopy(read(prior / "protocol-registration-v3.json"))
    protocol.pop("changes_from_v2")
    protocol.update(protocol_version=4, arm_order=list(ARMS),
        prior_registration_sha256=sha(prior / "protocol-registration-v3.json"),
        prior_bundle_sha256=V3_SHA, configuration_correction=correction,
        prior_outcome="Candidate link failure; upstream repository TLS timeout; third arm not run after configuration omission was identified",
        changes_from_v3=["Add matched --host_linkopt=-lstdc++ from the pinned Linux configuration",
            "Fresh isolated v4 namespaces; no prior cache populations reused",
            "Run upstream, candidate, then candidate_action_paging_zero; binary/source/oracles/resources unchanged"])
    manifests = {}
    for arm in ARMS:
        original = old_manifests[arm]
        root = Path(NEW_NAMESPACE) / arm
        old_root = original["run_root"]
        def relocate(value):
            if isinstance(value, str):
                return value.replace(old_root, str(root))
            if isinstance(value, list):
                return [relocate(item) for item in value]
            if isinstance(value, dict):
                return {key: relocate(item) for key, item in value.items()}
            return value
        manifest = copy.deepcopy(original)
        command = relocate(original["commands"][0])
        at = command["argv"].index("--")
        command["argv"].insert(at, "--host_linkopt=-lstdc++")
        manifest.update(schema_version=4, commands=[command], run_root=str(root), capability_protocol=protocol,
            prior_prepared_manifest_sha256=sha(prior / (arm + "-prepared.json")), prior_bundle_sha256=V3_SHA,
            matched_configuration_flags=["--host_linkopt=-lstdc++"], configuration_correction=correction)
        manifest.pop("protocol_sha256")
        admission.validate_manifest(manifest, arm)
        require(workload_smoke.build_timeout(manifest) == 3600, "resource watchdog changed")
        manifests[arm] = manifest
    frozen.mkdir(parents=True, exist_ok=False)
    dump(frozen / "protocol-registration-v4.json", protocol)
    dump(frozen / "v3-outcomes-and-v4-decision.json", {"v3_bundle_sha256": V3_SHA, "arms": failures,
        "configuration_correction": correction, "qualification": "M3_HOLD", "performance_claim": False})
    dump(frozen / "v3-candidate-failed-action.json", failed[0])
    dump(frozen / "runner-adaptation.json", {"source": str(runner_source), "source_sha256": sha(runner_source),
        "replacements": [{"old": old, "new": new} for old, new in adaptations],
        "all_other_runner_bytes_unchanged": True})
    for arm, manifest in manifests.items():
        manifest["protocol_sha256"] = sha(frozen / "protocol-registration-v4.json")
        dump(frozen / (arm + "-prepared.json"), manifest)
    (frozen / "run_verified_wide_f862_v4.py").write_text(runner, encoding="utf-8")
    shutil.copyfile(__file__, frozen / "prepare_wide_three_f862_v4.py")
    for name in bundle["files"]:
        if name.startswith("skywalker/") or name.startswith("provenance/"):
            destination = frozen / name
        else:
            destination = frozen / "provenance/v3-frozen" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(prior / name, destination)
    evidence_copies["v3-frozen/v3-bundle-sha256.json"] = prior / "bundle-sha256.json"
    evidence_copies["pinned-datadog.bazelrc"] = bazelrc
    for name, path in evidence_copies.items():
        destination = frozen / "provenance" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, destination)
    hashes = {path.relative_to(frozen).as_posix(): sha(path)
              for path in sorted(frozen.rglob("*")) if path.is_file()}
    dump(frozen / "bundle-sha256.json", {"schema_version": 1, "files": hashes,
        "prepared_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "arm_order": list(ARMS), "qualification": "M3_HOLD", "performance_claim": False,
        "scope": "Preparation only; no builds, behavior execution, source changes, or toolchain changes",
        "prior_bundle_sha256": V3_SHA,
        "raw_v3_evidence": "Large raw records remain in original v3 roots, bound by hashes in v3-outcomes-and-v4-decision.json",
        "dynamic_evidence_location": "Sibling admission/result files and each registered /home v4 run root"})
    print(json.dumps({"prepared": list(ARMS), "frozen": str(frozen),
        "bundle_sha256": sha(frozen / "bundle-sha256.json"), "status": "PREPARED_NOT_EXECUTED",
        "qualification": "M3_HOLD"}), flush=True)


if __name__ == "__main__":
    main()
