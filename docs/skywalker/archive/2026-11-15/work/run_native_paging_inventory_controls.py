"""Run explicitly registered dual-zero controls; separate from all previous cohorts."""
import argparse
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE / "skywalker/scripts/skywalker"))
import benchmark
import paging_inventory_oracle


def verify_bundle(manifest_path):
    bundle = json.loads((HERE / "bundle-sha256.json").read_text())
    relative = manifest_path.resolve().relative_to(HERE).as_posix()
    if relative not in bundle["files"]:
        raise ValueError("registration is not in frozen bundle")
    for name, digest in bundle["files"].items():
        if benchmark.sha(HERE / name) != digest:
            raise ValueError("frozen harness or registration changed: " + name)


def run(path):
    verify_bundle(path)
    registration = json.loads(path.read_text())
    if registration.get("status") != "PREPARED_NOT_EXECUTED":
        raise ValueError("registration is not prepared")
    destination = Path(registration["output_root"])
    destination.mkdir(parents=True, exist_ok=False)
    summaries = []
    for cohort in registration["cohorts"]:
        row = {"cohort": cohort["name"], "status": "FAIL"}
        summaries.append(row)
        try:
            expected = json.loads(Path(cohort["fixture_inventory"]).read_text())
            if benchmark.sha(cohort["fixture_inventory"]) != cohort["fixture_inventory_sha256"]:
                raise ValueError("frozen fixture inventory changed")
            if benchmark.snapshot(cohort["manifest"]["workspace"]) != expected:
                raise ValueError("fixture contents/membership changed after registration")
            output = destination / cohort["name"]
            report = benchmark.run(cohort["manifest"], output, mode="functional")
            observations = []
            for run in report["runs"]:
                if run["stage"] not in ("preparation", "measured"):
                    continue
                directory = output / ("b%03d-%s" % (run["block"], run["arm"])) / run["stage"]
                observed = paging_inventory_oracle.inspect(directory / "console.log", True)
                benchmark.dump(directory / "paging-inventory-assessment.json", observed)
                observations.append({"stage": run["stage"], "directory": str(directory), **observed})
            expected_stages = ["measured"] if cohort["manifest"]["cache_state"] == "cold_application" else ["preparation", "measured"]
            row.update(functional_status=report["status"], observations=observations,
                       expected_stages=expected_stages)
            if (report["status"] == "FUNCTIONAL_PASS"
                    and [r["stage"] for r in observations] == expected_stages
                    and all(r["status"] == "DIAGNOSTIC_PASS" for r in observations)):
                row["status"] = "FUNCTIONAL_AND_DIAGNOSTIC_PASS"
        except Exception as error:
            row["error"] = type(error).__name__ + ": " + str(error)
        print(json.dumps({"cohort": row["cohort"], "status": row["status"]}), flush=True)
        if row["status"] != "FUNCTIONAL_AND_DIAGNOSTIC_PASS":
            break
    passed = (len(summaries) == len(registration["cohorts"])
              and all(row["status"] == "FUNCTIONAL_AND_DIAGNOSTIC_PASS" for row in summaries))
    benchmark.dump(destination / "diagnostic-summary.json", {"status": "PASS" if passed else "FAIL",
        "registration_sha256": benchmark.sha(path), "cohorts": summaries,
        "performance_claim": False, "qualification": "M3_HOLD",
        "scope": "Retained native graph node census plus separate asynchronous pager observations; not identity coverage, whole-heap bounds, or durable graph recovery"})
    return passed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    arguments = parser.parse_args()
    raise SystemExit(0 if run(arguments.manifest) else 1)
