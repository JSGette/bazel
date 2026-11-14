"""Prepare pinned cgo/runfiles tests or inspect their evidence; never execute a workload.

Preparation consumes workload_commands.py's resolved registration. After an explicitly
scheduled run, the oracle checks real Bazel test events, named Go test cases, and local
spawn evidence. A successful build of a test binary is deliberately insufficient.
"""
import argparse
from collections import Counter
import copy
import json
from pathlib import Path
from urllib.parse import urlparse
from urllib.request import url2pathname
import xml.etree.ElementTree as ET

import benchmark
import workload_commands


TESTS = {
    "//tests/core/cgo:opts_test": "TestCPPAdder",
    "//tests/core/runfiles:local_test": "Test",
}
COMPATIBILITY_FLAGS = ["--incompatible_no_implicit_file_export=false"]
HEADERS = ["tests/core/cgo/generated_%s/generated_%s.h" % (kind, kind)
           for kind in ("copts", "cppopts", "cxxopts")]
SOURCE_FILES = [
    "MODULE.bazel", "MODULE.bazel.lock", "go.mod", ".bazelversion",
    "tests/core/cgo/BUILD.bazel", "tests/core/cgo/adder_test.go",
    "tests/core/cgo/adder.go", "tests/core/cgo/add.c", "tests/core/cgo/add.cpp",
    "tests/core/cgo/add.h", "tests/core/runfiles/BUILD.bazel",
    "tests/core/runfiles/runfiles_test.go", "tests/core/runfiles/check_runfiles.go",
    "tests/core/runfiles/local_file.txt", "tests/core/runfiles/local_group.txt",
    "tests/core/runfiles/empty_bin.go",
    "tests/core/runfiles/runfiles_remote_test/MODULE.bazel",
    "tests/core/runfiles/runfiles_remote_test/remote_pkg/BUILD.bazel",
    "tests/core/runfiles/runfiles_remote_test/remote_pkg/remote_file.txt",
    "tests/core/runfiles/runfiles_remote_test/remote_pkg/remote_group.txt",
]


def prepare(registration, run_root):
    """Create a new registration with owned paths, without modifying pinned snapshots."""
    contract_path = Path(__file__).resolve().parents[2] / "docs/skywalker/benchmark-contract.json"
    contract = json.loads(contract_path.read_text(encoding="utf-8"))
    pin = contract["workloads"]["rules_go"]
    if benchmark.sha(registration["binary"]) != registration["binary_sha256"]:
        raise ValueError("binary digest differs from registration")
    matches = [c for c in registration["commands"] if c["name"] == "rules_go_cgo"]
    if len(matches) != 1:
        raise ValueError("expected one registered rules_go_cgo command")
    source = matches[0]
    for name in ("argv", "shutdown_argv"):
        if not source.get(name) or Path(source[name][0]).resolve() != Path(registration["binary"]).resolve():
            raise ValueError("command binary differs from registration: " + name)
    if source["source_revision"] != pin["revision"] or source["git_tree"] != pin["git_tree"]:
        raise ValueError("rules_go source differs from frozen contract")
    workload_commands.verify_snapshot({
        "snapshot": source["cwd"], "readonly": True,
        "inventory": source["inventory"], "inventory_sha256": source["inventory_sha256"]})
    run_root = Path(run_root).absolute()
    if run_root.exists():
        raise ValueError("run root must be unused")
    workspace = Path(source["cwd"])
    if pin["declared_go_toolchain"] not in (workspace / "go.mod").read_text(encoding="utf-8"):
        raise ValueError("declared Go SDK differs from pinned source")
    old_root = str(Path(source["create_new_directories"][0]).parent)
    new_root = str(run_root / "rules_go_cgo_runfiles_test")

    def relocate(value):
        if isinstance(value, str):
            return value.replace(old_root, new_root)
        if isinstance(value, list):
            return [relocate(v) for v in value]
        if isinstance(value, dict):
            return {k: relocate(v) for k, v in value.items()}
        return value

    command = relocate(copy.deepcopy(source))
    argv = command["argv"]
    separator = argv.index("--")
    if argv[separator + 1:] != ["//tests/core/cgo:opts_test"]:
        raise ValueError("unrecognized source command targets")
    build_index = argv.index("build")
    argv[build_index] = "test"
    command["argv"] = argv[:separator] + [
        *COMPATIBILITY_FLAGS,
        "--nocache_test_results", "--runs_per_test=1", "--flaky_test_attempts=1",
        "--test_sharding_strategy=disabled", "--test_output=all", "--test_arg=-test.v",
        "--strategy=TestRunner=local", "--build_tests_only", "--", *TESTS]
    command.update(name="rules_go_cgo_runfiles_test", executed=False, semantic_gap=None)
    return {
        "schema_version": 2, "capability_configuration_version": 2,
        "status": "PREPARED_NOT_EXECUTED", "arm": registration["arm"],
        "binary": registration["binary"], "binary_sha256": registration["binary_sha256"],
        "source_base": registration["source_base"], "run_root": str(run_root),
        "experimental_skywalker": registration.get("experimental_skywalker", False),
        "commands": [command], "contract_sha256": benchmark.sha(contract_path),
        "source_pin": pin, "fixture_source_sha256": {
            name: benchmark.sha(workspace / name) for name in SOURCE_FILES},
        "expected_tests": TESTS, "generated_header_producers": HEADERS,
        "matched_compatibility_flags": COMPATIBILITY_FLAGS,
        "compatibility_reason": (
            "Pinned rules_go remote_bin references main-repository empty_bin.go without exports_files. "
            "Version 1 failed analysis under the current default private implicit source files. "
            "Version 2 enables the older implicit export behavior in every arm; source bytes are unchanged. "
            "This is a separately registered configuration, not a default-configuration compatibility pass."),
        "toolchains": {
            "go_declared_version": pin["declared_go_toolchain"],
            "rules_cc_declared_version": "0.1.5",
            "resolution_status": "SOURCE_DECLARATIONS_PINNED_RUNTIME_TOOLCHAIN_ATTESTATION_PENDING",
            "required_at_run": ["resolved Go SDK archive/tree SHA256 and version",
                                "resolved C/C++ compiler, linker and archiver binaries and versions",
                                "native compiler sysroot, builtin headers and runtime libraries",
                                "effective target/exec platforms and complete invocation environment"],
        },
        "coverage": {
            "cgo": "C and C++ arithmetic plus three generated header include paths and define checks",
            "runfiles": "local/external data, filegroups and binaries: resolution, stat and listing",
            "runfiles_file_content_check": False,
            "darwin_objc_or_windows": False,
            "datadog_workloads": "still separately registered in unchanged benchmark contract",
        },
        "required_before_run": ["resource admission and empty owned output/cache roots",
                                "reverify binary and read-only source inventory",
                                "record effective environment and resolved toolchains",
                                "use benchmark.execute for execution/shutdown lifecycle recording"],
        "qualification": {"M1": "INCOMPLETE", "M2": "INCOMPLETE", "M3": "HOLD"},
        "performance_claim": False,
        "scope": "capability only; command rejection is failure, never fall back to build or direct test binary",
    }


def execution_records(path):
    text = Path(path).read_text(encoding="utf-8")
    decoder, position = json.JSONDecoder(), 0
    while position < len(text):
        if text[position].isspace():
            position += 1
            continue
        value, position = decoder.raw_decode(text, position)
        if not isinstance(value, dict):
            raise ValueError("execution event is not an object")
        yield value


def local_test_xml(file, root):
    uri = urlparse(file.get("uri", ""))
    if uri.scheme != "file" or uri.netloc not in ("", "localhost"):
        raise ValueError("test.xml must be an existing local file")
    path = Path(url2pathname(uri.path)).resolve()
    if not path.is_relative_to(root.resolve()):
        raise ValueError("test.xml is outside the owned run root")
    tree = ET.parse(path)
    if tree.getroot().tag not in ("testsuites", "testsuite"):
        raise ValueError("test.xml is not a JUnit test suite")
    if any(next(tree.iter(tag), None) is not None for tag in ("failure", "error", "skipped")):
        raise ValueError("test.xml contains failure/error/skipped")
    for element in tree.iter():
        for name in ("failures", "errors", "skipped", "disabled"):
            if name in element.attrib and int(element.attrib[name]) != 0:
                raise ValueError("test.xml reports nonzero " + name)
        if element.tag == "testcase" and element.get("status", "run") not in ("run", "passed"):
            raise ValueError("test.xml contains a nonexecuted testcase")
    names = [case.get("name") for case in tree.iter("testcase")]
    return {"path": str(path), "sha256": benchmark.sha(path), "cases": names}


def inspect(root, returncode):
    """Fail closed on incomplete, cached, skipped, duplicate or build-only test evidence."""
    root = Path(root)
    errors, tests = [], {}
    bep = benchmark.bep_result(root / "bep.jsonl", list(TESTS), list(TESTS))
    if returncode != 0 or not bep["complete"] or not bep["success"]:
        errors.append("invocation/BEP unsuccessful or incomplete")
    headers = benchmark.producer_oracle(root / "execution.json", HEADERS, require_all=True)
    errors.extend(headers["errors"])
    mnemonics, runners, test_spawns = Counter(), Counter(), Counter()
    try:
        events = [json.loads(line) for line in (root / "bep.jsonl").read_text().splitlines()]
        for event in events:
            for kind in ("testResult", "testSummary"):
                if kind in event.get("id", {}) and event["id"][kind].get("label") not in TESTS:
                    raise ValueError("unexpected " + kind + " label")
        for label, expected_case in TESTS.items():
            attempts = [e for e in events if e.get("id", {}).get("testResult", {}).get("label") == label]
            summaries = [e for e in events if e.get("id", {}).get("testSummary", {}).get("label") == label]
            if len(attempts) != 1 or len(summaries) != 1:
                raise ValueError("expected exactly one test attempt and summary: " + label)
            attempt_id, summary_id = attempts[0]["id"]["testResult"], summaries[0]["id"]["testSummary"]
            completed_ids = [e["id"]["targetCompleted"] for e in events
                             if e.get("id", {}).get("targetCompleted", {}).get("label") == label]
            if (len(completed_ids) != 1 or not attempt_id.get("configuration", {}).get("id")
                    or attempt_id.get("configuration") != summary_id.get("configuration")
                    or attempt_id.get("configuration") != completed_ids[0].get("configuration")
                    or any(attempt_id.get(name) != 1 for name in ("run", "shard", "attempt"))):
                raise ValueError("test identity differs from single configured run/shard/attempt: " + label)
            attempt, summary = attempts[0].get("testResult", {}), summaries[0].get("testSummary", {})
            if (attempt.get("status") != "PASSED" or attempt.get("cachedLocally", False)
                    or attempt.get("executionInfo", {}).get("cachedRemotely", False)
                    or summary.get("overallStatus") != "PASSED"
                    or summary.get("totalRunCount") != 1 or summary.get("totalNumCached", 0) != 0):
                raise ValueError("test is not one uncached passing execution: " + label)
            xmls = [f for f in attempt.get("testActionOutput", []) if f.get("name") == "test.xml"]
            if len(xmls) != 1:
                raise ValueError("missing/duplicate test.xml: " + label)
            tests[label] = local_test_xml(xmls[0], root)
            if tests[label]["cases"] != [expected_case]:
                raise ValueError("expected named Go testcase missing/duplicated: " + label)
        for event in execution_records(root / "execution.json"):
            if event.get("exitCode", 0) != 0 or event.get("status", ""):
                raise ValueError("execution log contains unsuccessful spawn")
            if event.get("mnemonic") == "TestRunner" and event.get("targetLabel") not in TESTS:
                raise ValueError("unexpected TestRunner label")
            if event.get("cacheHit", event.get("cache_hit", False)) or "cache hit" in event.get("runner", ""):
                continue
            mnemonic, runner = event.get("mnemonic", ""), event.get("runner", "")
            mnemonics[mnemonic] += 1
            runners[runner] += 1
            if mnemonic == "TestRunner":
                label = event.get("targetLabel", "")
                if label in TESTS:
                    if runner != "local":
                        raise ValueError("test spawn violates registered local strategy: " + label)
                    test_spawns[label] += 1
        if dict(test_spawns) != {label: 1 for label in TESTS}:
            errors.append("missing/duplicate actual TestRunner spawns")
        if mnemonics["GoCompilePkg"] < 1 or mnemonics["GoLink"] < 1:
            errors.append("cold execution log lacks Go compilation/linking")
    except (OSError, ValueError, TypeError, KeyError, AttributeError, ET.ParseError) as error:
        errors.append(str(error))
    return {"status": "CAPABILITY_EVIDENCE_PASS" if not errors else "FAIL_OR_INCOMPLETE",
            "errors": errors, "bep": bep, "tests": tests, "header_producers": headers,
            "uncached_logged_spawn_mnemonics": dict(mnemonics), "runners": dict(runners),
            "test_spawns": dict(test_spawns), "qualification": "M3_HOLD",
            "performance_claim": False,
            "scope": "evidence oracle only; caller must verify source/binary/environment/toolchain/lifecycle provenance"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prep = commands.add_parser("prepare")
    prep.add_argument("--registration", type=Path, required=True)
    prep.add_argument("--run-root", type=Path, required=True)
    oracle = commands.add_parser("inspect")
    oracle.add_argument("--run-root", type=Path, required=True)
    oracle.add_argument("--returncode", type=int, required=True)
    for command in (prep, oracle):
        command.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "prepare":
        result = prepare(json.loads(args.registration.read_text(encoding="utf-8")), args.run_root)
        result["registration_sha256"] = benchmark.sha(args.registration)
    else:
        result = inspect(args.run_root, args.returncode)
    benchmark.dump(args.output, result)
    print(json.dumps({"status": result["status"], "output": str(args.output)}))
    return 0 if result["status"] in ("PREPARED_NOT_EXECUTED", "CAPABILITY_EVIDENCE_PASS") else 1


if __name__ == "__main__":
    raise SystemExit(main())
