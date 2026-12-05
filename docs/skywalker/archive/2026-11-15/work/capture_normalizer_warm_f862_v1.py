"""Preserve one finished warm materialization case, including a failed outcome."""
import argparse
from pathlib import Path
import stat
import sys

import capture_normalizer_f862_v3 as common

BUNDLE_SHA = "5b8cd56c3ef5b3bc0f08d8d21122fc1017d9e43d889f01763cca556d9646c23c"
NAMESPACE = Path("/home/jgett/skywalker-m3-normalizer-warm-20261114/f862b1ba-v1")
CASES = tuple(arm + "-" + mode for arm in common.ARMS for mode in ("minimal", "toplevel"))


def capture(case, work=None):
    common.require(sys.platform == "linux" and case in CASES, "Linux capture requires a registered case")
    work = Path(work) if work else Path(__file__).resolve().parent
    registration = work / "results/skywalker-m3-normalizer-warm/f862b1ba-v1"
    frozen = registration / "frozen"
    root = NAMESPACE / case
    common.require(root.resolve(strict=True) == root, "noncanonical run root")
    common.verify_bundle(frozen, BUNDLE_SHA)
    manifest_path = frozen / (case + ".json")
    manifest = common.read(manifest_path)
    result = common.read(root / "result.json")  # Written only when the owned runner finishes cleanup.
    common.require(manifest["case"] == result["case"] == case and manifest["run_root"] == str(root)
        and common.read(root / "manifest.json")["prepared"] == manifest, "warm case identity or manifest differs")
    common.require_stopped(root)
    observations, phases = {}, {}
    for phase in ("initial", "late-retrieval"):
        path = root / phase / "physical-artifact-observation.json"
        if path.is_file():
            observations[phase] = common.read(path)
        path = root / phase / "materialization-oracle.json"
        if path.is_file():
            phases[phase] = common.read(path)
    passed = result["status"] == "TOPLEVEL_MATERIALIZATION_CAPABILITY_PASS"
    if passed:
        common.require(result["checks_passed"] and result["inputs_unchanged"] and result["binary_unchanged"]
            and result["baseline_and_bundle_unchanged"] and result["shutdown_returncode"] == 0
            and result["behavior"]["status"] == "PASS" and result["initial"]["returncode"] == 0,
            "inconsistent warm pass result")
        expected_phases = {"initial", "late-retrieval"} if manifest["mode"] == "minimal" else {"initial"}
        common.require(set(observations) == set(phases) == expected_phases, "warm physical/oracle evidence incomplete")
        initial = observations["initial"]
        common.require(initial["present"] is (manifest["mode"] == "toplevel"), "warm initial physical observation contradicts mode")
        for phase in expected_phases:
            record_key = "late_retrieval" if phase == "late-retrieval" else phase
            common.require(result[record_key]["returncode"] == 0
                and result[record_key]["oracle"] == phases[phase]
                and phases[phase]["observation"] == observations[phase]
                and result[record_key]["activation"]["status"] == "PASS", "phase proof is not bound to final result")
        common.require(common.read(root / "normalizer-behavior/result.json") == result["behavior"], "behavior proof changed")
    files = common.run_files(root, ("initial", "late-retrieval", "shutdown", "normalizer-behavior"))
    for source in (manifest_path, frozen / "protocol-registration-v1.json", frozen / "bundle-sha256.json",
                   frozen / "provenance/seed-proof.json", frozen / "provenance/seed-disk-cache.jsonl"):
        files.append((source, Path("registration") / source.name))
    artifact = None
    # Never cause a missing minimal output to be fetched. Only an already existing regular file can
    # be copied, and only after the original physical observation has been sealed by the runner.
    if "initial" in observations:
        spec = manifest["seed_artifact"]
        source = root / "base/execroot" / spec["workspace"] / spec["output"]
        common.require(source.resolve(strict=False).is_relative_to(root / "base"), "warm executable escapes owned output base")
        try:
            metadata = source.lstat()
        except FileNotFoundError:
            metadata = None
        if metadata is not None and stat.S_ISREG(metadata.st_mode):
            digest = common.sha(source)
            if passed:
                common.require(digest == spec["sha256"] and metadata.st_size == spec["logical_bytes"], "proven warm executable changed")
            relative = Path("executables/normalize_cmd")
            files.append((source, relative))
            artifact = {"file": relative.as_posix(), "sha256": digest, "bytes": metadata.st_size,
                "matches_seed": digest == spec["sha256"] and metadata.st_size == spec["logical_bytes"],
                "scope": "Already materialized bytes copied after recorded observations; no retrieval command"}
    if passed:
        common.require(artifact is not None, "passed case lost its materialized behavior executable")
    assessment = {"case": case, "status": result["status"], "mode": manifest["mode"], "artifact": artifact,
        "initial": result.get("initial"), "late_retrieval": result.get("late_retrieval"), "behavior": result.get("behavior"),
        "error": result.get("error"), "cleanup_or_provenance_error": result.get("cleanup_or_provenance_error"),
        "shutdown_returncode": result.get("shutdown_returncode"), "physical_observations": observations,
        "physical_observation_scope": "Historical initial/late boundaries; current executable state does not replace initial absence evidence",
        "scope": "One executable materialization capability; seed/setup/late retrieval costs remain separate; no full-closure or performance qualification"}
    common.preserve(registration / (case + "-capture"), files, assessment,
        [Path(__file__).resolve(), Path(common.__file__).resolve()], frozen, BUNDLE_SHA, root)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", choices=CASES)
    capture(parser.parse_args().case)
