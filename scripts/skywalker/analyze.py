"""Descriptive paired-block summaries; never upgrades incomplete accounting to a gate pass."""
import argparse
import json
from pathlib import Path
import benchmark


def summarize(report, reference, seed=0):
    measured = [r for r in report.get("runs", []) if r.get("stage") == "measured"]
    if any(not r.get("correct") for r in report.get("runs", [])):
        return {"status": "FAIL", "reason": "correctness/teardown failure; do not drop failed runs"}
    by_arm = {}
    for row in measured:
        target = by_arm.setdefault(row["arm"], {})
        if row["block"] in target:
            raise ValueError("duplicate arm/block")
        target[row["block"]] = row
    if reference not in by_arm:
        return {"status": "INCONCLUSIVE", "reason": "reference measurements missing"}
    comparisons = []
    count = max(1, (len(by_arm) - 1) * 2)
    for name, rows in by_arm.items():
        if name == reference:
            continue
        ref = by_arm[reference]
        if set(rows) != set(ref):
            return {"status": "INCONCLUSIVE", "reason": "unpaired/missing blocks"}
        for metric in ("wall_seconds", "sampled_tree_pss_peak_bytes"):
            pairs = [(ref[b].get(metric), rows[b].get(metric)) for b in sorted(ref)]
            if len(pairs) < 2 or any(a is None or b is None or a <= 0 or b <= 0 for a, b in pairs):
                comparisons.append({"arm": name, "metric": metric, "status": "INCONCLUSIVE"})
                continue
            interval = benchmark.ratio_interval(pairs, seed, alpha=.05 / count)
            comparisons.append({"arm": name, "metric": metric, **interval,
                                "status": "DESCRIPTIVE_ONLY",
                                "note": "tree PSS is not build-control RAM; no control CPU claim"})
    return {"status": "DESCRIPTIVE_ONLY" if comparisons else "INCONCLUSIVE",
            "reference": reference, "comparisons": comparisons,
            "performance_holds": report.get("performance_holds", []),
            "measurements_passed": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--results", required=True, type=Path)
    parser.add_argument("--reference", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    result = summarize(json.loads(args.results.read_text(encoding="utf-8")), args.reference)
    benchmark.dump(args.output, result)
    print(json.dumps({"status": result["status"], "output": str(args.output)}))


if __name__ == "__main__":
    main()
