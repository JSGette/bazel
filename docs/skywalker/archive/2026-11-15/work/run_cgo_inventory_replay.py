"""Run the unchanged frozen cgo oracle, then require the separately declared diagnostics."""
import argparse
import json
from pathlib import Path
import subprocess
import sys

from run_native_paging_inventory_controls import HERE, benchmark, verify_bundle
import paging_inventory_oracle


def run(path):
    verify_bundle(path)
    manifest = json.loads(path.read_text())
    command = manifest["commands"][0]
    flags = command["argv"]
    if (manifest.get("status") != "PREPARED_NOT_EXECUTED"
            or flags.count("--experimental_skywalker_graph_inventory") != 1
            or flags.count("--experimental_skywalker_page_action_values") != 1
            or flags.count("--experimental_skywalker_action_payload_target_bytes=0") != 1
            or any("skywalker_page_package_values" in arg or "skywalker_package_payload_target_bytes" in arg
                   for arg in flags)):
        raise ValueError("cgo diagnostic activation differs from action-only registration")
    root = Path(command["create_new_directories"][0]).parent
    if root.exists():
        raise ValueError("cgo output root is not fresh")
    # This child contains the byte-for-byte existing test/header/BEP/source/shutdown oracle.
    executed = subprocess.run([sys.executable, str(HERE / "run_m3_test_capability.py"), str(path)])
    observed = paging_inventory_oracle.inspect(root / "console.log", False, True)
    observed["previous_c0a5c4c4_unsupported_registration_attempts"] = paging_inventory_oracle.PREVIOUS_CGO_REASONS
    if "action" in observed:
        observed["matches_previous_unsupported_attempt_reason_counts"] = (
            observed["action"]["unsupported_registration_attempts"] == paging_inventory_oracle.PREVIOUS_CGO_REASONS)
    try:
        result = json.loads((root / "result.json").read_text())
    except (OSError, ValueError) as error:
        result = {"status": "MISSING_OR_MALFORMED_RESULT", "error": str(error)}
    passed = (executed.returncode == 0 and result.get("status") == "CAPABILITY_EVIDENCE_PASS"
              and observed["status"] == "DIAGNOSTIC_PASS")
    if root.exists():
        benchmark.dump(root / "paging-inventory-assessment.json", {
            "status": "CAPABILITY_AND_DIAGNOSTIC_PASS" if passed else "FAIL",
            "test_capability_status": result.get("status"), "runner_exit": executed.returncode,
            "observations": observed, "qualification": "M3_HOLD", "performance_claim": False,
            "registration_sha256": benchmark.sha(path)})
    print(json.dumps({"status": "CAPABILITY_AND_DIAGNOSTIC_PASS" if passed else "FAIL", "root": str(root)}))
    return passed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    arguments = parser.parse_args()
    raise SystemExit(0 if run(arguments.manifest) else 1)
