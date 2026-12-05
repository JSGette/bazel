"""Verify a committed finite runfiles-profile checkpoint; write status only with --record.

Imports and default execution are read-only. All native proof comes from captured JUnit and
the existing committed snapshot/overlay/mirror attestations, never a live output base.
"""

import argparse
from copy import deepcopy
import hashlib
import json
import os
import re
import tempfile

import record_command_disk_action_checkpoint as previous
import update_invocation_status as proof


BASE_SNAPSHOT = "paging216"
BASE_REVISION = "aef210974e8210204cdaa61a9e35bd94887474ff"
BASE_COMMIT_SHA = "df7e4f946dbe0d297c6d2f54051ab0c4bf9ffb9c7c0b35c15ba72e0c7a7261cd"
BASE_ENTRY = "command_disk_graph_action_paging"
ENTRY = "runfiles_admission_profiles"
LATE_READ_FAILURES_SHA = "4bf86e0ecc6e25cb352698e0af6177c00fb082f3dcbc564a074c2a12ccd38f34"
PROFILE_COMPILE_LOG_SHA = "590242a884ed4982eeea803e21cd72dcd0642aca47ab648d377110982c42954b"
PROFILE_COMPILE_MANIFEST_SHA = "bf0f799da19a1073f60af6c9d93e1ef71f67b0d9e6ccb2d2d481355497ea6332"
PROFILE_ONLY_SUMMARY_SHA = "2658f39e57fcac8c288a88bb9106d2998ef6e26c04bc1da536085bf1447a7449"
PAGER_COMPILE_LOG_SHA = "96617327042d3d1c37ac045cc686da34404292d9f62c2fcdf1ecaa0835239d41"
PAGER_COMPILE_MANIFEST_SHA = "cdfbc24dbadd1ea147f4d0bc7c6871891319b406ea1ce79599492353ea545b70"
PAGER_PARTIAL_SUMMARY_SHA = "b20d94df91f325a2c86b0f785fe20e03b8daf73c9154b0a6eec49a15ee2e44e7"
FIXTURE_LOG_SHA = "f0d29c9ec332b1f382f51a465a6f202cfa1194b380950e103bd5618798b8acce"
FIXTURE_MANIFEST_SHA = "6490001ef12eb5bc36cdb03b85c1968ff78a2982ef6b1fb14b5827ecf5612992"
FIXTURE_SUMMARY_SHA = "60d32e84cd8a5ec08b6b08e3b6a7c73c731ca2c7e7694811b0dff57405e8df65"
DEPENDENCY_LOG_SHA = "030149eb6d4081ef9fa42720899398e2a820b59a5a83d46341a55b05c529cbf3"
DEPENDENCY_MANIFEST_SHA = "c9372e51088de1ddac2211111682cc8648f368c2afb45b3664a8ab32557d7873"
FIXTURE_TARGETS = {
    "lib/skywalker/SkyWalkerActionValuePagerTest": (48, 0, 0),
    "lib/skywalker/SkyWalkerRunfilesValuePagerTest": (13, 1, 1),
    "lib/skywalker/RunfilesAdmissionProfileTest": (6, 0, 0),
    "lib/skywalker/NativeRunfilesValueCodecTest": (31, 0, 0),
    "lib/skywalker/NativeRunfilesIdentityAdapterTest": (50, 0, 0),
    "lib/buildtool/SkyWalkerActionPagingIntegrationTest": (16, 0, 0),
    "lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest": (3, 0, 0),
    "lib/buildtool/SkyWalkerRunfilesProfileIntegrationTest": (7, 1, 1),
}
FIXTURE_FAILURES = {
    ("com.google.devtools.build.lib.skywalker.SkyWalkerRunfilesValuePagerTest",
     "wideSqliteRestores1928NativeInputsAfterProducerAndOriginalClosureGc"): 1,
    ("com.google.devtools.build.lib.buildtool.SkyWalkerRunfilesProfileIntegrationTest",
     "disabledDefaultPreservesWideAuthorityUntilExplicitRetirementAllowsNewProfile"): 1,
}
ADDED_TARGETS = {
    "lib/skywalker/RunfilesAdmissionProfileTest",
    "lib/buildtool/SkyWalkerRunfilesProfileIntegrationTest",
}
REQUIRED_METHODS = {
    "com.google.devtools.build.skyframe.MutableValueReadBridgeTest": (
        "sequentialLateReadsNeedNoGlobalRegistryDrainOrForcedGc",
        "readFromReadinessCallbackReusesCellBeforeRegistryWorkerRetiresIt",
    ),
    "com.google.devtools.build.lib.skywalker.BoundedOpaqueGraphCodecTest": (
        "preparedOwnershipTransfersAndRetiresExactlyOnceBeforeRefund",
        "discardDetachesNativeAliasBeforeRefundAndCallbacksCanReenter",
        "foreignOwnerAndMalformedSlotCannotRetireAnAuthenticatedRecord",
        "failedPreparationKeepsOneChargedTicketForTerminalCleanup",
        "sharedSlotOwnershipCountHasFiniteExistingKeyCapacityBound",
    ),
    "com.google.devtools.build.skyframe.DiskBackedProcessableGraphTest": (
        "opaqueSqlRowRetainsOriginalUntilFinalRemoval",
        "opaqueIdenticalValueInTwoSqlRowsSurvivesFirstRemoval",
        "opaqueEqualButDistinctSqlValuesRetireIndependently",
        "opaqueSqlSlotReuseRejectsRetiredDescriptor",
        "opaqueSuccessfulReplacementAndEqualityPruningKeepOneSqlOwner",
        "opaqueSqlReplacementRetiresOldOwnerEvenAfterPostCommitFailure",
        "opaquePreCommitRollbackKeepsOldSqlOwnerAndRefundsNewTicket",
    ),
    "com.google.devtools.build.lib.skywalker.RunfilesAdmissionProfileTest": (
        "tinyPreservesExistingAdmissionAndAccounting",
        "wideReservesOneWholeOperationWithoutChangingRecordOrRetryLimits",
        "fewPartitionsWithManyAliasesAreChargedOnBothPageAndSurvivingSlot",
        "finiteCountCapsDoNotSilentlyPromiseCartesianMaximumFitsRetainedLedger",
        "profileSelectionAndCanonicalBindingAreExact",
        "chargeArithmeticRejectsNegativeOversizedAndOverflowingDimensions",
    ),
    "com.google.devtools.build.lib.buildtool.SkyWalkerRunfilesProfileIntegrationTest": (
        "defaultTinyProfileDoesNotEnableRichPaging",
        "unknownProfileFailsBeforeOpeningStoreOrLoadingTarget",
        "nondefaultProfileRequiresExplicitRichPaging",
        "wideProfileRejectsRootOneByteBelowItsAdmissionBeforeOpeningStore",
        "enabledDefaultTinyProfilePreservesItsOriginalRootAdmission",
        "explicitWideProfilePublishesNativeShapeBeyondTinyAndRetiresAuthority",
        "disabledDefaultPreservesWideAuthorityUntilExplicitRetirementAllowsNewProfile",
    ),
    "com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapterTest": (
        "widePhysicalRecordRestores1928InputsAndDeepAliasesAfterOriginalGc",
        "wideChargesActualPageAndWeakSlotEdgesAndKeepsThemAfterPageRetirement",
        "tinyAdmissionStillRejectsWideShapesWithoutAnyRetainedDebt",
        "profileMismatchCannotReuseCodecBytesDescriptorOrConstructorAdmission",
        "wideDepthAndFileCapsAreExactAndLongPathsStillFailWithoutAdmission",
        "successfulComponentMaximaSurviveLaterSmallerPublicationWithoutKeepingItsInputs",
        "postPublicationDiagnosticFailureKeepsInstalledOwnersChargedUntilClose",
        "postRestoreSlotInstallationFailureKeepsInstalledOwnerChargedUntilClose",
    ),
    "com.google.devtools.build.lib.skywalker.NativeRunfilesValueCodecTest": (
        "wideCodecMeasuresActualLargeSerializationAndPreservesDeepDagIdentity",
        "explicitTinyProfileMatchesDefaultAndProfilesCannotReadEachOthersRecords",
        "wideProfileStillRejectsUnknownMetadataAndExcessiveDeclaredLimits",
        "wideRecordCeilingIsExactWhileLegacyTinyConstructorRemainsCompatible",
    ),
    "com.google.devtools.build.lib.skywalker.SkyWalkerRunfilesValuePagerTest": (
        "wideSqliteRestores1928NativeInputsAfterProducerAndOriginalClosureGc",
        "pendingPublicationTicketsAreFiniteAndRetirementRefundsWaitingWork",
    ),
}
REQUIRED_EXECUTED = {
    (classname, method)
    for classname, methods in REQUIRED_METHODS.items()
    for method in methods
}
REQUIRED_EXECUTED.update(
    ("com.google.devtools.build.skyframe.DiskBackedProcessableGraphTest",
     method + "[commitBeforeThrowing=" + mode + "]")
    for method in (
        "opaqueAmbiguousReplacementCommitRetainsBoundedOwners",
        "opaqueAmbiguousRemovalRetainsOriginalUntilTerminalCleanup",
    )
    for mode in ("false", "true")
)


def canonical_sha(value):
    return hashlib.sha256(
        json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
        .encode("utf-8")
    ).hexdigest()


def expected_targets():
    """Extend the exact sealed 216 target union; a same-size substitute cannot qualify."""
    path = proof.EVIDENCE / (BASE_SNAPSHOT + "-commit.json")
    proof.require(proof.digest(path) == BASE_COMMIT_SHA, "Baseline commit attestation changed")
    commit = proof.read_json(path)
    proof.require(commit.get("revision") == BASE_REVISION, "Baseline revision differs")
    targets = set()
    for label, pin in commit["validation"].items():
        summary_path = proof.child(proof.EVIDENCE, label + "/summary.json")
        proof.require(proof.digest(summary_path) == pin["summary_sha256"],
                      "Baseline target membership attestation changed")
        summary = proof.read_json(summary_path)
        proof.require(summary.get("snapshot") == label, "Baseline summary label differs")
        rows = summary["targets"]
        names = {row["target"] for row in rows}
        proof.require(len(names) == len(rows), "Duplicate baseline target")
        targets.update(names)
    proof.require(len(targets) == 117 and not targets & ADDED_TARGETS,
                  "Baseline target union differs")
    return targets | ADDED_TARGETS


def validate_required_execution(cases, skipped):
    previous.validate_required_execution(cases, skipped)
    missing = REQUIRED_EXECUTED - (cases - skipped)
    proof.require(not missing,
                  "Required profile/opaque assertions did not execute successfully: "
                  + repr(sorted(missing)))


def validate_campaign(targets, expected, cases, skipped, native_log):
    proof.require(len(expected) == 119 and targets == expected,
                  "Full native checkpoint must contain the exact 119 registered targets")
    proof.require("Build completed successfully" in native_log
                  and re.search(r"\b119 tests pass\b", native_log) is not None,
                  "Full 119-target native log did not pass")
    validate_required_execution(cases, skipped)


def validate_preserved_failures():
    """Retain actual 214/215 failure proof; do not invent a failure for this new checkpoint."""
    failed = proof.EVIDENCE / "paging214-focused-native.log"
    retirement = proof.EVIDENCE / "paging215-focused-native.log"
    proof.require(proof.digest(failed) == previous.FAILED_LOG_SHA,
                  "Preserved 214 failure log changed")
    proof.require(proof.digest(retirement) == previous.RETIREMENT_LOG_SHA,
                  "Preserved 215 failure log changed")
    for label, sha, targets, failures, skips in (
        ("paging214-focused-failed", previous.FAILED_SUMMARY_SHA,
         previous.FAILED_TARGETS, previous.FAILED_IDENTITIES, 0),
        ("paging214-store-focused", previous.STORE_SUMMARY_SHA,
         previous.STORE_TARGETS, {}, 0),
        ("paging215-focused-failed", previous.RETIREMENT_SUMMARY_SHA,
         previous.RETIREMENT_TARGETS, previous.RETIREMENT_FAILURES, 0),
        ("paging215-focused-regression", previous.RETIREMENT_REGRESSION_SHA,
         previous.RETIREMENT_REGRESSION_TARGETS, {}, 6),
    ):
        previous.validate_preserved_capture(
            proof.EVIDENCE / label, sha, targets, failures, expected_skips=skips)
    compile_log = proof.EVIDENCE / "paging218-focused-native.log"
    compile_manifest = proof.WORK / "build-snapshots/paging218/candidate-snapshot.json"
    proof.require(proof.digest(compile_log) == PROFILE_COMPILE_LOG_SHA
                  and proof.digest(compile_manifest) == PROFILE_COMPILE_MANIFEST_SHA,
                  "Preserved 218 compile evidence changed")
    text = compile_log.read_text(encoding="utf-8")
    proof.require("non-static method checkMappingCache(MappingCache,RunfilesTreeImpl)"
                  " cannot be referenced from a static context" in text
                  and "1 test passes, 1 fails to build, and 6 were skipped" in text,
                  "Preserved 218 compile outcome differs")
    previous.validate_preserved_capture(
        proof.EVIDENCE / "paging218-profile-only", PROFILE_ONLY_SUMMARY_SHA,
        {"lib/skywalker/RunfilesAdmissionProfileTest": (6, 0, 0)}, {}, expected_skips=0)
    pager_log = proof.EVIDENCE / "paging219-focused-native.log"
    pager_manifest = proof.WORK / "build-snapshots/paging219/candidate-snapshot.json"
    proof.require(proof.digest(pager_log) == PAGER_COMPILE_LOG_SHA
                  and proof.digest(pager_manifest) == PAGER_COMPILE_MANIFEST_SHA,
                  "Preserved 219 compile evidence changed")
    text = pager_log.read_text(encoding="utf-8")
    proof.require("variable retiring is already defined in method finishRetirement" in text
                  and "2 tests pass, 1 fails to build, and 5 were skipped" in text,
                  "Preserved 219 compile outcome differs")
    previous.validate_preserved_capture(
        proof.EVIDENCE / "paging219-partial", PAGER_PARTIAL_SUMMARY_SHA,
        {"lib/skywalker/RunfilesAdmissionProfileTest": (6, 0, 0),
         "lib/skywalker/NativeRunfilesValueCodecTest": (31, 0, 0)}, {}, expected_skips=0)
    for snapshot, expected_log, expected_manifest in (
        ("paging220", FIXTURE_LOG_SHA, FIXTURE_MANIFEST_SHA),
        ("paging221", DEPENDENCY_LOG_SHA, DEPENDENCY_MANIFEST_SHA),
    ):
        proof.require(proof.digest(proof.EVIDENCE / (snapshot + "-focused-native.log")) == expected_log
                      and proof.digest(proof.WORK / "build-snapshots" / snapshot / "candidate-snapshot.json")
                      == expected_manifest, "Preserved " + snapshot + " failure evidence changed")
    previous.validate_preserved_capture(
        proof.EVIDENCE / "paging220-focused-failed", FIXTURE_SUMMARY_SHA,
        FIXTURE_TARGETS, FIXTURE_FAILURES, expected_skips=0)
    dependency_text = (proof.EVIDENCE / "paging221-focused-native.log").read_text(encoding="utf-8")
    proof.require("BuildRequestOptions from an indirect dependency" in dependency_text
                  and "Executed 0 out of 2 tests: 1 fails to build and 1 was skipped." in dependency_text,
                  "Preserved 221 compile outcome differs")


def validate_late_read_failures():
    path = proof.WORK / "paging225-late-read-failures.json"
    proof.require(proof.digest(path) == LATE_READ_FAILURES_SHA,
                  "Preserved late-read failure registration changed")
    recorded = proof.read_json(path)
    for row in recorded["captures"]:
        previous.validate_preserved_capture(
            proof.child(proof.EVIDENCE, row["label"]), row["summary_sha256"],
            {target: tuple(counts) for target, counts in row["targets"].items()},
            {(classname, method): count for classname, method, count in row["failures"]},
            expected_skips=row["skipped"])
    for row in recorded["attempts"]:
        for field in ("log", "manifest"):
            proof.require(proof.digest(proof.child(proof.WORK, row[field])) == row[field + "_sha256"],
                          "Preserved late-read native attempt changed")
    return {"registration": proof.link(path), "registration_sha256": LATE_READ_FAILURES_SHA,
            "attempts": recorded["attempts"], "final_fix": recorded["final_fix"]}


def build_entry(snapshot):
    proof.require(__debug__, "Ordinary Python required")
    proof.require(re.fullmatch(r"paging[0-9]+", snapshot) is not None,
                  "Invalid snapshot label")
    commit, provenance = proof.validate_snapshot(snapshot)
    proof.require(commit["revision"] != BASE_REVISION, "New profile source was not committed")
    runs, cases, skips, targets = [], set(), set(), set()
    for label in commit["validation"]:
        run, identities, skipped, names = proof.validate_run(label, commit)
        proof.require(run["evidence_kind"] == "bazel_junit", "Native proof must be native JUnit")
        runs.append(run)
        cases.update(identities)
        skips.update(skipped)
        targets.update(names)
    log = proof.EVIDENCE / (snapshot + "-all-native.log")
    validate_campaign(targets, expected_targets(), cases, skips, log.read_text(encoding="utf-8"))
    validate_preserved_failures()
    late_read_failures = validate_late_read_failures()
    return {
        "status": "FINITE_RUNFILES_PROFILES_AND_OPAQUE_VALUE_ROW_OWNERSHIP_NATIVE_PASS",
        "snapshot": snapshot,
        "source_revision": commit["revision"],
        "source_committed": True,
        "provenance": provenance,
        "native_runs": runs,
        "native_unique_cases": len(cases),
        "native_passed_cases": len(cases - skips),
        "native_skipped_cases": len(skips),
        "native_targets": len(targets),
        "required_executed_cases": len(REQUIRED_EXECUTED | previous.REQUIRED_EXECUTED),
        "native_log": proof.link(log),
        "native_log_sha256": proof.digest(log),
        "prior_source_entry": BASE_ENTRY,
        "prior_source_snapshot": BASE_SNAPSHOT,
        "prior_source_revision": BASE_REVISION,
        "preserved_failed_snapshots": ["paging214", "paging215", "paging218", "paging219", "paging220", "paging221", "paging222", "paging223", "paging224"],
        "preserved_late_read_fixture_attempts": late_read_failures,
        "preserved_profile_compile_failure": {
            "snapshot": "paging218",
            "log": proof.link(proof.EVIDENCE / "paging218-focused-native.log"),
            "log_sha256": PROFILE_COMPILE_LOG_SHA,
            "manifest": proof.link(proof.WORK / "build-snapshots/paging218/candidate-snapshot.json"),
            "manifest_sha256": PROFILE_COMPILE_MANIFEST_SHA,
            "profile_only_summary": proof.link(proof.EVIDENCE / "paging218-profile-only/summary.json"),
            "profile_only_summary_sha256": PROFILE_ONLY_SUMMARY_SHA,
            "executed_target": "lib/skywalker/RunfilesAdmissionProfileTest",
            "executed_passing_cases": 6,
            "unexecuted_targets": 7,
            "observation": "Only profile algebra executed: six cases passed. Adapter compilation failed because static rebuildTree called instance checkMappingCache; one target failed to build and six reported NO STATUS. No stale XML or unexecuted assertions are credited.",
        },
        "preserved_pager_compile_failure": {
            "snapshot": "paging219",
            "log": proof.link(proof.EVIDENCE / "paging219-focused-native.log"),
            "log_sha256": PAGER_COMPILE_LOG_SHA,
            "manifest": proof.link(proof.WORK / "build-snapshots/paging219/candidate-snapshot.json"),
            "manifest_sha256": PAGER_COMPILE_MANIFEST_SHA,
            "partial_summary": proof.link(proof.EVIDENCE / "paging219-partial/summary.json"),
            "partial_summary_sha256": PAGER_PARTIAL_SUMMARY_SHA,
            "freshly_executed_passing_cases": 31,
            "cached_passing_cases": 6,
            "unexecuted_targets": 6,
            "observation": "Codec31 executed PASS and profile6 were cached PASS. Pager fixture compilation failed because its parameter and catch variable were both named retiring; one target failed to build and five reported NO STATUS. Other assertions are not credited.",
        },
        "preserved_profile_fixture_failures": {
            "snapshot": "paging220",
            "log": proof.link(proof.EVIDENCE / "paging220-focused-native.log"),
            "log_sha256": FIXTURE_LOG_SHA,
            "manifest_sha256": FIXTURE_MANIFEST_SHA,
            "summary": proof.link(proof.EVIDENCE / "paging220-focused-failed/summary.json"),
            "summary_sha256": FIXTURE_SUMMARY_SHA,
            "targets": 8, "cases": 174, "failed_cases": 2,
            "observation": "The real producer orders runfiles lexicographically, while the large SQLite fixture expected numeric path order. The profile lifecycle fixture reset all test options, dropping its bazel_tools repository override. Both failed assertions and all other captured results remain preserved.",
        },
        "preserved_profile_dependency_failure": {
            "snapshot": "paging221",
            "log": proof.link(proof.EVIDENCE / "paging221-focused-native.log"),
            "log_sha256": DEPENDENCY_LOG_SHA,
            "manifest_sha256": DEPENDENCY_MANIFEST_SHA,
            "executed_cases": 0,
            "junit_capture": None,
            "observation": "The strengthened default-profile assertion required a direct build_request_options test dependency. Compilation failed before either requested target executed; no stale JUnit is credited.",
        },
        "implemented": [
            "The default tiny-v1 profile keeps its finite structural limits and original 192MiB root admission. The explicit wide-census-v1 profile binds its dimensions and checked accounting into codec and authority identities.",
            "Wide admission reserves 192MiB for retained authority state and 636MiB per authority operation, plus the separately charged pager copies; it requires an explicit shared root of at least 1GiB. High-alias child vectors are charged on both pages and surviving weak slots.",
            "Native tests require a real shape above the tiny file limit, exact output, durable rich publication, explicit authority retirement, rejection before initialization, and same-root cross-command profile fencing.",
            "The large finite native fixture requires 1928 inputs, deep shared aliases, physical encoded-record restoration after original collection, actual serialization/traversal counters, exact limit failures and cross-profile rejection.",
            "A separate standalone native pager fixture publishes a reconstructed RunfilesTreeAction result to real SQLite, independently inspects stored rows, collects original inputs and restores all 1928 input paths/digests/sizes plus proxy digest and shared aliases asynchronously. It requires zero remaining cleanup and budget ownership.",
            "Opaque values have exact SQL-row ownership: successful final removal releases originals, shared exact identities survive one row removal, distinct equal values remain distinct, stale reused slots fail, and uncertain commits retain bounded decodable ownership until terminal cleanup.",
        ],
        "limits": [
            "This is a finite same-runtime runfiles admission profile, not arbitrary native/provider closure or semantic graph persistence across processes.",
            "The wide profile does not raise the 4MiB record limit, four concurrent attempt limit or 65 reconstruction-pass bound. Independent count maxima need not fit simultaneously; retained or workspace exhaustion must refuse admission.",
            "Native JUnit fixtures and their scalar counters do not establish full wide-workload paging coverage, transitive native/JDBC heap bounds, a memory plateau or performance economics.",
            "Rich runfiles paging remains incompatible with the command disk graph. Its opaque keys/metadata remain command-owned, and opaque value ownership is not value serialization.",
            "Previous workload and binary results remain attached to their original executables. This source proof does not promote a packaged or validation binary, nor close M0-M3 qualification.",
        ],
        "qualification": "M0_M3_INCOMPLETE",
        "performance_claim": False,
        "whole_heap_qualified": False,
        "wide_workload_paging_qualified": False,
    }


def amended_status(status, entry):
    prior = status["post_checkpoint_prototypes"][BASE_ENTRY]
    proof.require(prior.get("snapshot") == BASE_SNAPSHOT
                  and prior.get("source_revision") == BASE_REVISION
                  and prior.get("native_targets") == 117,
                  "Existing 216 source entry differs")
    proof.require(status.get("latest_source_revision") in (BASE_REVISION, entry["source_revision"]),
                  "Another source checkpoint was recorded; refusing to overwrite it")
    entry = deepcopy(entry)
    entry["prior_source_entry_sha256"] = canonical_sha(prior)
    existing = status["post_checkpoint_prototypes"].get(ENTRY)
    proof.require(existing is None or existing == entry, "Existing profile entry differs")
    result = deepcopy(status)
    result["post_checkpoint_prototypes"][ENTRY] = entry
    result["latest_source_revision"] = entry["source_revision"]
    result["source_state"] = (
        f"Source {entry['source_revision']} is immutable {entry['snapshot']}: "
        f"{entry['native_passed_cases']} native cases passed and "
        f"{entry['native_skipped_cases']} skipped across 119 targets. "
        "Finite runfiles profiles and exact opaque value-row ownership pass native fixtures; "
        "wide-workload paging coverage, complete graph closure and native heap bounds remain unproved."
    )
    result["latest_evidence"]["latest_source_commit"] = entry["provenance"]["commit"]
    result["latest_evidence"]["latest_source_incremental_runs"] = [
        run["summary"] for run in entry["native_runs"]]
    result["validation_totals"].update(
        latest_incremental_source_unique_cases=entry["native_unique_cases"],
        latest_incremental_source_executed_cases=entry["native_passed_cases"],
        latest_incremental_source_skipped_cases=entry["native_skipped_cases"],
        latest_full_native_targets=119,
    )
    return result


def write_status(before, after):
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", newline="\n", dir=proof.STATUS.parent,
            prefix=".SkyWalker-profile-status-", suffix=".tmp", delete=False,
        ) as stream:
            temporary = proof.Path(stream.name)
            json.dump(after, stream, indent=2)
            stream.write("\n")
        proof.require(proof.STATUS.read_bytes() == before, "Status changed during verification")
        os.replace(temporary, proof.STATUS)
    finally:
        if temporary is not None and temporary.exists():
            temporary.unlink()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot")
    parser.add_argument("--record", action="store_true")
    args = parser.parse_args(argv)
    entry = build_entry(args.snapshot)
    before = proof.STATUS.read_bytes()
    after = amended_status(json.loads(before), entry)
    if args.record:
        write_status(before, after)
    print(json.dumps({
        "snapshot": entry["snapshot"], "revision": entry["source_revision"],
        "passed": entry["native_passed_cases"], "skipped": entry["native_skipped_cases"],
        "targets": entry["native_targets"], "recorded": args.record,
        "qualification": "M0_M3_INCOMPLETE",
    }))


if __name__ == "__main__":
    main()
