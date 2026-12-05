"""Attach the sealed wide-survey cleanup receipt; never replay deleted build roots."""
from copy import deepcopy
import argparse
import hashlib
import json
import os
from pathlib import Path
import stat
import sys
import tempfile

import capture_normalizer_f862_v3 as common
import update_invocation_status as proof

NAME = "3ca6bfa8-survey-v1"
PINS = {
    "receipt.json": "d29e3cf9d459ef472d0a880403a8f6d99dbe2c41d23ea2b7b86e387f0c57efca",
    "plan.json": "36e002914f2c650f2aae9766a9221c9cd91a3b0a0b87afc19b57c847cc982a74",
    "preservation.json": "d821b2f8da604c7755bb7d14442b8ad650e0578439e53655a1bc1904d2f5f334",
}
CAPTURE_SHA = "78f10456c11ac8ae281f82c93dc1af833fcacf17aeb91483fbdd745c89cfc86f"
ASSESSMENT_SHA = "ddb959db058029533f508710729cefffcb7ee97b24cf16794829cdc41a44fd24"


def validate():
    evidence = proof.WORK / "results/skywalker-m3-wide-three" / NAME
    directory = evidence / "cache-cleanup-v1"
    for name, digest in PINS.items():
        proof.require(common.sha(directory / name) == digest, "cleanup receipt changed: " + name)
    receipt, plan, preserved = (proof.read_json(directory / name)
                               for name in ("receipt.json", "plan.json", "preservation.json"))
    archived = directory / 'recorded-incomplete-entry.json'
    proof.require(common.sha(archived) == receipt['recorded_entry_archive_sha256']
                  == '253e8a8e3971d37462190183698adf2895c395d3367c884a1873de1baedb607c',
                  'recorded incomplete entry archive changed')
    archived_entry = proof.read_json(archived)
    proof.require(hashlib.sha256(json.dumps(archived_entry, sort_keys=True,
                  separators=(',', ':')).encode()).hexdigest() == receipt['recorded_entry_sha256']
                  == plan['recorded_incomplete_entry_sha256']
                  == '2f82b793f1feafcee2a19664bd9e3cbee12a0acbb73d867e44556a64332d874f',
                  'archived incomplete status binding differs')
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
                  and sum(row["bytes"] for row in index["files"].values()) == 4636324880,
                  "survey capture inventory differs")
    # Stream preserved evidence only. Do not import or invoke the historical
    # capture/oracle whose original output base was deliberately removed.
    for name, row in index["files"].items():
        path = proof.child(capture, name)
        proof.require(path.stat().st_size == row["bytes"] and common.sha(path) == row["sha256"],
                      "preserved survey evidence changed")
    assessment = proof.read_json(capture / "assessment.json")
    proof.require(assessment["status"] == "DIAGNOSTIC_OR_CAPABILITY_FAILED", "incomplete survey status changed")
    summary = assessment['runfiles_shape_survey']['summary']
    proof.require(summary['eligible'] == 23 and summary['records'] == summary['complete'] == 22
                  and summary['budget_skipped'] == 1
                  and all(summary[field] == 0 for field in ('truncated', 'concurrency_skipped',
                                                             'record_limit_skipped'))
                  and archived_entry['runfiles_shape_survey'] == assessment['runfiles_shape_survey']
                  and archived_entry['exact_three_upstream_output_bytes'] is True,
                  'recorded census failure or output evidence differs')
    return {
        "status": "COMPLETE", "receipt": proof.link(directory / "receipt.json"),
        "receipt_sha256": PINS["receipt.json"], "plan": proof.link(directory / "plan.json"),
        "plan_sha256": PINS["plan.json"], "preservation": proof.link(directory / "preservation.json"),
        "preservation_sha256": PINS["preservation.json"], "removed": targets,
        "filesystem_free_bytes_change": receipt["free_bytes_change"],
        "filesystem_free_bytes_after": receipt["free_bytes_after"],
        "measurement": receipt["measurement"], "retained_capture_files": 32,
        "retained_capture_bytes": 4636324880, "additional_native_archive_files": 11,
        "source_permission_bits_preserved_as_metadata": True,
        "archive_permission_bits_recorded_separately": True,
        "recorded_entry_sha256": receipt["recorded_entry_sha256"],
        "scope": "Only six named old wide-survey state directories were removed. Original survey "
                 "remains incomplete; three exact output artifacts and sealed evidence remain. "
                 "No historical helper replay, current source/binary or milestone promotion.",
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    proof.require(sys.platform == "linux", "Linux original-root absence checks required")
    entry = validate()
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    protected = deepcopy(status)
    existing = status["post_checkpoint_prototypes"]["wide_runfiles_shape_survey_attempts"][NAME]
    proof.require(existing["status"] == "RUNFILES_CENSUS_INCOMPLETE"
                  and existing["capture_sha256"] == CAPTURE_SHA
                  and existing["assessment_sha256"] == ASSESSMENT_SHA, "existing survey status differs")
    proof.require('cache_cleanup' not in existing and hashlib.sha256(json.dumps(existing,
                  sort_keys=True, separators=(',', ':')).encode()).hexdigest()
                  == entry['recorded_entry_sha256'], 'original survey entry changed')
    if not args.record:
        print(json.dumps({'status': 'VERIFIED_CLEANUP_RECEIPT_NOT_RECORDED',
                          'receipt_sha256': PINS['receipt.json']}))
        return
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
