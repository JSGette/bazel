"""Record six immutable warm captures; never advance source, binary or M0-M3 status."""
import argparse
import datetime
from pathlib import Path

import capture_normalizer_f862_v3 as common
import capture_normalizer_warm_f862_v1 as warm

# Already completed captures are pinned now. The sixth is supplied only after it is captured.
CAPTURE_SHAS = {
    "upstream-minimal": "966184c6c460a55f31072e3822ab3cced2dc8b0f3d106ef27afe0535aa79b6cf",
    "upstream-toplevel": "0cbd4303712dedfac530338303fa94d5469b6463fc3927028b215b23176d2f1a",
    "candidate-minimal": "d43942315f74ec927d9413aa39f463732ef6b16f34ea3bce81686d804e3d6f3d",
    "candidate-toplevel": "cbaef28645bb404832189b300e4e367d85c19d2aeb11f495b9fb03956dfbba66",
    "candidate_action_paging_zero-minimal": "7e4db8b87a23e1a7d21faef37549d5b1243b9efe60a5e78bed24d113b55aa852",
}


def capture_observation(directory, expected_sha, manifest):
    common.require(directory.resolve() == directory and common.sha(directory / "capture.json") == expected_sha,
        "capture identity changed: " + directory.name)
    index = common.read(directory / "capture.json")
    common.require(common.sha(directory / "assessment.json") == index["assessment_sha256"], "capture assessment changed")
    expected = set(index["files"]) | {"capture.json", "assessment.json"}
    actual = {p.relative_to(directory).as_posix() for p in directory.rglob("*") if p.is_file()}
    common.require(actual == expected, "missing or unregistered capture file")
    for name, row in index["files"].items():
        relative = Path(name)
        path = directory / relative
        common.require(not relative.is_absolute() and ".." not in relative.parts
            and path.resolve().is_relative_to(directory) and common.sha(path) == row["sha256"]
            and path.stat().st_size == row["bytes"], "captured bytes changed: " + name)
    assessment = common.read(directory / "assessment.json")
    result = common.read(directory / "run/result.json")
    common.require(assessment["case"] == result["case"] == manifest["case"]
        and assessment["status"] == result["status"]
        and assessment["frozen_bundle_sha256"] == warm.BUNDLE_SHA
        and common.read(directory / "registration" / (manifest["case"] + ".json")) == manifest
        and common.read(directory / "run/manifest.json")["prepared"] == manifest
        and assessment["qualification"] == "M3_HOLD" and assessment["performance_claim"] is False,
        "capture is not bound to this registered case")
    observations = assessment["physical_observations"]
    for phase, observation in observations.items():
        common.require(phase in ("initial", "late-retrieval")
            and common.read(directory / "run" / phase / "physical-artifact-observation.json") == observation,
            "historical physical observation changed")
    artifact = assessment["artifact"]
    if artifact is not None:
        common.require(artifact["file"] == "executables/normalize_cmd", "unexpected captured artifact path")
        copied = index["files"][artifact["file"]]
        common.require(copied["sha256"] == artifact["sha256"] and copied["bytes"] == artifact["bytes"], "artifact proof differs")
    passed = result["status"] == "TOPLEVEL_MATERIALIZATION_CAPABILITY_PASS"
    if passed:
        common.require(result["checks_passed"] and result["inputs_unchanged"] and result["binary_unchanged"]
            and result["baseline_and_bundle_unchanged"] and result["shutdown_returncode"] == 0
            and result["behavior"]["status"] == "PASS" and artifact is not None
            and artifact["sha256"] == manifest["seed_artifact"]["sha256"]
            and artifact["bytes"] == manifest["seed_artifact"]["logical_bytes"], "inconsistent recorded pass")
        initial = observations["initial"]
        common.require(initial["present"] is (manifest["mode"] == "toplevel"), "initial physical observation contradicts mode")
        phases = ("initial", "late-retrieval") if manifest["mode"] == "minimal" else ("initial",)
        common.require(set(observations) == set(phases), "missing or extra materialization phase")
        for phase in phases:
            key = "late_retrieval" if phase == "late-retrieval" else phase
            phase_result = result[key]
            physical = observations[phase]
            oracle = common.read(directory / "run" / phase / "materialization-oracle.json")
            common.require(phase_result["returncode"] == 0 and phase_result["activation"]["status"] == "PASS"
                and phase_result["oracle"] == oracle and oracle["observation"] == physical, "phase proof differs")
            if phase == "initial" and manifest["mode"] == "minimal":
                common.require(physical["kind"] == "absent" and physical["logical_bytes"] == physical["allocated_bytes"] == 0,
                    "minimal initial output was not physically absent")
            else:
                common.require(physical["kind"] == "regular" and physical["present"]
                    and physical["logical_bytes"] == manifest["seed_artifact"]["logical_bytes"], "materialized output differs")
        producer = result["initial"]["oracle"]["execution"]
        common.require(producer["normalizer_disk_cache_links"] == 1
            and producer["producer"]["runner"] == "disk cache hit"
            and producer["producer"]["digest"]["hash"] == manifest["seed_artifact"]["sha256"], "initial exact cache-hit proof differs")
    return {"case": manifest["case"], "arm": manifest["arm"], "mode": manifest["mode"],
        "status": result["status"], "capture": str(directory), "capture_sha256": expected_sha,
        "assessment_sha256": index["assessment_sha256"], "artifact": artifact,
        "physical_observations": observations,
        "initial_invocation_seconds": result.get("initial", {}).get("wall_seconds"),
        "late_retrieval_invocation_seconds": result.get("late_retrieval", {}).get("wall_seconds"),
        "behavior_seconds": result.get("behavior", {}).get("elapsed_seconds"),
        "cache_copy_and_verification": result.get("clone"),
        "paging_activation": result.get("initial", {}).get("activation"),
        "accounting_scope": "Observed costs retained separately; no aggregates, ratios, speedup or economics inference"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--last-capture-sha256", required=True,
        help="Hash of candidate_action_paging_zero-toplevel-capture/capture.json after that capture completes")
    args = parser.parse_args()
    work = Path(__file__).resolve().parent
    registration = work / "results/skywalker-m3-normalizer-warm/f862b1ba-v1"
    frozen = registration / "frozen"
    output = registration / "six-case-materialization-observations.json"
    common.require(not output.exists(), "evidence-only record already exists")
    common.verify_bundle(frozen, warm.BUNDLE_SHA)
    hashes = dict(CAPTURE_SHAS, **{"candidate_action_paging_zero-toplevel": args.last_capture_sha256})
    rows = [capture_observation(registration / (case + "-capture"), hashes[case], common.read(frozen / (case + ".json")))
            for case in warm.CASES]
    seed = common.read(frozen / "provenance/seed-proof.json")
    candidate = common.read(frozen / "provenance/candidate-cold-prepared.json")
    record = {"status": "SIX_CAPTURED_EXECUTABLE_MATERIALIZATION_OBSERVATIONS", "cases": rows,
        "all_registered_cases_pass": all(row["status"] == "TOPLEVEL_MATERIALIZATION_CAPABILITY_PASS" for row in rows),
        "frozen_bundle_sha256": warm.BUNDLE_SHA, "recorder_sha256": common.sha(__file__),
        "recorded_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "validation_candidate": {"revision": candidate["candidate_commit"], "binary": candidate["binary"],
            "sha256": candidate["binary_sha256"], "scope": "Only the immutable f862b1ba validation binary was measured"},
        "packaged_binary_unchanged": {"revision": "a6fbcd6e69804ed2790bc2cd30c59964027ea16c",
            "sha256": "b65c4055f2210ff34bc895a80e084b17fcdb3c61d20775b8e54c140680886da4",
            "promoted_by_this_evidence": False},
        "seed_costs": {key: seed[key] for key in ("seed_wall_seconds", "seed_lifecycle_seconds", "seed_shutdown_seconds", "preparation_seconds")},
        "baseline": seed["baseline"], "qualification": "M3_HOLD", "performance_claim": False,
        "source_checkpoint": "Unchanged; current source and later native publisher work are not validated or promoted by this validation-binary cohort",
        "milestone_status": {key: "INCOMPLETE_UNCHANGED" for key in ("M0", "M1", "M2", "M3")},
        "scope": "One pinned normalizer executable: initial physical absence under minimal, exact regular bytes under toplevel, and separately charged later retrieval/behavior",
        "not_proven": ["Full output closure", "Transient writes or total unnecessary materialization", "Graph or provider reuse",
            "Native publisher compatibility", "Remote-executor behavior", "Paging or storage economics", "Performance or latency improvement",
            "General Bazel compatibility", "Current source checkpoint or packaged-binary advancement", "Any M0-M3 completion"]}
    # All six captures and every copied byte must pass verification before this exclusive write.
    common.dump(output, record)
    print(__import__("json").dumps({"record": str(output), "sha256": common.sha(output),
        "all_registered_cases_pass": record["all_registered_cases_pass"], "qualification": "M3_HOLD"}), flush=True)


if __name__ == "__main__":
    main()
