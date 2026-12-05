"""Plan or explicitly retire only the six stopped d7265b43 edit-cell caches.

The final six-cell status entry is mandatory. Default mode prints a read-only plan;
--execute archives native diagnostics before deleting the fixed 36 directories.
No workload, status update, source removal, or full recorder replay is performed.
"""
import argparse
import datetime
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess

import cleanup_wide_f862_v5 as safety

WORK = safety.WORK
NAME = "d7265b43-v1"
NAMESPACE = Path("/home/jgett/skywalker-m3-normalizer-edits-20261115") / NAME
EVIDENCE = WORK / "results/skywalker-m3-normalizer-edits" / NAME
DEST = EVIDENCE / "cache-cleanup-v1"
KEY = "normalizer_source_shared_edits"
CASES = ("local-upstream", "shared-upstream", "local-candidate", "shared-candidate",
         "local-candidate_action_paging_zero", "shared-candidate_action_paging_zero")
CHILDREN = ("base", "user", "repo-cache", "repo-contents", "disk-cache", "tmp")
PHASES = ("baseline", "edited", "edited-noop")
BUNDLE_SHA = "62f549a9da1e10b277c8670dd5aea7a6007f5f7230b4415b1e1817aa05faba65"
REGISTRATION_SHA = "34fe602c1086170e5fbcd1dec9b23df5a3c9589a3cbe25b0b4b465a984094ab2"
MATRIX_SHA = "f1a06fec2ecfa571b1e17faf574938a9dc2607360f6bec808eeb349fb49b6d93"
HELPER_PINS = {
    "cleanup_wide_f862_v5.py": "76b98089206900f2c79273de958bde98438f9c0078c7882009da05e0a8b73d35",
    "record_normalizer_edits.py": "7d975e8e7496d30bddb216adecd1bc39760e1bd6bf8d73e0ebb3baf8a78b1020",
    "record_normalizer_edits_v2.py": "aaec7d1a1b46870a10a0356094294fb1f859fe3e75046ef0ec7af5ecebb206ea",
    "run_normalizer_edits_matrix.py": "26aa1ce8f82516e5bcff53f010dcccb0ae1b24aad52495dd589436c2594b350e",
    "capture_normalizer_edits.py": "1c529135fc1efbbc5e055afa550a3f560f975de197bd435b9ee4662c8032354f",
    "prepare_normalizer_edits.py": "764b56fa3342450e93b7d73e56109ea244901e24a60175a0406f545b4722bf6d",
    "prepare_normalizer_reuse.py": "33aacdab119b434fe437af884356208a4dba58115b1f693060f6af821c13be55",
    "capture_normalizer_f862_v3.py": "04743114613b9e6ec1a986066e9f78c400f8865534cc4cf1c162cae146a0c52c",
}
RECOVERY_PINS = {
    "identified-process.json": "b4de23ffa36dc91cd7db48f20ec53613f0be50b57c89ec9e080a42db7e1e29c0",
    "interruption.json": "4bd4613e20d263d4727ed64b0eeb7fe16cb0ad543e2b6ac657c0a635827a79bc",
    "original-recorder.py": "7d975e8e7496d30bddb216adecd1bc39760e1bd6bf8d73e0ebb3baf8a78b1020",
}
require, sha, read = safety.require, safety.sha, safety.read


def fixed_targets():
    paths = [NAMESPACE / case / child for case in CASES for child in CHILDREN]
    require(len(paths) == len(set(paths)) == 36, "fixed allowlist is not exactly six independent cases")
    return paths


def targets():
    safety.canonical_directory(NAMESPACE)
    for case in CASES:
        safety.canonical_directory(NAMESPACE / case)
    paths = fixed_targets()
    for path in paths:
        safety.canonical_directory(path)
        require(path.stat().st_dev == NAMESPACE.stat().st_dev, "target device differs")
    no_mounted_descendants(paths)
    return paths


def no_mounted_descendants(paths):
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        mount = Path(line.split()[4].replace("\\040", " ").replace("\\011", "\t")
                     .replace("\\012", "\n").replace("\\134", "\\"))
        require(not any(mount == path or mount.is_relative_to(path) for path in paths), "mounted target descendant")


def no_live_users(paths):
    roots = [NAMESPACE / case for case in CASES]
    owned_uids = {0, *(root.stat().st_uid for root in roots)}
    for process in Path("/proc").iterdir():
        if not process.name.isdigit() or int(process.name) == os.getpid():
            continue
        try:
            if process.stat().st_uid not in owned_uids:
                continue
            require(str(NAMESPACE).encode() not in (process / "cmdline").read_bytes(), "live cohort command")
            for name in ("cwd", "exe"):
                try:
                    linked = (process / name).resolve(strict=True)
                except FileNotFoundError:
                    continue
                require(not any(linked == root or linked.is_relative_to(root) for root in roots),
                        "live cohort process path")
            for descriptor in (process / "fd").iterdir():
                try:
                    linked = Path(os.readlink(descriptor).removesuffix(" (deleted)"))
                except FileNotFoundError:
                    continue
                require(not any(linked == root or linked.is_relative_to(root) for root in roots),
                        "live cohort descriptor")
        except (FileNotFoundError, ProcessLookupError):
            continue


def identity(path):
    safety.canonical_directory(path)
    info = path.stat()
    return {"path": str(path), "device": info.st_dev, "inode": info.st_ino,
            "uid": info.st_uid, "gid": info.st_gid, "mode": stat.S_IMODE(info.st_mode)}


def source_link_metadata(path, expected_link, root):
    require(expected_link is None or isinstance(expected_link, str) and bool(expected_link),
            "invalid recorded source alias")
    link = os.readlink(path) if path.is_symlink() else None
    require(link == expected_link, "source alias differs from captured metadata")
    resolved = path.resolve(strict=True)
    require(path.is_file() and resolved.is_relative_to(root), "source escaped owned root")
    if link is not None:
        # Only the captured native-log alias domain is admitted. The archive is a regular
        # byte copy; preserve its original link text and resolved target as separate metadata.
        require(path.is_relative_to(root / "base") and resolved.is_relative_to(root / "base"),
                "captured source alias escaped owned base")
    return {"source_symlink_target": link, "resolved_source": str(resolved)}


def verify_pinned_source(path, pin, root):
    metadata = source_link_metadata(path, pin["source_symlink_target"], root)
    require(path.stat().st_size == pin["bytes"] and sha(path) == pin["sha256"]
            and stat.S_IMODE(path.stat().st_mode) == pin["source_mode"],
            "original raw evidence/artifact differs from sealed capture")
    return metadata


def binding(path):
    return {"path": "../" + path.relative_to(WORK.parent).as_posix(),
            "sha256": sha(path), "bytes": path.stat().st_size}


def recorded_entry(status):
    entry = status.get("post_checkpoint_prototypes", {}).get(KEY)
    require(isinstance(entry, dict) and entry.get("status") == "FINITE_TOPLEVEL_EDIT_MATRIX_PASS"
            and entry.get("passed_cases") == entry.get("required_cases") == 6
            and entry.get("qualification") == "M3_HOLD" and entry.get("performance_claim") is False,
            "root has not recorded the completed six-cell edit matrix")
    rows = entry.get("cases", [])
    require([row.get("case") for row in rows] == list(CASES)
            and all(row.get("accepted_pass") is True
                    and row.get("status") == "NORMALIZER_EDIT_CAPABILITY_PASS"
                    and type(row.get("runner_returncode")) is int
                    and type(row.get("capture_returncode")) is int
                    and row.get("runner_returncode") == row.get("capture_returncode") == 0 for row in rows),
            "recorded cases are missing, reordered, or not successful")
    return entry


def recording_recovery():
    directory = EVIDENCE / "recorder-recovery-v2"
    require(directory.resolve(strict=True) == directory and not directory.is_symlink(),
            "recorder recovery directory is noncanonical")
    verify_tree(directory, RECOVERY_PINS)
    observed = read(directory / "identified-process.json")
    stopped = read(directory / "interruption.json")
    require(observed["status"] == "IDENTIFIED_RECORDER_REPLACEMENT"
            and observed["pid"] == 2768501 and observed["process_start_ticks"] == 8691653
            and observed["argv"] == ["python3", "-B", str(WORK / "record_normalizer_edits.py"),
                                     NAME, "--matrix-sha256", MATRIX_SHA]
            and observed["original_recorder_sha256"] == HELPER_PINS["record_normalizer_edits.py"]
            and observed["replacement_recorder_sha256"] == HELPER_PINS["record_normalizer_edits_v2.py"]
            and observed["native_invocations_repeated"] is False,
            "original recorder identity/replacement changed")
    require(stopped["status"] == "RECORDER_INTERRUPTED_BEFORE_STATUS_WRITE"
            and stopped["process_signalled"] is True and stopped["pidfd_exit_observed"] is True
            and stopped["native_invocations_repeated"] is False
            and stopped["identified_process_sha256"] == RECOVERY_PINS["identified-process.json"]
            and stopped["status_after_sha256"] == observed["status_before_sha256"],
            "recorder interruption/status preservation proof changed")
    require(sha(WORK / "record_normalizer_edits.py") == RECOVERY_PINS["original-recorder.py"]
            and sha(WORK / "record_normalizer_edits_v2.py")
                == HELPER_PINS["record_normalizer_edits_v2.py"], "recorder source changed")
    return {"status": "RECORDER_REPLACEMENT_PROVENANCE_RETAINED",
            "identified_process": binding(directory / "identified-process.json"),
            "interruption": binding(directory / "interruption.json"),
            "original_recorder_source": binding(directory / "original-recorder.py"),
            "replacement_recorder": binding(WORK / "record_normalizer_edits_v2.py"),
            "original_pid": observed["pid"], "original_process_start_ticks": observed["process_start_ticks"],
            "status_unchanged_during_interruption": True, "native_invocations_repeated": False,
            "scope": "The original recorder was identified and its exit observed through PIDFD before "
                     "the replacement recorder replayed retained evidence. Native builds and captures were "
                     "not repeated. The existing six-cell capability status is separately bound; no "
                     "recorder timing, benchmark, source, binary or milestone qualification is transferred."}


def verify_tree(directory, files):
    actual = set()
    for path in directory.rglob("*"):
        require(not path.is_symlink(), "symlink in immutable evidence")
        if path.is_file():
            actual.add(path.relative_to(directory).as_posix())
    require(actual == set(files), "immutable evidence membership differs")
    for relative, digest in files.items():
        path = safety.safe_child(directory, relative)
        require(path.is_file() and sha(path) == digest, "immutable evidence bytes differ: " + relative)


def validate_command_paths(command, root):
    for option, child in (("output_base", "base"), ("output_user_root", "user"),
                          ("repository_cache", "repo-cache"), ("repo_contents_cache", "repo-contents"),
                          ("disk_cache", "disk-cache")):
        require([arg for arg in command["argv"] if arg.startswith("--" + option)]
                == ["--" + option + "=" + str(root / child)], "registered cache/output path differs")
    require(command["cwd"] == str(root / "source")
            and command["environment"]["TMPDIR"] == command["environment"]["TMP"] == str(root / "tmp")
            and command["create_new_directories"]
            == [str(root / child) for child in ("tmp", "repo-cache", "repo-contents", "disk-cache")],
            "registered source/tmp paths differ")


def verify_evidence():
    # Fail immediately while the recorder is pending. Do not invoke build_entry or resolve every
    # source inventory member: deletion does not touch source, and the recorded replay owns that proof.
    entry = recorded_entry(read(WORK.parent / "outputs/SkyWalker-status.json"))
    for name, digest in HELPER_PINS.items():
        require(sha(WORK / name) == digest, "reviewed helper changed: " + name)
    recovery = recording_recovery()
    frozen = EVIDENCE / "frozen"
    require(sha(frozen / "bundle-sha256.json") == BUNDLE_SHA
            and sha(frozen / "registration.json") == REGISTRATION_SHA
            and sha(EVIDENCE / "matrix-v1.json") == MATRIX_SHA, "registration/matrix changed")
    bundle = read(frozen / "bundle-sha256.json")
    verify_tree(frozen, {**bundle["files"], "bundle-sha256.json": BUNDLE_SHA})
    manifest = read(frozen / "registration.json")
    require(manifest["namespace"] == str(NAMESPACE) and set(manifest["cases"]) == set(CASES)
            and manifest["mode"] == "toplevel", "registered namespace/cases differ")
    for field, path in (("registration", frozen / "registration.json"),
                        ("bundle", frozen / "bundle-sha256.json"), ("matrix", EVIDENCE / "matrix-v1.json"),
                        ("upstream_oracle", EVIDENCE / "upstream-oracle.json"),
                        ("upstream_seal_command", EVIDENCE / "upstream-seal-command.json")):
        require(entry[field] == binding(path), "recorded provenance differs: " + field)
    require(entry["candidate"] == manifest["candidate"] and entry["upstream"] == manifest["upstream"]
            and entry["runtime_files"] == manifest["runtime_files"], "recorded runtime/binary differs")
    protected = {EVIDENCE, Path(manifest["base_command"]["cwd"]), Path(manifest["base_command"]["inventory"])}
    require(sha(Path(manifest["base_command"]["inventory"])) == manifest["base_command"]["inventory_sha256"],
            "original source inventory changed")
    seed = Path(manifest["seed_bundle"]["path"])
    require(sha(seed / "bundle-sha256.json") == manifest["seed_bundle"]["sha256"], "seed bundle changed")
    seed_files = read(seed / "bundle-sha256.json")["files"]
    seed_proof = seed / "provenance/seed-proof.json"
    require(sha(seed_proof) == seed_files["provenance/seed-proof.json"], "immutable seed proof changed")
    protected.update((seed, Path(read(seed_proof)["baseline"]["root"])))
    for selected in (manifest["candidate"], manifest["upstream"]):
        binary = Path(selected["binary"])
        require(binary.resolve(strict=True) == binary and sha(binary) == selected["binary_sha256"], "binary changed")
        protected.add(binary)
    results = {}
    for recorded in entry["cases"]:
        case = recorded["case"]
        root, capture = NAMESPACE / case, EVIDENCE / (case + "-capture")
        for field, path in (("capture", capture / "capture.json"), ("assessment", capture / "assessment.json"),
                            ("result", capture / "run/result.json"), ("evidence", capture / "run/evidence.json"),
                            ("command", EVIDENCE / (case + "-command.json"))):
            require(recorded[field] == binding(path), "recorded case pin changed: " + field)
        index = read(capture / "capture.json")
        require(index["assessment_sha256"] == sha(capture / "assessment.json"), "assessment binding changed")
        verify_tree(capture, {**{name: row["sha256"] for name, row in index["files"].items()},
                             "capture.json": sha(capture / "capture.json"),
                             "assessment.json": sha(capture / "assessment.json")})
        for relative, pin in index["files"].items():
            target, source = capture / relative, Path(pin["source"])
            require(target.stat().st_size == pin["bytes"], "capture length differs")
            if source.is_relative_to(root):
                verify_pinned_source(source, pin, root)
        run = read(root / "manifest.json")
        result = read(root / "result.json")
        require(run["manifest"] == manifest and run["case"] == result["case"] == case
                and result["status"] == "NORMALIZER_EDIT_CAPABILITY_PASS"
                and result["checks_passed"] is True and result["cleanup_passed"] is True
                and result.get("error") is None and result.get("cleanup_error") is None,
                "original run result differs")
        caches = read(root / "baseline/cache-identities.json")
        require(caches == {child: identity(root / child) for child in CHILDREN}, "owned cache identity changed")
        require(read(root / "inventories/source-view.json") == identity(root / "source"), "owned source replaced")
        protected.add(root / "source")
        for phase in PHASES:
            command = run["commands"][phase]
            validate_command_paths(command, root)
            require(read(root / phase / "native-result.json")["argv"] == command["argv"], "native command changed")
            require(read(root / phase / "cache-identities.json") == caches, "phase cache identity changed")
            for executable in ("normalize_cmd", "schema_cmd"):
                relative = "run/" + phase + "/executables/" + executable
                require(relative in index["files"], "stage executable was not preserved")
                protected.add(root / phase / "executables" / executable)
        shutdown = read(root / "final-shutdown/native-result.json")
        boundary = read(root / "final-shutdown/daemon-boundary.json")
        require(shutdown["argv"] == run["commands"]["baseline"]["shutdown_argv"]
                and shutdown["returncode"] == 0 and shutdown["timed_out"] is False
                and not shutdown.get("accounting_errors") and boundary["old_identity_gone"] is True
                and (boundary["server"] is None or boundary["server"].get("status") == "stale"),
                "owned daemon did not retire")
        results[case] = {"capture_sha256": sha(capture / "capture.json"),
                         "assessment_sha256": sha(capture / "assessment.json"),
                         "result_sha256": sha(root / "result.json"), "files": len(index["files"]),
                         "bytes": sum(row["bytes"] for row in index["files"].values()),
                         "artifacts": recorded["artifacts"]}
    require(all(item.resolve(strict=True) == item for item in protected), "protected path is noncanonical")
    require(all(not (item == path or item.is_relative_to(path)) for item in protected for path in fixed_targets()),
            "cleanup overlaps protected source/binary/seed/evidence")
    return {"cases": results, "recorded_matrix": entry, "matrix_sha256": MATRIX_SHA,
            "recording_recovery": recovery,
            "bundle_sha256": BUNDLE_SHA, "protected_paths": sorted(map(str, protected)),
            "verification_scope": "Bind recorded independent raw replay; hash sealed captures and original raw files, "
                "validate exact stopped cache identities and source inventory proofs. No full recorder/source-tree replay."}


def additional_evidence():
    rows = []
    for case in CASES:
        root, base = NAMESPACE / case, NAMESPACE / case / "base"
        captured = {Path(pin["source"]): pin for pin in
                    read(EVIDENCE / (case + "-capture/capture.json"))["files"].values()}
        candidates = [path for path in base.iterdir()
                      if path.is_file() or path.is_symlink() and not path.is_dir()]
        for child in ("server", "bazel-remote-logs", "skywalker"):
            candidates += [path for path in (base / child).rglob("*")
                           if path.is_file() or path.is_symlink() and not path.is_dir()]
        for path in sorted(candidates):
            pin = captured.get(path)
            if path.is_symlink():
                require(pin is not None and pin["source_symlink_target"] is not None,
                        "unregistered native diagnostic alias")
            metadata = (verify_pinned_source(path, pin, root) if pin is not None
                        else source_link_metadata(path, None, root))
            rows.append({"source": str(path), "relative": case + "/" + path.relative_to(root).as_posix(),
                         "bytes": path.stat().st_size, "original_mode": stat.S_IMODE(path.stat().st_mode),
                         "sha256": sha(path), **metadata})
    for name, digest in RECOVERY_PINS.items():
        path = EVIDENCE / "recorder-recovery-v2" / name
        require(not path.is_symlink() and sha(path) == digest, "recorder recovery evidence changed")
        rows.append({"source": str(path), "relative": "recorder-recovery-v2/" + name,
                     "bytes": path.stat().st_size, "original_mode": stat.S_IMODE(path.stat().st_mode),
                     "sha256": digest, **source_link_metadata(path, None, path.parent)})
    require(len({row["relative"] for row in rows}) == len(rows), "duplicate archive path")
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true")
    args = parser.parse_args()
    require(os.name == "posix" and os.geteuid() == 0 and shutil.rmtree.avoids_symlink_attacks,
            "Linux root process inspection and fd-based deletion required")
    paths = targets()
    no_live_users(paths)
    proofs, extra = verify_evidence(), additional_evidence()
    identities = {str(path): [path.stat().st_dev, path.stat().st_ino] for path in paths}
    scanned = subprocess.run(["du", "-x", "-B1", "-s", *map(str, paths)], capture_output=True, text=True)
    require(scanned.returncode == 0, "allocation scan failed")
    sizes = {path: int(size) for size, path in (line.split("\t", 1) for line in scanned.stdout.splitlines())}
    require(set(sizes) == set(map(str, paths)), "allocation scan targets differ")
    plan = {"status": "VERIFIED_PLAN", "targets": list(map(str, paths)), "target_identities": identities,
            "proofs": proofs, "allocated_bytes": sizes, "allocated_total": sum(sizes.values()),
            "additional_native_evidence": extra, "helper_sha256": sha(Path(__file__)),
            "dependencies": HELPER_PINS, "utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "scope": "Six completed toplevel local/shared edit cells; only each case's "
                     "base/user/repo-cache/repo-contents/disk-cache/tmp. All case roots, staged sources, "
                     "raw/captured/frozen evidence, all 36 stage executables, immutable seed and binaries "
                     "remain. No milestone, source, binary or performance promotion."}
    if not args.execute:
        print(json.dumps(plan, indent=2))
        return
    require(not DEST.exists(), "cleanup already started; inspect receipts before any retry")
    require(shutil.disk_usage(DEST.parent).free > sum(row["bytes"] for row in extra) + (1 << 30),
            "insufficient native-evidence preservation space")
    DEST.mkdir()
    safety.dump_new(DEST / "plan.json", plan)
    preserved = []
    for row in extra:
        source, target = Path(row["source"]), DEST / "native-evidence" / row["relative"]
        owner = next((NAMESPACE / case for case in CASES if source.is_relative_to(NAMESPACE / case)),
                     EVIDENCE / "recorder-recovery-v2")
        require(source_link_metadata(source, row["source_symlink_target"], owner)
                == {field: row[field] for field in ("source_symlink_target", "resolved_source")},
                "native source alias or resolved target changed")
        require(source.stat().st_size == row["bytes"] and sha(source) == row["sha256"]
                and stat.S_IMODE(source.stat().st_mode) == row["original_mode"], "native source changed")
        target.parent.mkdir(parents=True, exist_ok=True)
        with source.open("rb") as original, target.open("xb") as archived:
            shutil.copyfileobj(original, archived, 1 << 20)
        require(target.stat().st_size == row["bytes"] and sha(target) == sha(source) == row["sha256"],
                "native archive bytes differ")
        require(source_link_metadata(source, row["source_symlink_target"], owner)
                == {field: row[field] for field in ("source_symlink_target", "resolved_source")},
                "native source alias changed during preservation")
        preserved.append({**row, "archive_mode": stat.S_IMODE(target.stat().st_mode),
                          "archive_relative": target.relative_to(DEST).as_posix()})
    safety.dump_new(DEST / "preservation.json", {"status": "SEALED", "files": preserved,
        "permission_scope": "Source modes preserved as metadata; observed archive modes recorded separately."})
    require(verify_evidence() == proofs and targets() == paths, "proofs or targets changed before removal")
    no_live_users(paths)
    before = shutil.disk_usage(NAMESPACE).free
    for i, path in enumerate(paths):
        safety.canonical_directory(path)
        no_mounted_descendants((path,))
        require(path in fixed_targets() and [path.stat().st_dev, path.stat().st_ino] == identities[str(path)],
                "target identity changed")
        if i % 6 == 0:
            no_live_users(paths[i:])
        repaired = 0
        allowed_uid = path.stat().st_uid
        for directory, _, _, descriptor in os.fwalk(path, follow_symlinks=False):
            info = os.fstat(descriptor)
            require(Path(directory).is_relative_to(path) and stat.S_ISDIR(info.st_mode)
                    and info.st_dev == identities[str(path)][0] and info.st_uid in (0, allowed_uid),
                    "unexpected directory device or owner")
            mode = stat.S_IMODE(info.st_mode)
            if mode & stat.S_IRWXU != stat.S_IRWXU:
                os.fchmod(descriptor, mode | stat.S_IRWXU)
                repaired += 1
        require([path.stat().st_dev, path.stat().st_ino] == identities[str(path)], "target replaced during preparation")
        no_mounted_descendants((path,))
        shutil.rmtree(path)
        require(not os.path.lexists(path), "removal incomplete")
        safety.dump_new(DEST / f"removed-{i + 1:03d}.json", {"path": str(path), "owner_directory_modes_repaired": repaired})
    after = shutil.disk_usage(NAMESPACE).free
    receipt = {"status": "COMPLETE", "removed": list(map(str, paths)),
               "plan_sha256": sha(DEST / "plan.json"), "preservation_sha256": sha(DEST / "preservation.json"),
               "free_bytes_before": before, "free_bytes_after": after, "free_bytes_change": after - before,
               "measurement": "Filesystem free-space delta; disjoint concurrent work can affect it."}
    safety.dump_new(DEST / "receipt.json", receipt)
    print(json.dumps(receipt))


if __name__ == "__main__":
    main()
