"""Register or execute the sole unrun newcomer cell after v1 disk admission failed.

This never resumes or promotes the original matrix. Registration and attempt files
are exclusive; an interrupted or failed attempt requires a new reviewed namespace.
"""
import argparse
from copy import deepcopy
import datetime
import json
import os
from pathlib import Path
import subprocess
import sys

import capture_normalizer_f862_v3 as common

OLD_NAME = "d7265b43-v1"
NEW_NAME = "d7265b43-capacity-v2"
CASE = "candidate_action_paging_zero-toplevel"
OLD_BUNDLE = "80f12053f9f956b054e06e4c1c037a54674788bb1ebf0788a79ab5ae2ece2f4b"
NEW_BUNDLE = "1ddf2d40d66eda66ab859bd70df400f112791c5bb8ab5d96f8f5a7f075799774"
OLD_REGISTRATION = "58f036377b2dbe0dc87cc927e22d09eb58ce06a1adec5ccd4aadfffa9f920af4"
NEW_REGISTRATION = "99330bbc4abe61e94a8c5f6ba7115c1093a247aa5eb7f628a664e9e8332cf825"
OLD_MATRIX = "235cb7b73ce88b4e046fd6ddd3679981931ca2882783649792b5d187235b68e0"
OBSERVATION = "bddb33a38e932579c2a12ea94312ea82a15f2a3efb04416c499f9c339c7262d8"
EXECUTABLE_SHA = "a4e26fb81ac494ebb4a407809b8450510d4379613d19e9ad92485a4bbd963fd0"
NAMESPACE = Path("/home/jgett/skywalker-m3-normalizer-newcomer-20261115")
HELPERS = ("run_normalizer_newcomer_capacity_v2.py", "capture_normalizer_newcomer.py",
           "capture_normalizer_f862_v3.py")
require = common.require


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def child(root, relative):
    name = Path(relative)
    path = root / name
    require(not name.is_absolute() and ".." not in name.parts
            and path.resolve().is_relative_to(root.resolve()) and not path.is_symlink(),
            "unsafe evidence member")
    return path


def pin(path):
    return {"path": str(path), "sha256": common.sha(path)}


def check_pin(row):
    require(common.sha(row["path"]) == row["sha256"], "pinned evidence changed: " + row["path"])


def locations(work):
    base = work / "results/skywalker-m3-normalizer-newcomer"
    return base / OLD_NAME, base / NEW_NAME


def compatible(old, new):
    """Only owned namespace and the path to identical binary proof may differ."""
    left, right = deepcopy(old), deepcopy(new)
    require(left.pop("namespace") == str(NAMESPACE / OLD_NAME)
            and right.pop("namespace") == str(NAMESPACE / NEW_NAME), "unexpected namespace")
    for value in (left, right):
        value["candidate"]["provenance"].pop("path")
    require(left == right, "recovery binary/source/runtime/seed/cache protocol differs")


def runtime_command(evidence, registration_sha, case):
    return [sys.executable, "-B", str(evidence / "frozen/m3_normalizer_newcomer.py"),
            str(evidence / "frozen/registration.json"), "--sha256", registration_sha, "--case", case]


def capture_case(evidence, case, bundle_sha, helper_pins):
    directory = evidence / (case + "-capture")
    index = common.read(directory / "capture.json")
    require(common.sha(directory / "assessment.json") == index["assessment_sha256"],
            "capture assessment changed")
    for relative, expected in index["files"].items():
        path = child(directory, relative)
        require(path.stat().st_size == expected["bytes"] and common.sha(path) == expected["sha256"],
                "captured evidence changed: " + relative)
    for name in HELPERS[1:]:
        require(index["files"][name]["sha256"] == helper_pins[name]["sha256"], "capture helper changed")
    result = common.read(directory / "assessment.json")
    manifest = common.read(evidence / "frozen/registration.json")
    require(result["case"] == case and result["status"] == "NORMALIZER_NEWCOMER_CAPABILITY_PASS"
            and result["performance_claim"] is False and result["qualification"] == "M3_HOLD"
            and result["frozen_bundle_sha256"] == bundle_sha
            and common.read(directory / "registration/registration.json") == manifest
            and result["artifacts"]["newcomer"]["sha256"] == EXECUTABLE_SHA,
            "case lacks sealed exact passing evidence")
    return result


def previous(work):
    old, _ = locations(work)
    common.verify_bundle(old / "frozen", OLD_BUNDLE)
    require(common.sha(old / "frozen/registration.json") == OLD_REGISTRATION
            and common.sha(old / "matrix-from-0.json") == OLD_MATRIX, "original registration changed")
    manifest = common.read(old / "frozen/registration.json")
    matrix = common.read(old / "matrix-from-0.json")
    require(matrix["cases"] == manifest["cases"] and len(matrix["cases"]) == 6
            and matrix["cases"][-1] == CASE and matrix["attempts_each"] == 1
            and matrix["bundle_sha256"] == OLD_BUNDLE
            and matrix["registration_sha256"] == OLD_REGISTRATION, "original matrix differs")
    for name, row in matrix["helpers"].items():
        require(row["path"] == str(work / name), "original helper path changed")
        check_pin(row)
    rows = []
    for case in matrix["cases"]:
        command_path = old / (case + "-command.json")
        command = common.read(command_path)
        require(command["case"] == case and command["matrix_registration_sha256"] == OLD_MATRIX
                and command["argv"] == runtime_command(old, OLD_REGISTRATION, case), "original command differs")
        if case != CASE:
            require(command["runner_returncode"] == command["capture_returncode"] == 0,
                    "preceding cell did not pass")
            capture_case(old, case, OLD_BUNDLE, matrix["helpers"])
            rows.append({"case": case, "command": pin(command_path),
                         "capture": pin(old / (case + "-capture/capture.json")),
                         "assessment": pin(old / (case + "-capture/assessment.json"))})
        else:
            require(command["runner_returncode"] == command["capture_returncode"] == 1,
                    "original failed admission command changed")
    require(not os.path.lexists(NAMESPACE / OLD_NAME / CASE)
            and not os.path.lexists(old / (CASE + "-capture")), "original failed cell is no longer absent")
    observation_path = old / "prelaunch-capacity-observation.json"
    require(common.sha(observation_path) == OBSERVATION, "admission observation changed")
    observation = common.read(observation_path)
    require(observation["case"] == CASE and observation["status"] == "PRELAUNCH_CAPACITY_GUARD_REJECTED"
            and observation["command_sha256"] == common.sha(old / (CASE + "-command.json"))
            and observation["matrix_sha256"] == OLD_MATRIX
            and observation["runtime_sha256"] == common.sha(old / "frozen/m3_normalizer_newcomer.py")
            and observation["native_invocation_started"] is False
            and observation["case_root_absent_when_recorded"] is True
            and observation["capture_root_absent_when_recorded"] is True,
            "admission observation not bound to original failure")
    return {"matrix": pin(old / "matrix-from-0.json"), "passed": rows,
            "failed_command": pin(old / (CASE + "-command.json")),
            "admission_observation": pin(observation_path),
            "admission_evidence_kind": "Root-observed console output; no raw stderr file was retained",
            "failed_case_root": str(NAMESPACE / OLD_NAME / CASE),
            "failed_case_root_absent": True, "failed_capture_absent": True,
            "status": "PARTIAL_ORIGINAL_MATRIX_5_OF_6", "original_matrix_promoted": False}


def bindings(work):
    old, new = locations(work)
    history = previous(work)
    common.verify_bundle(new / "frozen", NEW_BUNDLE)
    require(common.sha(new / "frozen/registration.json") == NEW_REGISTRATION, "fresh registration changed")
    old_manifest = common.read(old / "frozen/registration.json")
    new_manifest = common.read(new / "frozen/registration.json")
    compatible(old_manifest, new_manifest)
    for manifest, folder in ((old_manifest, old), (new_manifest, new)):
        provenance = manifest["candidate"]["provenance"]
        require(provenance["path"] == str(folder / "frozen/candidate-binary.json"),
                "candidate proof path changed")
        check_pin(provenance)
    require(common.sha(new_manifest["candidate"]["binary"]) == new_manifest["candidate"]["binary_sha256"],
            "candidate binary changed")
    return history, new_manifest


def register(work):
    history, manifest = bindings(work)
    _, evidence = locations(work)
    require(not os.path.lexists(NAMESPACE / NEW_NAME), "fresh recovery namespace already exists")
    require(not any(evidence.glob("*-capture")), "fresh recovery capture already exists")
    plan = {"schema": "skywalker-newcomer-capacity-recovery-v2", "registered_at_utc": now(),
            "case": CASE, "attempts": 1, "serial": True,
            "registration": pin(evidence / "frozen/registration.json"), "bundle_sha256": NEW_BUNDLE,
            "previous": history, "helpers": {name: pin(work / name) for name in HELPERS},
            "argv": runtime_command(evidence, NEW_REGISTRATION, CASE),
            "capture_argv": [sys.executable, "-B", str(work / "capture_normalizer_newcomer.py"),
                             str(evidence), "--bundle-sha256", NEW_BUNDLE, "--case", CASE],
            "qualification": "M3_HOLD", "performance_claim": False,
            "scope": "One fresh capability cell after a failed disk-space admission. No v1 matrix promotion, "
                     "new timing comparison, semantic graph persistence or M3 completion."}
    common.dump(evidence / "recovery-registration.json", plan)
    return plan


def verify_pins(work, plan):
    history, manifest = bindings(work)
    _, evidence = locations(work)
    require(plan["schema"] == "skywalker-newcomer-capacity-recovery-v2" and plan["case"] == CASE
            and plan["attempts"] == 1 and plan["serial"] is True
            and plan["qualification"] == "M3_HOLD" and plan["performance_claim"] is False
            and plan["previous"] == history and plan["bundle_sha256"] == NEW_BUNDLE
            and plan["registration"] == pin(evidence / "frozen/registration.json")
            and plan["argv"] == runtime_command(evidence, NEW_REGISTRATION, CASE)
            and plan["capture_argv"] == [sys.executable, "-B", str(work / "capture_normalizer_newcomer.py"),
                                        str(evidence), "--bundle-sha256", NEW_BUNDLE, "--case", CASE],
            "recovery registration changed")
    require(set(plan["helpers"]) == set(HELPERS), "recovery helper closure changed")
    for name, row in plan["helpers"].items():
        require(row["path"] == str(work / name), "recovery helper path changed")
        check_pin(row)
    return manifest


def execute(work, expected):
    _, evidence = locations(work)
    plan_path = evidence / "recovery-registration.json"
    require(common.sha(plan_path) == expected, "recovery registration hash changed")
    plan = common.read(plan_path)
    manifest = verify_pins(work, plan)
    require(not os.path.lexists(NAMESPACE / NEW_NAME), "recovery namespace already used")
    require(not any(evidence.glob("*-capture")), "recovery capture already used")
    # The exclusive attempt is the no-retry fence even if the process stops before
    # a case directory or final result exists.
    common.dump(evidence / "recovery-attempt.json", {"started_at_utc": now(),
        "recovery_registration_sha256": expected, "case": CASE, "attempt": 1})
    result = {"case": CASE, "recovery_registration_sha256": expected,
              "started_at_utc": now(), "runner_returncode": None, "capture_returncode": None,
              "status": "RECOVERY_ATTEMPT_FAILED",
              "qualification": "M3_HOLD", "performance_claim": False, "logs": {}}
    try:
        for label, command in (("runner", plan["argv"]), ("capture", plan["capture_argv"])):
            require(common.sha(plan_path) == expected, "recovery registration changed during attempt")
            verify_pins(work, plan)  # Includes the boundary immediately before capture.
            log = evidence / ("recovery-" + label + ".log")
            with log.open("x", encoding="utf-8") as stream:
                completed = subprocess.run(command, stdout=stream, stderr=subprocess.STDOUT)
            result[label + "_returncode"] = completed.returncode
            result["logs"][label] = pin(log)
            verify_pins(work, plan)  # Also after capture, before interpreting its result.
        require(result["runner_returncode"] == result["capture_returncode"] == 0, "recovery cell failed")
        capture_case(evidence, CASE, NEW_BUNDLE, plan["helpers"])
        result["capture"] = pin(evidence / (CASE + "-capture/capture.json"))
        result["assessment"] = pin(evidence / (CASE + "-capture/assessment.json"))
        result["status"] = "REGISTERED_NEWCOMER_SINGLE_CELL_PASS"
    except Exception as error:
        result["status"] = "RECOVERY_ATTEMPT_FAILED"
        result["error"] = repr(error)
    finally:
        result["finished_at_utc"] = now()
        # A pin drift remains a failed attempt; never write a successful receipt.
        try:
            require(common.sha(plan_path) == expected, "recovery registration changed at finalization")
            verify_pins(work, plan)
        except Exception as error:
            result["status"] = "RECOVERY_ATTEMPT_FAILED"
            result["final_pin_error"] = repr(error)
        common.dump(evidence / "recovery-result.json", result)
    return result


def verified_result(work):
    """Recheck a completed single attempt without invoking runtime or capture code."""
    _, evidence = locations(work)
    plan_path = evidence / "recovery-registration.json"
    plan = common.read(plan_path)
    verify_pins(work, plan)
    attempt = common.read(evidence / "recovery-attempt.json")
    result = common.read(evidence / "recovery-result.json")
    require(attempt["case"] == result["case"] == CASE and attempt["attempt"] == 1
            and attempt["recovery_registration_sha256"] == result["recovery_registration_sha256"]
            == common.sha(plan_path) and result["qualification"] == "M3_HOLD"
            and result["performance_claim"] is False, "result/attempt registration mismatch")
    require(result["status"] in ("RECOVERY_ATTEMPT_FAILED", "REGISTERED_NEWCOMER_SINGLE_CELL_PASS"),
            "unknown recovery outcome")
    for label, row in result["logs"].items():
        require(label in ("runner", "capture")
                and row["path"] == str(evidence / ("recovery-" + label + ".log")), "unexpected recovery log")
        check_pin(row)
    if result["status"] == "REGISTERED_NEWCOMER_SINGLE_CELL_PASS":
        require(result["runner_returncode"] == result["capture_returncode"] == 0
                and set(result["logs"]) == {"runner", "capture"}
                and "error" not in result and "final_pin_error" not in result, "invalid successful receipt")
        for field, name in (("capture", "capture.json"), ("assessment", "assessment.json")):
            require(result[field] == pin(evidence / (CASE + "-capture") / name), "recovery capture pin changed")
        capture_case(evidence, CASE, NEW_BUNDLE, plan["helpers"])
    require(all(not os.path.lexists(NAMESPACE / NEW_NAME / case)
                and not os.path.lexists(evidence / (case + "-capture"))
                for case in common.read(evidence / "frozen/registration.json")["cases"] if case != CASE),
            "single-cell recovery contains additional native cases")
    verify_pins(work, plan)
    return plan, result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--register-only", action="store_true")
    modes.add_argument("--execute", action="store_true")
    parser.add_argument("--registration-sha256")
    args = parser.parse_args()
    require(sys.platform == "linux", "Linux owned evidence paths required")
    work = Path(__file__).resolve().parent
    if args.register_only:
        require(args.registration_sha256 is None, "registration hash only applies to execution")
        register(work)
        path = locations(work)[1] / "recovery-registration.json"
        print(json.dumps({"status": "REGISTERED_NOT_EXECUTED", **pin(path)}))
    else:
        require(args.registration_sha256 is not None, "execution requires the reviewed registration hash")
        result = execute(work, args.registration_sha256)
        print(json.dumps(result))
        return 0 if result["status"] == "REGISTERED_NEWCOMER_SINGLE_CELL_PASS" else 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
