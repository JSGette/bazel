"""Record the sealed newcomer cleanup using only retained evidence, never live-cache replay."""
import argparse
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile

import capture_normalizer_f862_v3 as common
import update_invocation_status as proof

OLD = "d7265b43-v1"
NEW = "d7265b43-capacity-v2"
CASE = "candidate_action_paging_zero-toplevel"
NAMESPACE = Path("/home/jgett/skywalker-m3-normalizer-newcomer-20261115")
CASES = ((OLD, "upstream-minimal"), (OLD, "upstream-toplevel"),
         (OLD, "candidate-minimal"), (OLD, "candidate-toplevel"),
         (OLD, "candidate_action_paging_zero-minimal"), (NEW, CASE))
HELPER_SHA = "d41fdd9c2fa6f7704b4c4d39b0a8589aed9ae4dded4d68137c27fde6d67b7474"
REGISTRATION_SHA = "e79cec7c5d47515a6cf6d890a54d2b03d9656446c50aae1b854ae7b5d4db0973"
OBSERVATION_SHA = "bddb33a38e932579c2a12ea94312ea82a15f2a3efb04416c499f9c339c7262d8"
BUNDLES = {OLD: "80f12053f9f956b054e06e4c1c037a54674788bb1ebf0788a79ab5ae2ece2f4b",
           NEW: "1ddf2d40d66eda66ab859bd70df400f112791c5bb8ab5d96f8f5a7f075799774"}
require, sha, read = common.require, common.sha, common.read


def validate(receipt_sha, status):
    require(re.fullmatch("[0-9a-f]{64}", receipt_sha), "expected exact receipt SHA-256")
    evidence = proof.WORK / "results/skywalker-m3-normalizer-newcomer"
    directory = evidence / NEW / "cache-cleanup-v1"
    require(directory.resolve(strict=True) == directory and not directory.is_symlink(), "noncanonical archive")
    require(sha(directory / "receipt.json") == receipt_sha, "cleanup receipt changed")
    receipt = read(directory / "receipt.json")
    require(sha(directory / "plan.json") == receipt["plan_sha256"]
            and sha(directory / "preservation.json") == receipt["preservation_sha256"], "cleanup seals changed")
    plan, preserved = read(directory / "plan.json"), read(directory / "preservation.json")
    targets = []
    for name, case in CASES:
        root = NAMESPACE / name / case
        for role in ("donor", "newcomer"):
            targets.extend(str(root / role / child)
                           for child in ("base", "user", "repo-cache", "repo-contents", "tmp"))
        targets.append(str(root / "shared-disk-cache"))
    require(receipt["status"] == "COMPLETE" and plan["status"] == "VERIFIED_PLAN"
            and receipt["removed"] == plan["targets"] == targets and len(set(targets)) == 66
            and plan["helper_sha256"] == HELPER_SHA and preserved["status"] == "SEALED",
            "receipt is not the reviewed fixed cleanup")
    expected_removals = {f"removed-{i:03d}.json" for i in range(1, 67)}
    require({p.name for p in directory.glob("removed-*.json")} == expected_removals, "removal receipt set differs")
    removals = {}
    for i, target in enumerate(targets, 1):
        path = directory / f"removed-{i:03d}.json"
        removal = read(path)
        require(removal["path"] == target and type(removal["owner_directory_modes_repaired"]) is int
                and removal["owner_directory_modes_repaired"] >= 0 and not os.path.lexists(target),
                "removed path was recreated or receipt differs")
        removals[path.name] = sha(path)
    originals = {row["relative"]: row for row in plan["additional_native_evidence"]}
    require(len(originals) == len(plan["additional_native_evidence"]) == len(preserved["files"]) == 116,
            "native archive count differs")
    archive_names = set()
    for row in preserved["files"]:
        original = originals.pop(row["relative"])
        require(all(row[key] == value for key, value in original.items())
                and row["archive_relative"] == "native-evidence/" + row["relative"], "archive provenance changed")
        path = proof.child(directory, row["archive_relative"])
        require(not path.is_symlink() and stat.S_ISREG(path.stat().st_mode)
                and path.stat().st_size == row["bytes"] and sha(path) == row["sha256"]
                and stat.S_IMODE(path.stat().st_mode) == row["archive_mode"], "archive bytes or recorded mode changed")
        archive_names.add(row["archive_relative"])
    require(not originals and {p.relative_to(directory).as_posix()
            for p in (directory / "native-evidence").rglob("*") if p.is_file()} == archive_names,
            "native archive membership differs")
    old_entry = status["post_checkpoint_prototypes"]["normalizer_fresh_newcomer_attachment"]
    aggregate = deepcopy(old_entry["capacity_recovery"])
    aggregate.pop("cache_cleanup", None)  # An identical recording is idempotent.
    require(old_entry["status"] == "PARTIAL_NEWCOMER_EVIDENCE" and old_entry["passed_cases"] == 5
            and old_entry["required_cases"] == 6
            and old_entry["failed_admission"]["observation_sha256"] == OBSERVATION_SHA
            and aggregate == plan["proofs"]["recorded_aggregate"]
            and aggregate["registration_sha256"] == REGISTRATION_SHA
            and aggregate["original_matrix_promoted"] is False
            and aggregate["aggregate_status"] == "SIX_COMPATIBLE_CAPABILITY_CELLS_WITH_ADMISSION_RECOVERY_PASS",
            "existing original/recovery status linkage differs")
    require(sha(evidence / OLD / "prelaunch-capacity-observation.json") == OBSERVATION_SHA
            and not os.path.lexists(NAMESPACE / OLD / CASE)
            and not os.path.lexists(evidence / OLD / (CASE + "-capture")), "old admission history changed")
    require(sha(evidence / NEW / "recovery-registration.json") == REGISTRATION_SHA
            and sha(evidence / NEW / "recovery-result.json") == aggregate["result_sha256"]
            == plan["proofs"]["recovery_result_sha256"], "recovery result link changed")
    recorded_cases = {row["case"]: row for row in old_entry["cases"]}
    require(set(recorded_cases) == {case for name, case in CASES if name == OLD}, "recorded old cases differ")
    require(set(plan["proofs"]["cases"]) == {name + "/" + case for name, case in CASES}, "planned case set differs")
    capture_files = capture_bytes = 0
    for name, case in CASES:
        frozen = evidence / name / "frozen"
        if case == "upstream-minimal" or name == NEW:
            common.verify_bundle(frozen, BUNDLES[name])
        folder = evidence / name / (case + "-capture")
        sealed = plan["proofs"]["cases"][name + "/" + case]
        linked = recorded_cases[case] if name == OLD else aggregate
        require(sha(folder / "capture.json") == sealed["capture_sha256"] == linked["capture_sha256"]
                and sha(folder / "assessment.json") == sealed["assessment_sha256"] == linked["assessment_sha256"]
                and linked["capture"] == proof.link(folder / "capture.json")
                and linked["assessment"] == proof.link(folder / "assessment.json"), "capture/status seal changed")
        index, assessment = read(folder / "capture.json"), read(folder / "assessment.json")
        require(index["assessment_sha256"] == sealed["assessment_sha256"]
                and assessment["case"] == case and assessment["status"] == "NORMALIZER_NEWCOMER_CAPABILITY_PASS"
                and assessment["qualification"] == "M3_HOLD" and assessment["performance_claim"] is False,
                "captured outcome changed")
        require({p.relative_to(folder).as_posix() for p in folder.rglob("*") if p.is_file()}
                == set(index["files"]) | {"capture.json", "assessment.json"}, "capture membership changed")
        for relative, row in index["files"].items():
            path = proof.child(folder, relative)
            require(path.stat().st_size == row["bytes"] and sha(path) == row["sha256"], "captured evidence changed")
            source = Path(row["source"])
            if source.is_relative_to(NAMESPACE / name / case) and not any(
                    source.is_relative_to(Path(target)) for target in targets):
                require(source.stat().st_size == row["bytes"] and sha(source) == row["sha256"],
                        "retained original raw evidence changed")
        require(len(index["files"]) == sealed["files"]
                and sum(row["bytes"] for row in index["files"].values()) == sealed["bytes"], "capture totals differ")
        require(sha(NAMESPACE / name / case / "result.json") == sealed["result_sha256"], "retained run result changed")
        capture_files += sealed["files"]
        capture_bytes += sealed["bytes"]
    require(capture_files == 351 and capture_bytes == 161935022, "combined retained capture totals differ")
    return {
        "status": "COMPLETE", "receipt": proof.link(directory / "receipt.json"), "receipt_sha256": receipt_sha,
        "plan": proof.link(directory / "plan.json"), "plan_sha256": receipt["plan_sha256"],
        "preservation": proof.link(directory / "preservation.json"),
        "preservation_sha256": receipt["preservation_sha256"], "removed_directories": 66,
        "removed_receipts_sha256": removals, "retained_capture_files": capture_files,
        "retained_capture_bytes": capture_bytes, "additional_native_archive_files": 116,
        "additional_native_archive_bytes": sum(row["bytes"] for row in preserved["files"]),
        "filesystem_free_bytes_change": receipt["free_bytes_change"],
        "filesystem_free_bytes_after": receipt["free_bytes_after"], "measurement": receipt["measurement"],
        "source_modes_preserved_as_metadata": True, "archive_modes_recorded_separately": True,
        "scope": "Disposable state for five original cells and one separate recovered cell only. "
                 "Retained captures/archives and removal receipts were rechecked without invoking a "
                 "live-cache-dependent oracle. Original v1 remains partial5/6 with failed-admission history; "
                 "no source, binary, milestone, heap or performance qualification changes."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--receipt-sha256", required=True)
    parser.add_argument("--check", action="store_true", help="Verify retained evidence only; do not update status")
    args = parser.parse_args()
    require(sys.platform == "linux", "Linux removed-root absence checks required")
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    cleanup = validate(args.receipt_sha256, status)
    if args.check:
        print(json.dumps({"status": "VERIFIED_CLEANUP_RECEIPT", "receipt_sha256": args.receipt_sha256,
                          "status_written": False, "removed_directories": 66}))
        return
    expected = deepcopy(status)
    aggregate = status["post_checkpoint_prototypes"]["normalizer_fresh_newcomer_attachment"]["capacity_recovery"]
    require("cache_cleanup" not in aggregate or aggregate["cache_cleanup"] == cleanup, "existing cleanup differs")
    aggregate["cache_cleanup"] = cleanup
    expected["post_checkpoint_prototypes"]["normalizer_fresh_newcomer_attachment"]["capacity_recovery"]["cache_cleanup"] = cleanup
    require(status == expected, "unrelated source/package/milestone status changed")
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="\n", dir=proof.STATUS.parent,
                                    prefix=".SkyWalker-status-", suffix=".tmp", delete=False) as stream:
        temporary = Path(stream.name)
        json.dump(status, stream, indent=2)
        stream.write("\n")
    require(proof.STATUS.read_bytes() == before, "status changed while recording")
    os.replace(temporary, proof.STATUS)
    print(json.dumps({"status": "RECORDED_NEWCOMER_CLEANUP", "original_matrix_status": "PARTIAL_NEWCOMER_EVIDENCE",
                      "milestone_status_changed": False}))


if __name__ == "__main__":
    main()
