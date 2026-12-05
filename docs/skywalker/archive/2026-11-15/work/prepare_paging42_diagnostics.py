"""Freeze real-binary native/cgo diagnostic registrations only; never execute a workload."""
import copy
import json
from pathlib import Path
import shutil
import sys

WORK = Path(__file__).resolve().parent
sys.path.insert(0, str(WORK / "skywalker/scripts/skywalker"))
import benchmark
import make_manifest
import workload_commands


def main():
    provenance_path = WORK / "results/skywalker-paging/paging42-binary.json"
    provenance = json.loads(provenance_path.read_text())
    if (provenance["revision"] != "244bc474d961dc6ef385b558de3efd9fe92c47e8"
            or provenance["binary_sha256"] != "02f44040e1febdd47fbc33fb67667822fb6baffe970de047192c024e2090d249"
            or benchmark.sha(provenance["binary"]) != provenance["binary_sha256"]):
        raise ValueError("paging42 binary/provenance does not match")
    runtime = Path("/mnt/skywalker-20261113")
    output = WORK / "results/skywalker-paging/paging42-diagnostics-r2"
    output.mkdir(exist_ok=False)
    frozen = output / "frozen-harness"
    frozen.mkdir()
    shutil.copyfile(provenance_path, frozen / provenance_path.name)
    registered_provenance = frozen / provenance_path.name
    native_root = runtime / "evidence/native-dual-paging-zero-inventory-244bc474-v2"
    if native_root.exists():
        raise ValueError("native diagnostic output root already exists")
    cohorts, fixture_records = [], {}
    for name, cache, case, fixture in (
        ("cold", "cold_application", "explicit", "native-root-v4"),
        ("warm", "warm_resident", "explicit", "native-root-v4"),
        ("restart", "restart_preserved_disk", "explicit", "native-root-v4"),
        ("recursive-no-root", "cold_application", "recursive_exclusion", "native-no-root-added-v4")):
        workspace = runtime / "fixtures" / fixture
        if fixture not in fixture_records:
            inventory = frozen / (fixture + "-inventory.json")
            benchmark.dump(inventory, benchmark.snapshot(workspace))
            fixture_records[fixture] = {"fixture_inventory": str(inventory),
                                        "fixture_inventory_sha256": benchmark.sha(inventory)}
        manifest = make_manifest.make(workspace, None, candidate=provenance["binary"], case=case,
            cache_state=cache, candidate_source_revision=provenance["revision"],
            candidate_source_manifest=registered_provenance)
        arm = copy.deepcopy(next(arm for arm in manifest["arms"] if arm["name"] == "skywalker"))
        arm["name"] = "skywalker_dual_paging_zero_inventory"
        arm["build_flags"] += ["--experimental_skywalker_page_action_values",
            "--experimental_skywalker_action_payload_target_bytes=0",
            "--experimental_skywalker_page_package_values",
            "--experimental_skywalker_package_payload_target_bytes=0",
            "--experimental_skywalker_graph_inventory"]
        manifest["arms"] = [arm]
        benchmark.validate(manifest)
        cohorts.append({"name": name, "manifest": manifest, **fixture_records[fixture]})
    native = {"status": "PREPARED_NOT_EXECUTED", "binary_provenance": provenance,
        "output_root": str(native_root), "cohorts": cohorts,
        "activation": "Both pagers target zero and inventory enabled from the first build, including preparation; no delayed activation",
        "required": ["existing native output/BEP/producer/source/binary/shutdown oracles",
            "separate action and package snapshots; no failures or labelTransferFailures",
            "COLLECTED complete inventory, quiescent graph sizes, bucket sum + overflow = visited"],
        "resident_zero_required": False, "qualification": "M3_HOLD", "performance_claim": False,
        "limits": ["soft encoded-resident targets, not Java heap bound",
            "asynchronous publication/pressure may still be pending", "top-level package leases may survive until afterCommand",
            "retained graph census is not per-request closure or semantic identity coverage",
            "restart uses native Bazel caches, not cross-process native graph recovery"]}
    benchmark.dump(frozen / "native-controls-prepared.json", native)
    old_path = WORK / "results/skywalker-m3-tests/candidate-c0a5c4c4-tree-action-paging-zero-v2-prepared.json"
    old = json.loads(old_path.read_text())
    old_command = old["commands"][0]
    workload_commands.verify_snapshot({"snapshot": old_command["cwd"], "readonly": True,
        "inventory": old_command["inventory"], "inventory_sha256": old_command["inventory_sha256"]})
    old_root = str(Path(old_command["create_new_directories"][0]).parent)
    cgo_root = runtime / "evidence/m3-test-capability-candidate-244bc474-action-zero-inventory-v2/rules_go_cgo_runfiles_test"
    if cgo_root.exists():
        raise ValueError("cgo diagnostic output root already exists")
    def relocate(value):
        if isinstance(value, str):
            return value.replace(old_root, str(cgo_root))
        if isinstance(value, list):
            return [relocate(item) for item in value]
        if isinstance(value, dict):
            return {key: relocate(item) for key, item in value.items()}
        return value
    cgo = relocate(copy.deepcopy(old))
    for key in ("variant", "native_gate_evidence", "binding_requirements", "comparison_scope",
                "expected_observations", "resource_state", "build_provenance", "build_provenance_sha256",
                "template_sha256", "frozen_harness", "frozen_harness_manifest_sha256",
                "predecessor_registration_sha256"):
        cgo.pop(key, None)
    cgo.update(arm="candidate_244bc474_action_zero_inventory", binary=provenance["binary"],
        binary_sha256=provenance["binary_sha256"], candidate_commit=provenance["revision"],
        binary_provenance=provenance, run_root=str(cgo_root.parent), status="PREPARED_NOT_EXECUTED",
        prior_registration_sha256=benchmark.sha(old_path), performance_claim=False,
        build_provenance=str(registered_provenance), build_provenance_sha256=benchmark.sha(registered_provenance),
        preparation_script_sha256=benchmark.sha(__file__), frozen_harness=str(frozen),
        run_order="Root schedules this separate diagnostic replay after resource admission",
        variant="action-zero-retained-graph-inventory",
        resource_state={"admission": "Root must admit separately; no capacity or concurrency assertion by preparation",
                        "runtime_available_bytes_at_preparation": shutil.disk_usage(runtime).free},
        diagnostic_scope={"package_paging": "disabled; no package flag added",
            "required": ["unchanged cgo/runfiles test/header/BEP/source/binary/shutdown oracle",
                "complete inventory accounting and exact value-type breakdown (no overflow/oversized labels)",
                "separate action snapshot and complete unsupported-reason attempt counts"],
            "not_identity_coverage": True, "expected_prior_unsupported_attempts": 7,
            "changed_attempt_count_policy": "Report exact reasons and comparison; do not reinterpret attempts as distinct nodes"})
    command = cgo["commands"][0]
    for field in ("argv", "shutdown_argv"):
        command[field][0] = provenance["binary"]
    command["argv"].insert(command["argv"].index("--"), "--experimental_skywalker_graph_inventory")
    cgo["differences_from_upstream_control"] += ["--experimental_skywalker_graph_inventory"]
    benchmark.dump(frozen / "cgo-action-zero-inventory-prepared.json", cgo)
    files = ["paging_inventory_oracle.py", "test_paging_inventory_oracle.py",
             "run_native_paging_inventory_controls.py", "run_cgo_inventory_replay.py", "prepare_paging42_diagnostics.py"]
    for name in files:
        shutil.copyfile(WORK / name, frozen / name)
    shutil.copyfile(WORK / "results/skywalker-paging/paging42-diagnostic-protocol-tests.log",
                    frozen / "diagnostic-protocol-tests.log")
    for name in ("benchmark.py", "make_manifest.py", "m3_test_capability.py", "workload_commands.py"):
        destination = frozen / "skywalker/scripts/skywalker" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(WORK / "skywalker/scripts/skywalker" / name, destination)
    contract = frozen / "skywalker/docs/skywalker/benchmark-contract.json"
    contract.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(WORK / "skywalker/docs/skywalker/benchmark-contract.json", contract)
    previous = WORK / "results/skywalker-m3-tests/frozen-harness-2ff10938-v2"
    shutil.copyfile(previous / "run_m3_test_capability.py", frozen / "run_m3_test_capability.py")
    old_bundle = json.loads((previous / "bundle-sha256.json").read_text())
    for name in ("run_m3_test_capability.py", "skywalker/scripts/skywalker/m3_test_capability.py",
                 "skywalker/scripts/skywalker/benchmark.py", "skywalker/scripts/skywalker/workload_commands.py"):
        if benchmark.sha(frozen / name) != old_bundle["files"][name]:
            raise ValueError("frozen cgo oracle or dependency changed: " + name)
    hashes = {path.relative_to(frozen).as_posix(): benchmark.sha(path)
              for path in frozen.rglob("*") if path.is_file()}
    benchmark.dump(frozen / "bundle-sha256.json", {"files": hashes, "performance_claim": False,
        "qualification": "M3_HOLD", "scope": "Preparation only; no workloads executed",
        "commands": ["python3 run_native_paging_inventory_controls.py native-controls-prepared.json",
                     "python3 run_cgo_inventory_replay.py cgo-action-zero-inventory-prepared.json"]})
    print(json.dumps({"frozen": str(frozen), "files": len(hashes),
        "bundle_sha256": benchmark.sha(frozen / "bundle-sha256.json"), "prepared_only": True}))


if __name__ == "__main__":
    main()
