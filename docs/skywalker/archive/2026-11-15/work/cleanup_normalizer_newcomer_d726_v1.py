"""Plan or explicitly retire disposable state for five v1 and one recovered newcomer cells.

All six sealed captures and the separate recovery status must already be recorded.
Default mode is read-only. Only Linux root may execute the fixed 66-directory allowlist.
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
import run_normalizer_newcomer_capacity_v2 as recovery

WORK = safety.WORK
EVIDENCE_ROOT = WORK / "results/skywalker-m3-normalizer-newcomer"
DEST = EVIDENCE_ROOT / recovery.NEW_NAME / "cache-cleanup-v1"
ROLE_CHILDREN = ("base", "user", "repo-cache", "repo-contents", "tmp")
CASES = ((recovery.OLD_NAME, "upstream-minimal"),
         (recovery.OLD_NAME, "upstream-toplevel"),
         (recovery.OLD_NAME, "candidate-minimal"),
         (recovery.OLD_NAME, "candidate-toplevel"),
         (recovery.OLD_NAME, "candidate_action_paging_zero-minimal"),
         (recovery.NEW_NAME, recovery.CASE))
RECOVERY_REGISTRATION_SHA = "e79cec7c5d47515a6cf6d890a54d2b03d9656446c50aae1b854ae7b5d4db0973"
HELPER_PINS = {
    "cleanup_wide_f862_v5.py": "76b98089206900f2c79273de958bde98438f9c0078c7882009da05e0a8b73d35",
    "run_normalizer_newcomer_capacity_v2.py": "9085459363bbf6c471d122e24266491c163d6d9fc6dba2ff915494359ea9f0bf",
    "capture_normalizer_f862_v3.py": "04743114613b9e6ec1a986066e9f78c400f8865534cc4cf1c162cae146a0c52c",
    "capture_normalizer_newcomer.py": "59ea265e08a084ed5fa5e570d735439f73397802e6e8ca7fd9d13f47564c3bb3",
}
require, sha, read = safety.require, safety.sha, safety.read


def case_root(name, case):
    return recovery.NAMESPACE / name / case


def fixed_targets():
    paths = []
    for name, case in CASES:
        root = case_root(name, case)
        for role in ("donor", "newcomer"):
            paths.extend(root / role / child for child in ROLE_CHILDREN)
        # This cache is shared only by the two stopped roles of this single case.
        # It is an independent seed copy, never the immutable baseline itself.
        paths.append(root / "shared-disk-cache")
    require(len(paths) == len(set(paths)) == 66, "fixed allowlist is not exactly six independent cases")
    return paths


def targets():
    paths = fixed_targets()
    for name, case in CASES:
        root = case_root(name, case)
        safety.canonical_directory(root.parent)
        safety.canonical_directory(root)
        for role in ("donor", "newcomer"):
            safety.canonical_directory(root / role)
            require(not os.path.lexists(root / role / "disk-cache"), "unexpected role-private disk cache")
    for path in paths:
        safety.canonical_directory(path)
        namespace = next(recovery.NAMESPACE / name for name, case in CASES
                         if path.is_relative_to(case_root(name, case)))
        require(path.stat().st_dev == namespace.stat().st_dev, "target device differs")
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        mount = Path(line.split()[4].replace("\\040", " ").replace("\\011", "\t")
                     .replace("\\012", "\n").replace("\\134", "\\"))
        require(not any(mount == path or mount.is_relative_to(path) for path in paths), "mounted target descendant")
    return paths


def no_live_users(paths):
    roots = [case_root(name, case) for name, case in CASES]
    namespaces = {root.parent for root in roots}
    owned_uids = {0, *(root.stat().st_uid for root in roots)}
    for process in Path("/proc").iterdir():
        if not process.name.isdigit() or int(process.name) == os.getpid():
            continue
        try:
            if process.stat().st_uid not in owned_uids:
                continue
            argv = (process / "cmdline").read_bytes()
            require(not any(str(namespace).encode() in argv for namespace in namespaces), "live cohort command")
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
                require(not any(linked == path or linked.is_relative_to(path) for path in paths),
                        "live cohort descriptor")
        except (FileNotFoundError, ProcessLookupError):
            continue


def verify_evidence():
    for name, digest in HELPER_PINS.items():
        require(sha(WORK / name) == digest, "reviewed helper changed: " + name)
    old, new = recovery.locations(WORK)
    require(sha(new / "recovery-registration.json") == RECOVERY_REGISTRATION_SHA,
            "recovery registration changed")
    plan, completed = recovery.verified_result(WORK)
    require(completed["status"] == "REGISTERED_NEWCOMER_SINGLE_CELL_PASS", "recovery has not completed successfully")
    status = read(WORK.parent / "outputs/SkyWalker-status.json")
    entry = status["post_checkpoint_prototypes"]["normalizer_fresh_newcomer_attachment"]
    aggregate = entry["capacity_recovery"]
    require(entry["status"] == "PARTIAL_NEWCOMER_EVIDENCE" and entry["passed_cases"] == 5
            and entry["failed_admission"]["case_root_absent"] is True
            and entry["failed_admission"]["observation_sha256"] == recovery.OBSERVATION
            and aggregate["status"] == "REGISTERED_NEWCOMER_SINGLE_CELL_PASS"
            and aggregate["aggregate_status"] == "SIX_COMPATIBLE_CAPABILITY_CELLS_WITH_ADMISSION_RECOVERY_PASS"
            and aggregate["aggregate_passed_cells"] == 6 and aggregate["original_matrix_promoted"] is False
            and aggregate["registration_sha256"] == RECOVERY_REGISTRATION_SHA
            and aggregate["result_sha256"] == sha(new / "recovery-result.json"),
            "root has not recorded the distinct recovery and failed-admission history")
    results = {}
    protected = set()
    for name, case in CASES:
        evidence = EVIDENCE_ROOT / name
        root, capture = case_root(name, case), evidence / (case + "-capture")
        bundle = recovery.OLD_BUNDLE if name == recovery.OLD_NAME else recovery.NEW_BUNDLE
        helpers = read(old / "matrix-from-0.json")["helpers"] if name == recovery.OLD_NAME else plan["helpers"]
        assessment = recovery.capture_case(evidence, case, bundle, helpers)
        index = read(capture / "capture.json")
        require({p.relative_to(capture).as_posix() for p in capture.rglob("*") if p.is_file()}
                == set(index["files"]) | {"capture.json", "assessment.json"}, "capture membership differs")
        for relative, row in index["files"].items():
            source = Path(row["source"])
            if source.is_relative_to(root):
                require(source.resolve(strict=True).is_relative_to(root)
                        and source.stat().st_size == row["bytes"] and sha(source) == row["sha256"],
                        "live native/evidence source differs from immutable capture: " + relative)
        require("executables/newcomer/normalize_cmd" in index["files"], "newcomer executable not archived")
        manifest, result = read(root / "manifest.json"), read(root / "result.json")
        require(manifest["case"] == case and manifest["registration"] == read(evidence / "frozen/registration.json")
                and result["status"] == "NORMALIZER_NEWCOMER_CAPABILITY_PASS"
                and result["provenance_and_shutdown_passed"] is True
                and result["cleanup_or_provenance_errors"] == [], "original run result/provenance differs")
        require(read(root / "sources-before.json") == read(root / "sources-after.json"), "source snapshots differ")
        for role, phase in (("donor", "shutdown"), ("newcomer", "final-shutdown")):
            command = manifest["commands"][role]
            native, boundary = (read(root / role / phase / member)
                                for member in ("native-result.json", "daemon-boundary.json"))
            require(native["argv"] == command["shutdown_argv"] and native["returncode"] == 0
                    and native["timed_out"] is False and not native.get("accounting_errors")
                    and boundary["old_identity_gone"] is True
                    and (boundary["server"] is None or boundary["server"].get("status") == "stale"),
                    "owned daemon did not retire")
            role_root = root / role
            for option, child in (("output_base", "base"), ("output_user_root", "user"),
                                  ("repository_cache", "repo-cache"), ("repo_contents_cache", "repo-contents")):
                require([arg for arg in command["argv"] if arg.startswith("--" + option)]
                        == ["--" + option + "=" + str(role_root / child)], "registered role path differs")
            require([arg for arg in command["argv"] if arg.startswith("--disk_cache")]
                    == ["--disk_cache=" + str(root / "shared-disk-cache")]
                    and command["create_new_directories"]
                    == [str(role_root / child) for child in ("tmp", "repo-cache", "repo-contents")]
                    and command["environment"]["TMPDIR"] == str(role_root / "tmp")
                    and command["environment"]["TMP"] == str(role_root / "tmp"), "cache/tmp path differs")
            require(sha(Path(command["inventory"])) == command["inventory_sha256"], "source inventory changed")
            protected.update((Path(command["cwd"]), Path(command["inventory"]), Path(command["argv"][0])))
        for member in ("source_root", "root"):
            baseline = manifest["seed_cost"]["baseline"]
            if member in baseline:
                protected.add(Path(baseline[member]))
        require(assessment["attachment"]["shared_cache"]["identity"]["path"] == str(root / "shared-disk-cache"),
                "shared cache proof differs")
        require(all(not (item == path or item.is_relative_to(path)) for item in protected for path in fixed_targets()),
                "cleanup overlaps protected source/binary/seed")
        results[name + "/" + case] = {
            "capture_sha256": sha(capture / "capture.json"), "assessment_sha256": sha(capture / "assessment.json"),
            "files": len(index["files"]), "bytes": sum(row["bytes"] for row in index["files"].values()),
            "result_sha256": sha(root / "result.json"), "artifacts": assessment["artifacts"]}
    return {"cases": results, "recovery_registration_sha256": RECOVERY_REGISTRATION_SHA,
            "recovery_result_sha256": sha(new / "recovery-result.json"),
            "recorded_aggregate": aggregate, "protected_paths": sorted(map(str, protected))}


def additional_evidence():
    rows = []
    for name, case in CASES:
        root = case_root(name, case)
        for role in ("donor", "newcomer"):
            base = root / role / "base"
            candidates = [path for path in base.iterdir() if path.is_file()]
            for child in ("server", "bazel-remote-logs", "skywalker"):
                candidates += [path for path in (base / child).rglob("*") if path.is_file()]
            for path in sorted(candidates):
                require(path.resolve(strict=True).is_relative_to(root), "native diagnostic escaped case")
                rows.append({"source": str(path), "relative": name + "/" + case + "/" + path.relative_to(root).as_posix(),
                             "bytes": path.stat().st_size, "original_mode": stat.S_IMODE(path.stat().st_mode),
                             "sha256": sha(path)})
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
            "scope": "Five original completed newcomer cells and the separately recovered sixth cell. "
                     "Only each role's base/user/repository caches/tmp and the case-private shared disk cache. "
                     "All case roots, raw/captured/frozen evidence, source, immutable seed and binaries remain. "
                     "Original v1 stays partial with failed-admission history; no milestone changes."}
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
        require(source.stat().st_size == row["bytes"] and sha(source) == row["sha256"]
                and stat.S_IMODE(source.stat().st_mode) == row["original_mode"], "native source changed")
        target.parent.mkdir(parents=True, exist_ok=True)
        with source.open("rb") as original, target.open("xb") as archived:
            shutil.copyfileobj(original, archived, 1 << 20)
        require(target.stat().st_size == row["bytes"] and sha(target) == sha(source) == row["sha256"],
                "native archive bytes differ")
        preserved.append({**row, "archive_mode": stat.S_IMODE(target.stat().st_mode),
                          "archive_relative": target.relative_to(DEST).as_posix()})
    safety.dump_new(DEST / "preservation.json", {"status": "SEALED", "files": preserved,
        "permission_scope": "Source modes preserved as metadata; observed archive modes recorded separately."})
    require(verify_evidence() == proofs and targets() == paths, "proofs or targets changed before removal")
    no_live_users(paths)
    before = shutil.disk_usage(recovery.NAMESPACE).free
    for i, path in enumerate(paths):
        safety.canonical_directory(path)
        require(path in fixed_targets() and [path.stat().st_dev, path.stat().st_ino] == identities[str(path)],
                "target identity changed")
        if i % 11 == 0:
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
        shutil.rmtree(path)
        require(not os.path.lexists(path), "removal incomplete")
        safety.dump_new(DEST / f"removed-{i + 1:03d}.json", {"path": str(path), "owner_directory_modes_repaired": repaired})
    after = shutil.disk_usage(recovery.NAMESPACE).free
    receipt = {"status": "COMPLETE", "removed": list(map(str, paths)),
               "plan_sha256": sha(DEST / "plan.json"), "preservation_sha256": sha(DEST / "preservation.json"),
               "free_bytes_before": before, "free_bytes_after": after, "free_bytes_change": after - before,
               "measurement": "Filesystem free-space delta; disjoint concurrent work can affect it."}
    safety.dump_new(DEST / "receipt.json", receipt)
    print(json.dumps(receipt))


if __name__ == "__main__":
    main()
