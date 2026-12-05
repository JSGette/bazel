"""Independently bind and replay a frozen v3 survey capture; never run workloads.

The historical diagnostic verifier is unchanged. This version retains its provenance
checks and adds exact frozen command/mode, raw activation, output and census replay.
"""
import argparse
import builtins
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import stat
import sys
import time
import types

HISTORICAL_VERIFIER_SHA = "a91de15de52900430a5b6368689d1ae9f4c5624797f3901198e23d45cd3f60fb"
SURVEY_PASS = "EXACT_OUTPUTS_AND_COMPLETE_SCOPED_RUNFILES_CENSUS_PASS"
ARM = "candidate_action_paging_zero"
MAX_JSON_BYTES = 32 * 1024**2
MAX_CONSOLE_BYTES = 32 * 1024**2
HELPERS = {
    "runner_sha256": "workload_smoke.py",
    "normalizer_oracle_sha256": "m3_normalizer.py",
    "wide_three_oracle_sha256": "m3_wide_three.py",
    "benchmark_sha256": "benchmark.py",
    "snapshot_verifier_sha256": "workload_commands.py",
    "cache_verifier_sha256": "workload_cache.py",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    """Streaming hashing, including multi-GiB execution logs; reject changes while reading."""
    path = Path(path)
    before = path.stat()
    require(stat.S_ISREG(before.st_mode), "not a regular file: " + str(path))
    with path.open("rb") as stream:
        opened = os.fstat(stream.fileno())
        require((opened.st_dev, opened.st_ino) == (before.st_dev, before.st_ino),
                "file replaced before open: " + str(path))
        value = hashlib.file_digest(stream, "sha256").hexdigest()
    after = path.stat()
    fields = lambda info: (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns)
    require(fields(before) == fields(after), "file changed while hashing: " + str(path))
    return value


def read(path):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "duplicate JSON field: " + key)
            result[key] = value
        return result
    with Path(path).open("rb") as stream:
        data = stream.read(MAX_JSON_BYTES + 1)
    require(len(data) <= MAX_JSON_BYTES, "metadata exceeds JSON cap: " + str(path))
    return json.loads(data, object_pairs_hook=unique)


def member(root, name):
    relative = PurePosixPath(name)
    require(isinstance(name, str) and name and "\\" not in name and ":" not in name
            and not relative.is_absolute() and ".." not in relative.parts
            and relative.as_posix() == name and name != ".", "unsafe member path")
    path = root.joinpath(*relative.parts)
    require(not path.is_symlink() and path.resolve(strict=True).is_relative_to(root),
            "member escapes or aliases capture: " + name)
    return path


def no_live_owner(root):
    marker = str(root / "base").encode()
    active = []
    for process in Path("/proc").iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / "cmdline").read_bytes().split(b"\0")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if any(arg == b"--output_base=" + marker
               or (arg == b"--output_base" and index + 1 < len(argv) and argv[index + 1] == marker)
               for index, arg in enumerate(argv)):
            active.append(process.name)
    require(not active, "owned output-base process remains alive: " + str(active))
    return active


def frozen_modules(frozen, members):
    """Load pinned Python source only, never adjacent bytecode or ambient helper modules."""
    paths = {name: name + ".py" for name in (
        "parse_action_payload_diagnostics_v2", "parse_runfiles_shape_survey_v3",
        "prepare_wide_diagnostics_v1", "capture_wide_diagnostics_v1", "run_verified_wide_f862_v5")}
    paths.update({name: "skywalker/scripts/skywalker/" + name + ".py"
                  for name in ("benchmark", "m3_wide_three")})
    loaded = {}

    def load(name):
        if name in loaded:
            return loaded[name]
        relative = paths[name]
        path = member(frozen, relative)
        source = path.read_bytes()
        require(hashlib.sha256(source).hexdigest() == members[relative],
                "frozen Python source changed: " + relative)
        module = types.ModuleType(name)
        module.__file__ = str(path)
        namespace = dict(vars(builtins))

        def local_import(import_name, globals=None, locals=None, fromlist=(), level=0):
            return load(import_name) if not level and import_name in paths else builtins.__import__(
                import_name, globals, locals, fromlist, level)

        namespace["__import__"] = local_import
        module.__dict__["__builtins__"] = namespace
        loaded[name] = module
        exec(compile(source, str(path), "exec"), module.__dict__)
        return module

    return {name: load(name) for name in paths}


def records(path, cap=MAX_JSON_BYTES):
    """Streaming concatenated JSON; retain one capped record and one 64 KiB chunk."""
    decoder, pending, eof = json.JSONDecoder(), "", False
    with Path(path).open(encoding="utf-8") as stream:
        while True:
            pending = pending.lstrip()
            if not pending and eof:
                return
            try:
                row, end = decoder.raw_decode(pending)
            except json.JSONDecodeError:
                require(not eof, "malformed or incomplete execution record")
                require(len(pending) <= cap, "execution record exceeds supplementary replay cap")
                chunk = stream.read(65536)
                eof = not chunk
                pending += chunk
                continue
            require(end <= cap, "execution record exceeds supplementary replay cap")
            yield row
            pending = pending[end:]


def replay_producers(path, producers, executables):
    """Same finite GoLink/compile oracle as sealed v5, without retaining all spawns."""
    counts = dict.fromkeys(producers, 0)
    logged = compiles = 0
    for row in records(path):
        require(isinstance(row, dict) and row.get("exitCode", 0) == 0
                and not row.get("status", "") and isinstance(row.get("runner", ""), str),
                "failed or malformed logged spawn")
        logged += 1
        compiles += (row.get("mnemonic") == "GoCompilePkg" and bool(row.get("runner"))
                     and "cache hit" not in row["runner"] and row.get("cacheHit", False) is False)
        for label, producer in producers.items():
            output = producer["output"]
            if output not in row.get("listedOutputs", []):
                continue
            counts[label] += 1
            require(counts[label] == 1 and row.get("mnemonic") == "GoLink"
                    and row.get("targetLabel") == label and row.get("runner")
                    and "cache hit" not in row["runner"] and row.get("cacheHit", False) is False,
                    "expected one uncached target-owned GoLink")
            actual = [item for item in row.get("actualOutputs", []) if item.get("path") == output]
            require(len(actual) == 1 and actual[0].get("digest") == producer["output_digest"],
                    "raw producer digest differs from registered output")
            value = actual[0]["digest"]
            require(value.get("hashFunctionName") in ("SHA-256", "SHA256")
                    and value.get("hash") == executables[label]["sha256"]
                    and int(value.get("sizeBytes", -1)) == executables[label]["bytes"],
                    "raw producer differs from captured executable")
    require(compiles > 0 and all(count == 1 for count in counts.values()),
            "missing physical compile or exact executable producer")
    return {"targets": producers, "uncached_compile_spawns": compiles, "logged_spawns": logged}


def replay_raw(frozen, members, registration, prepared, capture, root, assessment, registered, result):
    modules = frozen_modules(frozen, members)
    wrapper = modules["capture_wide_diagnostics_v1"]
    preparer = modules["prepare_wide_diagnostics_v1"]
    prior_index_path = frozen / "provenance/v5-bundle-sha256.json"
    require(digest(prior_index_path) == prepared["prior_bundle_sha256"]
            == registration["prior_bundle_sha256"] == preparer.BUNDLE_SHA,
            "historical command bundle provenance differs")
    prior_index = read(prior_index_path)["files"]
    prior_prepared = frozen / "provenance/v5-prepared.json"
    require(digest(prior_prepared) == prepared["prior_prepared_manifest_sha256"]
            == prior_index[ARM + "-prepared.json"], "historical command preimage differs")
    require(digest(frozen / "provenance/v5-runner.py") == prior_index["run_verified_wide_f862_v5.py"],
            "historical admission source differs")
    protocol = read(frozen / "protocol-registration.json")
    equality_path = frozen / "provenance/v5-output-equality.json"
    require(digest(equality_path) == registration["prior_equality_sha256"]
            == protocol["prior_equality_sha256"] == preparer.EQUALITY_SHA,
            "historical upstream equality seal differs")
    equality = read(equality_path)
    require(equality["status"] == "THREE_ARM_EXACT_OUTPUTS_PASS" and equality["all_equal"] is True
            and digest(frozen / "provenance/v5-upstream-assessment.json")
                == equality["arms"]["upstream"]["assessment_sha256"]
            and digest(frozen / "provenance/v5-upstream-capture.json")
                == equality["arms"]["upstream"]["capture_sha256"],
            "historical upstream evidence differs from equality seal")
    require(wrapper.validate_mode(registration, protocol, prepared,
                read(prior_prepared)) is True, "survey mode is required")
    require(registration.get("runfiles_shape_survey") is True
            and protocol["protocol_version"] == "wide-diagnostics-survey-v3", "wrong survey protocol")
    for field in ("whole_object_closure", "paging_coverage", "heap_qualification", "performance_claim"):
        require(assessment.get(field) is False, "unsupported census qualification: " + field)
    runner = modules["run_verified_wide_f862_v5"]
    console = capture / "run/console.log"
    require(console.stat().st_size <= MAX_CONSOLE_BYTES, "console exceeds supplementary replay cap")
    activation = runner.activation_evidence(capture / "run", ARM)
    require(activation == registered["activation"], "raw activation differs from registered evidence")
    evidence = wrapper.diagnostic_evidence(console.read_text(encoding="utf-8"),
                                          activation["parsed_action_payload_snapshot"], True)
    wrapper.require_complete_survey(evidence)
    require(all(assessment.get(name) == value for name, value in evidence.items()),
            "raw diagnostic/census replay differs from assessment")
    wide = modules["m3_wide_three"]
    selected = wide.select_executables(root)
    expected = result["output_oracle"]["targets"]
    require(set(selected) == set(expected), "raw BEP output labels differ")
    for label, binary in selected.items():
        row = expected[label]
        require(str(binary) == row["argv"][0], "raw BEP selected a different executable")
        probe = capture / "run/wide-three-behavior" / binary.name
        require(wide.validate_version(label, row["returncode"], (probe / "stdout").read_bytes(),
                                      (probe / "stderr").read_bytes()) == row["parsed_version"],
                "raw version behavior differs")
        require(row["environment"] == wide.behavior_environment(root / "wide-three-behavior" / binary.name / "sandbox")
                and row["cwd"] == str(root / "wide-three-behavior" / binary.name / "sandbox/cwd"),
                "version behavior sandbox differs")
        require(read(probe / "sandbox-before.json") == read(probe / "sandbox-after.json"),
                "behavior sandbox changed")
    producer = replay_producers(capture / "run/execution.json", result["output_oracle"]["producer"]["targets"],
                               assessment["executables"])
    require(producer == result["output_oracle"]["producer"], "raw producer totals differ")
    return {"activation": activation, **evidence, "producer": producer,
            "frozen_replay_sources": {name: members[name] for name in members if name in (
                "parse_runfiles_shape_survey_v3.py", "parse_action_payload_diagnostics_v2.py",
                "prepare_wide_diagnostics_v1.py", "capture_wide_diagnostics_v1.py",
                "run_verified_wide_f862_v5.py", "skywalker/scripts/skywalker/m3_wide_three.py",
                "skywalker/scripts/skywalker/benchmark.py")}}


def assess(evidence, expected_bundle_sha):
    started = time.monotonic_ns()
    evidence = Path(evidence)
    require(evidence.is_absolute() and evidence.resolve(strict=True) == evidence,
            "evidence path must be absolute and canonical")
    frozen, capture = evidence / "frozen", evidence / (ARM + "-capture")
    require(frozen.resolve(strict=True) == frozen and capture.resolve(strict=True) == capture,
            "noncanonical frozen/capture directory")
    bundle_index = frozen / "bundle-sha256.json"
    require(digest(bundle_index) == expected_bundle_sha, "unexpected frozen bundle")
    members = read(bundle_index)["files"]
    for name, expected in members.items():
        require(digest(member(frozen, name)) == expected, "frozen member changed: " + name)
    actual = {path.relative_to(frozen).as_posix() for path in frozen.rglob("*") if path.is_file()}
    require(actual == set(members) | {"bundle-sha256.json"}, "frozen membership differs")
    registration = read(frozen / "registration.json")
    prepared_path = frozen / (ARM + "-prepared.json")
    prepared = read(prepared_path)
    require(registration["arm"] == prepared["arm"] == ARM
            and registration["status"] == prepared["status"] == "PREPARED_NOT_EXECUTED"
            and len(prepared["commands"]) == 1, "registration arm/status differs")
    command = prepared["commands"][0]
    root = Path(registration["namespace"]) / ARM
    require(root.is_absolute() and root.resolve(strict=True) == root
            and prepared["run_root"] == str(root), "run root differs from registration")
    require(prepared["qualification"] == registration["qualification"] == "M3_HOLD"
            and prepared["performance_claim"] is False and registration["performance_claim"] is False,
            "registration scope changed")
    require(prepared["capability_protocol"] == read(frozen / "protocol-registration.json")
            and prepared["protocol_sha256"] == digest(frozen / "protocol-registration.json")
            and prepared["contract_sha256"] == digest(frozen / "skywalker/docs/skywalker/benchmark-contract.json"),
            "protocol/contract binding changed")
    active = no_live_owner(root)

    capture_path, assessment_path = capture / "capture.json", capture / "assessment.json"
    capture_digest, assessment_digest = digest(capture_path), digest(assessment_path)
    captured, assessment = read(capture_path), read(assessment_path)
    require(captured["script_sha256"] == members["capture_wide_diagnostics_v1.py"]
            and captured["assessment_sha256"] == digest(assessment_path), "capture assessment/script binding changed")
    declared = captured["files"]
    observed = {path.relative_to(capture).as_posix() for path in capture.rglob("*") if path.is_file()}
    require(observed == set(declared) | {"capture.json", "assessment.json"}, "capture membership differs")
    captured_digests = {}
    for name, row in declared.items():
        path = member(capture, name)
        require(path.stat().st_size == row["bytes"] and digest(path) == row["sha256"],
                "captured bytes changed: " + name)
        captured_digests[name] = row["sha256"]

    run = read(capture / "run/manifest.json")
    result = read(capture / "run/result.json")
    shutdown = read(capture / "run/shutdown/result.json")
    registered_name, admission_name = ARM + "-registered-result.json", ARM + "-resource-admission.json"
    registered, admission = read(capture / registered_name), read(capture / admission_name)
    require(run["prepared"] == prepared and run["registered"] == command,
            "run manifest belongs to a different registration")
    require(run["binary_sha256"] == prepared["binary_sha256"]
            and run["build_timeout_seconds"] == prepared["build_timeout_seconds"], "run binary/timeout differs")
    for field, filename in HELPERS.items():
        require(run[field] == members["skywalker/scripts/skywalker/" + filename], "run helper differs: " + field)
    require(all(run["environment"].get(key) == value for key, value in command["environment"].items()),
            "registered environment differs")
    require(result["argv"] == command["argv"] and shutdown["argv"] == command["shutdown_argv"],
            "build/shutdown argv differs from frozen command")
    require(result["status"] == "CAPABILITY_PROBE_PASS" and result["returncode"] == 0
            and result["timed_out"] is False and result["shutdown_returncode"] == 0
            and result["inputs_unchanged"] is True and result["binary_unchanged"] is True
            and result["bep"]["complete"] is True and result["bep"]["success"] is True
            and result["output_oracle"]["status"] == "PASS"
            and shutdown["returncode"] == 0 and shutdown["timed_out"] is False, "run/shutdown did not pass")
    require(registered["arm"] == ARM and registered["status"] == "REGISTERED_CAPABILITY_PASS"
            and registered["runner_returncode"] == 0 and registered["frozen_bundle_unchanged"] is True
            and registered["workload_status"] == result["status"]
            and registered["workload_result_sha256"] == captured_digests["run/result.json"]
            and registered["activation"]["status"] == "PASS", "registered result differs")
    require(admission["arm"] == ARM and admission["bundle_sha256"] == expected_bundle_sha
            and admission["manifest_sha256"] == members[ARM + "-prepared.json"]
            and admission["free_disk_bytes"] >= 40 * 1024**3
            and admission["memory_available_bytes"] >= 6 * 1024**3
            and admission["concurrent_native_build_clients_observed"] == []
            and admission["qualification"] == "M3_HOLD" and admission["performance_claim"] is False,
            "resource admission belongs to a different registration")

    binary_path = frozen / "provenance/candidate-binary.json"
    binary = read(binary_path)
    require(digest(binary_path) == registration["binary_record_sha256"] == prepared["candidate_provenance_sha256"]
            and binary["revision"] == registration["source_revision"] == prepared["candidate_commit"]
            and binary["snapshot"] == registration["source_snapshot"]
            and binary["binary"] == prepared["binary"] and binary["binary_sha256"] == prepared["binary_sha256"],
            "binary record differs from registration")
    require(digest(binary["binary"]) == binary["binary_sha256"]
            and Path(binary["binary"]).stat().st_size == binary["binary_bytes"], "validation binary changed")
    source_proofs = {}
    for field in ("build_log", "commit_proof", "source_verification"):
        source_proofs[field] = digest(binary[field])
        require(source_proofs[field] == binary[field + "_sha256"], "binary source proof changed: " + field)
    commit, verification = read(binary["commit_proof"]), read(binary["source_verification"])
    require(commit["revision"] == verification["revision"] == binary["revision"]
            and commit["tree"] == binary["tree"] and commit["snapshot"] == binary["snapshot"]
            and commit["snapshot_manifest_sha256"] == binary["snapshot_manifest_sha256"]
            and verification["substantive_source_mismatches"] == [], "binary source linkage differs")
    require(digest(command["inventory"]) == command["inventory_sha256"], "workload source inventory changed")
    inventory = read(command["inventory"])
    expected_sources = {}
    for name, row in inventory.items():
        value = {"kind": row["kind"], "mode": row["mode_before_readonly"]}
        if row["kind"] == "symlink":
            value["target"] = row["target"]
        else:
            value["mode"] &= ~0o222
            if row["kind"] == "file":
                value.update(size=row["bytes"], sha256=row["sha256"])
        expected_sources[name] = value
    require(read(capture / "run/sources-before.json") == read(capture / "run/sources-after.json") == expected_sources,
            "captured workload sources differ from sealed inventory")

    expected_files = {"run/" + path.name: path for path in root.iterdir() if path.is_file()}
    for name in ("shutdown", "wide-three-behavior"):
        expected_files.update({"run/" + path.relative_to(root).as_posix(): path
                               for path in (root / name).rglob("*") if path.is_file()})
    for name in ("base/server/jvm.out", "base/java.log", "base/failure_detail.rawproto", "base/blaze_oomed"):
        if (root / name).is_file():
            expected_files["run/" + name] = root / name
    expected_files.update({name: evidence / name for name in (registered_name, admission_name)})
    upstream_path = frozen / "provenance/v5-upstream-assessment.json"
    upstream = read(upstream_path)["executables"]
    targets = result["output_oracle"]["targets"]
    producers = result["output_oracle"]["producer"]["targets"]
    require(read(capture / "run/wide-three-behavior/result.json") == result["output_oracle"]
            and result["output_oracle"]["all_executables_unchanged"] is True
            and set(producers) == set(targets), "behavior/producer result binding differs")
    require(set(targets) == set(upstream) == set(assessment["executables"]) and len(targets) == 3,
            "captured executable set differs")
    for label, row in targets.items():
        source = Path(row["argv"][0]).resolve(strict=True)
        require(source.is_relative_to(root / "base"), "executable outside owned output base")
        output = source.relative_to(root / "base/execroot")
        producer = producers[label]
        require(row["status"] == "PASS" and row["returncode"] == 0 and row["binary_unchanged"] is True
                and row["owned_home_tmp_cwd_unchanged"] is True and row["argv"][1:] == ["version"]
                and Path(*output.parts[1:]).as_posix() == producer["output"]
                and producer["uncached_link_producers"] == 1
                and producer["output_digest"]["hash"] == row["binary_sha256"]
                and producer["output_digest"]["hashFunctionName"] in ("SHA-256", "SHA256")
                and str(producer["output_digest"]["sizeBytes"]) == str(upstream[label]["bytes"]),
                "executable differs from exact producer/behavior result")
        name = "executables/" + source.name
        expected_files[name] = source
        recorded = assessment["executables"][label]
        require(recorded["file"] == name and recorded["sha256"] == row["binary_sha256"] == upstream[label]["sha256"]
                and recorded["bytes"] == upstream[label]["bytes"] == declared[name]["bytes"]
                and declared[name]["sha256"] == recorded["sha256"], "executable/producer/assessment binding differs")
    require(set(expected_files) == set(declared), "captured source membership differs")
    for name, source in expected_files.items():
        require(declared[name]["source"] == str(source), "copied source belongs to another run: " + name)
        if name.startswith("run/"):
            require(source.resolve(strict=True).is_relative_to(root), "run capture source escapes owned root")
        require(digest(source) == declared[name]["sha256"] and source.stat().st_size == declared[name]["bytes"],
                "source changed since capture: " + name)
    require(assessment["status"] == SURVEY_PASS
            and assessment["arm"] == ARM and assessment["bundle_sha256"] == expected_bundle_sha
            and assessment["source_revision"] == binary["revision"] and assessment["source_snapshot"] == binary["snapshot"]
            and assessment["registered_status"] == registered["status"] and assessment["returncode"] == 0
            and assessment["activation"] == registered["activation"]
            and assessment["output_oracle"] == result["output_oracle"]
            and assessment["exact_output_equality"] is True
            and assessment["upstream_assessment_sha256"] == digest(upstream_path)
            and assessment["qualification"] == "M3_HOLD" and assessment["performance_claim"] is False,
            "capture assessment is not bound to this run")
    raw = replay_raw(frozen, members, registration, prepared, capture, root, assessment, registered, result)
    require(digest(bundle_index) == expected_bundle_sha, "bundle index changed during verification")
    require(digest(capture_path) == capture_digest and digest(assessment_path) == assessment_digest,
            "capture metadata changed during verification")
    return {"status": "SURVEY_V3_RAW_BINDING_PASS", "arm": ARM, "evidence": str(evidence), "run_root": str(root),
        "bundle_sha256": expected_bundle_sha, "prepared_manifest_sha256": members[ARM + "-prepared.json"],
        "capture_sha256": capture_digest, "assessment_sha256": assessment_digest,
        "capture_script_sha256": members["capture_wide_diagnostics_v1.py"],
        "verifier_sha256": digest(__file__), "captured_files": captured_digests,
        "source_revision": binary["revision"], "source_tree": binary["tree"], "source_snapshot": binary["snapshot"],
        "snapshot_manifest_sha256": binary["snapshot_manifest_sha256"], "binary_sha256": binary["binary_sha256"],
        "binary_record_sha256": digest(binary_path), "source_proof_sha256": source_proofs,
        "workload_inventory_sha256": command["inventory_sha256"], "active_owned_processes": active,
        "verification_seconds": (time.monotonic_ns() - started) / 1e9,
        "raw_replay": raw, "historical_verifier_sha256": HISTORICAL_VERIFIER_SHA,
        "qualification": "M3_HOLD", "performance_claim": False, "whole_object_closure": False,
        "paging_coverage": False, "heap_qualification": False,
        "limits": ["Supplementary raw provenance/output/census replay; no native build or behavior process rerun",
            "Workload source binding uses captured before/after snapshots and the sealed inventory; no current source-tree rescan",
            "Console is capped at 32 MiB and individual decoded execution records at 32 Mi characters for this supplementary replay",
            "Frozen BEP output selection retains the existing whole-BEP parser; execution spawns stream one record at a time",
            "Existing capture refuses before copying if shutdown/source/binary checks fail; preserve those failures separately",
            "No paired performance, full-closure materialization, durability or milestone qualification"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path)
    parser.add_argument("--bundle-sha256", required=True)
    args = parser.parse_args()
    require(sys.platform == "linux", "Linux owned-process and path verification required")
    output = args.evidence / "survey-v3-run-binding.json"
    require(not output.exists() and not output.is_symlink(), "run-binding already exists")
    result = assess(args.evidence, args.bundle_sha256)
    with output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, sort_keys=True)
        stream.write("\n")
    print(json.dumps({"status": result["status"], "output": str(output), "sha256": digest(output),
                      "qualification": "M3_HOLD", "performance_claim": False}))


if __name__ == "__main__":
    main()
