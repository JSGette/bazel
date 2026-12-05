"""Preserve one finished cold normalizer arm without executing or promoting it."""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import sys

ARMS = ("upstream", "candidate", "candidate_action_paging_zero")
BUNDLE_SHA = "b3cb270c8ae3faadff2c5fa9b88f950cd534c595a87e1f0b3eb42a3fed5b7c95"
NAMESPACE = Path("/home/jgett/skywalker-m3-normalizer-20261114/f862b1ba-v3")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def dump(path, value):
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")


def verify_bundle(root, expected):
    require(root.resolve() == root and sha(root / "bundle-sha256.json") == expected, "frozen bundle identity changed")
    index = read(root / "bundle-sha256.json")
    for name, digest in index["files"].items():
        relative = Path(name)
        path = root / relative
        require(not relative.is_absolute() and ".." not in relative.parts
            and path.resolve().is_relative_to(root) and sha(path) == digest, "frozen member changed: " + name)
    actual = {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file() and p != root / "bundle-sha256.json"}
    require(actual == set(index["files"]), "missing or unregistered frozen member")


def require_stopped(root):
    """Other cohorts can run; only this output base must have no live owner."""
    marker = str(root / "base").encode()
    owners = []
    for process in Path("/proc").iterdir():
        if not process.name.isdigit() or int(process.name) in (os.getpid(), os.getppid()):
            continue
        try:
            argv = (process / "cmdline").read_bytes().split(b"\0")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if any(arg == b"--output_base=" + marker or
               (arg == b"--output_base" and i + 1 < len(argv) and argv[i + 1] == marker)
               for i, arg in enumerate(argv)):
            owners.append(process.name)
    require(not owners, "output-base owner is still running: " + str(owners))


def run_files(root, directories):
    files = [(p, Path("run") / p.name) for p in sorted(root.iterdir()) if p.is_file() and not p.is_symlink()]
    for name in directories:
        directory = root / name
        if not directory.exists():
            continue
        require(not directory.is_symlink(), "evidence directory is a symlink")
        for path in sorted(directory.rglob("*")):
            require(not path.is_symlink(), "evidence member is a symlink: " + str(path))
            if path.is_file():
                files.append((path, Path("run") / path.relative_to(root)))
    for name in ("base/server/jvm.out", "base/java.log", "base/failure_detail.rawproto", "base/blaze_oomed"):
        path = root / name
        if path.is_file():
            require(path.resolve().is_relative_to(root), "diagnostic log escapes run root")
            files.append((path, Path("run") / name))
    return files


def stable_copy(source, target):
    source = Path(source)
    before = source.stat()
    require(stat.S_ISREG(before.st_mode), "capture source is not a regular file")
    digest = sha(source)
    target.parent.mkdir(parents=True, exist_ok=True)
    with source.open("rb") as original, target.open("xb") as copied:
        shutil.copyfileobj(original, copied, 1024 * 1024)
    target.chmod(stat.S_IMODE(before.st_mode))
    after = source.stat()
    require((before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns)
            == (after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns)
            and sha(source) == sha(target) == digest, "source changed during capture: " + str(source))
    return {"source": str(source), "sha256": digest, "bytes": target.stat().st_size,
        "source_mode": stat.S_IMODE(before.st_mode),
        "source_symlink_target": os.readlink(source) if source.is_symlink() else None}


def preserve(destination, files, assessment, scripts, frozen, frozen_sha, root):
    require(destination.resolve() == destination and not destination.exists(), "capture destination must be canonical and unused")
    require(len({str(relative) for _, relative in files}) == len(files), "duplicate capture destination")
    for _, relative in files:
        require(not relative.is_absolute() and ".." not in relative.parts, "unsafe capture path")
    require(shutil.disk_usage(destination.parent).free >= sum(p.stat().st_size for p, _ in files) + (2 << 30),
        "capture needs payload size plus2GiB headroom")
    destination.mkdir()
    captured = {}
    for source, relative in files:
        captured[relative.as_posix()] = stable_copy(source, destination / relative)
    for script in scripts:
        captured[script.name] = stable_copy(script, destination / script.name)
    verify_bundle(frozen, frozen_sha)
    require_stopped(root)
    # Every evidence file is checked again after the full copy, not just at its individual boundary.
    for row in captured.values():
        require(sha(row["source"]) == row["sha256"], "evidence changed before capture completed")
    assessment.update(qualification="M3_HOLD", performance_claim=False,
        captured_utc=datetime.datetime.now(datetime.timezone.utc).isoformat(), frozen_bundle_sha256=frozen_sha,
        frozen_bundle=str(frozen), source_current_binary_or_m3_promotion=False)
    dump(destination / "assessment.json", assessment)
    dump(destination / "capture.json", {"files": captured, "assessment_sha256": sha(destination / "assessment.json"),
        "qualification": "M3_HOLD", "performance_claim": False,
        "scope": "Immutable copy of observed evidence; original run status preserved, no workload or behavior execution"})
    print(json.dumps({"capture": str(destination), "status": assessment["status"], "files": len(captured),
        "bytes": sum(row["bytes"] for row in captured.values()), "qualification": "M3_HOLD"}), flush=True)


def capture(arm, work=None):
    require(sys.platform == "linux" and arm in ARMS, "Linux capture requires a known arm")
    work = Path(work) if work else Path(__file__).resolve().parent
    registration = work / "results/skywalker-m3-normalizer/f862b1ba-v3"
    frozen = registration / "frozen"
    root = NAMESPACE / arm
    require(root.resolve(strict=True) == root, "noncanonical run root")
    verify_bundle(frozen, BUNDLE_SHA)
    manifest_path = frozen / (arm + "-prepared.json")
    manifest = read(manifest_path)
    registered_path = registration / (arm + "-registered-result.json")
    registered = read(registered_path)  # Missing/not-yet-finished arms fail before creating a capture.
    result = read(root / "result.json")
    require(registered["arm"] == arm and manifest["run_root"] == str(root)
        and registered["workload_result_sha256"] == sha(root / "result.json"), "registered result is not bound to this arm")
    require(read(root / "manifest.json")["prepared"] == manifest, "run manifest changed")
    require_stopped(root)
    passed = registered["status"] == "REGISTERED_CAPABILITY_PASS"
    if passed:
        require(result["status"] == "CAPABILITY_PROBE_PASS" and result["returncode"] == 0 and not result["timed_out"]
            and result["bep"]["complete"] and result["bep"]["success"] and result["output_oracle"]["status"] == "PASS"
            and result["inputs_unchanged"] and result["binary_unchanged"] and result["shutdown_returncode"] == 0
            and registered["frozen_bundle_unchanged"] and registered["activation"]["status"] == "PASS", "inconsistent cold pass result")
    files = run_files(root, ("shutdown", "normalizer-behavior"))
    for source in (registered_path, registration / (arm + "-resource-admission.json"), manifest_path,
                   frozen / "protocol-registration-v3.json", frozen / "bundle-sha256.json"):
        files.append((source, Path("registration") / source.name))
    artifact = None
    oracle = result.get("output_oracle", {})
    if oracle.get("status") == "PASS":
        source = Path(oracle["argv"][0])
        require(not source.is_symlink() and source.resolve().is_relative_to(root / "base")
            and source.is_file() and sha(source) == oracle["binary_sha256"], "proven cold executable changed")
        relative = Path("executables/normalize_cmd")
        files.append((source, relative))
        artifact = {"file": relative.as_posix(), "sha256": sha(source), "bytes": source.stat().st_size}
    assessment = {"arm": arm, "status": registered["status"], "workload_status": result["status"],
        "returncode": result["returncode"], "shutdown_returncode": result.get("shutdown_returncode"),
        "artifact": artifact, "output_oracle": oracle, "activation": registered.get("activation"),
        "inputs_unchanged": result.get("inputs_unchanged"), "binary_unchanged": result.get("binary_unchanged"),
        "scope": "One pinned cold normalizer build and behavior observation; no graph, performance or general compatibility qualification"}
    preserve(registration / (arm + "-capture"), files, assessment, [Path(__file__).resolve()], frozen, BUNDLE_SHA, root)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("arm", choices=ARMS)
    capture(parser.parse_args().arm)
