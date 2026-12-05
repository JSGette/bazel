"""Attach the sealed wide-survey cleanup receipt; never replay deleted build roots."""
from copy import deepcopy
import json
import os
from pathlib import Path
import stat
import sys
import tempfile

import capture_normalizer_f862_v3 as common
import update_invocation_status as proof

NAME = "1cf3e1eb-survey-v1"
PINS = {
    "receipt.json": "b879313ca4a1244479387de5a751ee0a2b2761cbbeb6123dd7c203fd7ac1465a",
    "plan.json": "2377dc75b98495a06c73d4c25827fd4684e02d6304640216ca6ec295150eab88",
    "preservation.json": "134dfdbb1ae80267f2b91fadfaacce258e6663375d2221a146b4788885b1a6d5",
}
CAPTURE_SHA = "92864fe05f4739b519fe4cc4b32cd1f119eaa040e475deb460227919aabf8bd3"
ASSESSMENT_SHA = "0d6617bd2cb392083bbe5f216090e75ebe98a65b0feefd17471a804116a22a98"


def validate():
    evidence = proof.WORK / "results/skywalker-m3-wide-three" / NAME
    directory = evidence / "cache-cleanup-v2"
    for name, digest in PINS.items():
        proof.require(common.sha(directory / name) == digest, "cleanup receipt changed: " + name)
    receipt, plan, preserved = (proof.read_json(directory / name)
                               for name in ("receipt.json", "plan.json", "preservation.json"))
    root = Path("/home/jgett/skywalker-m3-wide-20261114") / NAME / "candidate_action_paging_zero"
    targets = [str(root / name) for name in ("base", "user", "repo-cache", "repo-contents", "disk-cache", "tmp")]
    proof.require(receipt["status"] == "COMPLETE" and receipt["removed"] == plan["targets"] == targets
                  and receipt["plan_sha256"] == PINS["plan.json"]
                  and receipt["preservation_sha256"] == PINS["preservation.json"]
                  and preserved["status"] == "SEALED", "cleanup is not the fixed completed plan")
    for i, target in enumerate(targets, 1):
        removal = proof.read_json(directory / f"removed-{i:02d}.json")
        proof.require(removal["path"] == target and not os.path.lexists(target),
                      "disposable root is no longer absent")
    originals = {row["relative"]: row for row in plan["additional_native_evidence"]}
    proof.require(len(preserved["files"]) == len(originals) == 11, "native archive inventory differs")
    for row in preserved["files"]:
        original = originals.pop(row["relative"])
        proof.require(all(row[key] == value for key, value in original.items())
                      and row["archive_relative"] == "native-evidence/" + row["relative"],
                      "native archive provenance differs")
        path = proof.child(directory, row["archive_relative"])
        proof.require(path.stat().st_size == row["bytes"] and common.sha(path) == row["sha256"]
                      and stat.S_IMODE(path.stat().st_mode) == row["archive_mode"], "native archive changed")
    capture = evidence / "candidate_action_paging_zero-capture"
    proof.require(common.sha(capture / "capture.json") == CAPTURE_SHA
                  and common.sha(capture / "assessment.json") == ASSESSMENT_SHA, "sealed survey evidence changed")
    index = proof.read_json(capture / "capture.json")
    proof.require(len(index["files"]) == plan["proofs"]["retained_files"] == 32
                  and sum(row["bytes"] for row in index["files"].values()) == 4636453373,
                  "survey capture inventory differs")
    # Stream preserved evidence only. Do not import or invoke the historical
    # capture/oracle whose original output base was deliberately removed.
    for name, row in index["files"].items():
        path = proof.child(capture, name)
        proof.require(path.stat().st_size == row["bytes"] and common.sha(path) == row["sha256"],
                      "preserved survey evidence changed")
    assessment = proof.read_json(capture / "assessment.json")
    proof.require(assessment["status"] == "DIAGNOSTIC_OR_CAPABILITY_FAILED", "incomplete survey status changed")
    return {
        "status": "COMPLETE", "receipt": proof.link(directory / "receipt.json"),
        "receipt_sha256": PINS["receipt.json"], "plan": proof.link(directory / "plan.json"),
        "plan_sha256": PINS["plan.json"], "preservation": proof.link(directory / "preservation.json"),
        "preservation_sha256": PINS["preservation.json"], "removed": targets,
        "filesystem_free_bytes_change": receipt["free_bytes_change"],
        "filesystem_free_bytes_after": receipt["free_bytes_after"],
        "measurement": receipt["measurement"], "retained_capture_files": 32,
        "retained_capture_bytes": 4636453373, "additional_native_archive_files": 11,
        "source_permission_bits_preserved_as_metadata": True,
        "archive_permission_bits_recorded_separately": True,
        "prior_cleanup_attempt": plan["preserved_v1_attempt"],
        "scope": "Only six named old wide-survey state directories were removed. Original survey "
                 "remains incomplete; three exact output artifacts and sealed evidence remain. "
                 "No historical helper replay, current source/binary or milestone promotion.",
    }


def main():
    proof.require(sys.platform == "linux", "Linux original-root absence checks required")
    entry = validate()
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    protected = deepcopy(status)
    existing = status["post_checkpoint_prototypes"]["wide_runfiles_shape_survey_attempts"][NAME]
    proof.require(existing["status"] == "RUNFILES_CENSUS_INCOMPLETE"
                  and existing["capture_sha256"] == CAPTURE_SHA
                  and existing["assessment_sha256"] == ASSESSMENT_SHA, "existing survey status differs")
    existing["cache_cleanup"] = entry
    expected = deepcopy(protected)
    expected["post_checkpoint_prototypes"]["wide_runfiles_shape_survey_attempts"][NAME]["cache_cleanup"] = entry
    proof.require(status == expected, "unrelated status changed")
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="\n", dir=proof.STATUS.parent,
                                    prefix=".SkyWalker-status-", suffix=".tmp", delete=False) as stream:
        temporary = Path(stream.name)
        json.dump(status, stream, indent=2)
        stream.write("\n")
    proof.require(proof.STATUS.read_bytes() == before, "status changed while recording")
    os.replace(temporary, proof.STATUS)
    print(json.dumps({"status": "RECORDED_CLEANUP_RECEIPT", "survey_status": existing["status"],
                      "milestone_status_changed": False}))


if __name__ == "__main__":
    main()
