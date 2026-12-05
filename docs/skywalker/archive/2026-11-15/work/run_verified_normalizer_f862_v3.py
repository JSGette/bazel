"""Admit one frozen normalizer capability arm; does not qualify M3 or performance."""
import argparse
from collections import Counter
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

REVISION = "f862b1ba782f48a734f89d849104ee4006335ae5"
CANDIDATE = "/home/jgett/skywalker-binaries-20261114/skywalker-f862b1ba-linux-x86_64"
CANDIDATE_SHA = "d0c769b452041fa311b9f6b3dc71309985cae74feb2fb3828fb25e024fb80ae7"
ORIGINAL_BUNDLE_SHA = "d52f7890607727f72868e132f8d963c21d70725e3a1630e5a534a1b5a02282bb"
ORIGINAL_MANIFEST_SHA = "42ae9f16a6401e14f4a3e033edc03ca41d18992f9be471a064987cabc2c6380b"
NAMESPACE = Path("/home/jgett/skywalker-m3-normalizer-20261114/f862b1ba-v3")
ARMS = ("upstream", "candidate", "candidate_action_paging_zero")
LABEL = "//pkg/networkdevice/profile/profiledefinition/normalize_cmd:normalize_cmd"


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


def verify_files(root, digest, *, legacy_bytecode=False):
    require(root.resolve() == root, "bundle path is not canonical")
    require(sha(root / "bundle-sha256.json") == digest, "bundle index changed")
    bundle = read(root / "bundle-sha256.json")
    for name, expected in bundle["files"].items():
        relative = Path(name)
        require(not relative.is_absolute() and ".." not in relative.parts, "unsafe bundle member")
        path = root / relative
        require(path.resolve().is_relative_to(root) and sha(path) == expected, "bundle member changed: " + name)
    actual = {p.relative_to(root).as_posix() for p in root.rglob("*")
              if p.is_file() and p != root / "bundle-sha256.json"}
    extras = actual - set(bundle["files"])
    allowed = {"skywalker/scripts/skywalker/__pycache__/" + name + ".cpython-312.pyc"
               for name in ("benchmark", "m3_normalizer", "workload_commands")} if legacy_bytecode else set()
    require(not (set(bundle["files"]) - actual) and extras <= allowed, "unregistered or missing bundle files")
    bundle["excluded_legacy_bytecode"] = sorted(extras)
    return bundle


def flags(arm):
    require(arm in ARMS, "unknown arm")
    if arm == "upstream":
        return []
    result = ["--experimental_skywalker", "--experimental_skywalker_trace",
              "--experimental_skywalker_target_window=1"]
    if arm == "candidate_action_paging_zero":
        result += ["--experimental_skywalker_page_action_values",
                   "--experimental_skywalker_action_payload_target_bytes=0"]
    return result


def command_from_original(original, arm):
    """Allow only root, binary, and registered candidate flags to differ from the pinned command."""
    root, old_root = NAMESPACE / arm, original["run_root"]
    def relocate(value):
        if isinstance(value, str):
            return value.replace(old_root, str(root))
        if isinstance(value, list):
            return [relocate(item) for item in value]
        if isinstance(value, dict):
            return {key: relocate(item) for key, item in value.items()}
        return value
    command = relocate(original["commands"][0])
    binary = original["binary"] if arm == "upstream" else CANDIDATE
    for field in ("argv", "shutdown_argv"):
        command[field][0] = binary
    at = command["argv"].index("--")
    command["argv"][at:at] = flags(arm)
    return command


def validate_manifest(manifest, original, arm):
    root = NAMESPACE / arm
    require(root.is_absolute() and root.resolve() == root and not root.exists() and not root.is_symlink(),
            "owned root must be canonical and unused")
    require(manifest["arm"] == arm and manifest["run_root"] == str(root)
            and manifest["status"] == "PREPARED_NOT_EXECUTED", "registration identity differs")
    require(manifest["commands"] == [command_from_original(original, arm)], "command differs from pinned substitutions")
    require("shared_repository_caches" not in manifest, "normalizer caches must be isolated")
    binary, digest = ((original["binary"], original["binary_sha256"]) if arm == "upstream"
                      else (CANDIDATE, CANDIDATE_SHA))
    require(manifest["binary"] == binary and manifest["binary_sha256"] == digest
            and manifest["candidate_commit"] == (None if arm == "upstream" else REVISION), "binary provenance differs")
    require(manifest["qualification"] == "M3_HOLD" and manifest["performance_claim"] is False
            and manifest["build_timeout_seconds"] == 900, "capability scope or watchdog differs")
    return root


def activation(root, arm):
    lines = (root / "console.log").read_text(errors="replace").splitlines()
    events = [json.loads(line.split("SKYWALKER ", 1)[1]) for line in lines if "SKYWALKER {" in line]
    marker = "SkyWalker cumulative async action-payload snapshot (publication may be pending): "
    snapshots = [line.split(marker, 1)[1] for line in lines if marker in line]
    unsupported = [line for line in lines if "SkyWalker cumulative unsupported registration attempts: " in line]
    counters = None
    if arm == "upstream":
        require(not events and not snapshots and not unsupported, "candidate telemetry appeared in control")
    else:
        require(events and events[0]["event"] == "request_started" and events[0]["subject"] == "target_window=1"
                and events[-1]["event"] == "request_completed" and events[-1]["subject"] == "targets=1",
                "missing traced window-one request endpoints")
        counts = Counter(e["event"] for e in events)
        require(counts["request_started"] == counts["request_completed"] == 1
                and len({e["invocation"] for e in events}) == 1
                and all(type(e["sequence"]) is int for e in events)
                and [e["sequence"] for e in events] == list(range(1, len(events) + 1)), "trace identity/sequence differs")
        for kind in ("target_admitted", "target_completed"):
            require([e["subject"] for e in events if e["event"] == kind] == [LABEL], "target trace differs: " + kind)
        require(next(i for i,e in enumerate(events) if e["event"] == "target_admitted")
                < next(i for i,e in enumerate(events) if e["event"] == "target_completed"), "completion precedes admission")
        if arm == "candidate_action_paging_zero":
            require(len(snapshots) == 1, "expected one action-payload runtime snapshot")
            match = re.fullmatch(r"Snapshot\[(.*)\]", snapshots[0])
            require(match is not None, "malformed action-payload snapshot")
            fields = match.group(1).split(", ")
            require(all(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*=[0-9]+", f) for f in fields), "malformed payload counters")
            counters = {f.split("=")[0]: int(f.split("=")[1]) for f in fields}
            require(len(counters) == len(fields) and counters.get("deserializations", 0) > 0
                    and counters.get("evictions", 0) > 0 and counters.get("encodedResidentTargetBytes") == 0
                    and counters.get("failures") == 0 and all(value == 0 for key,value in counters.items()
                    if key.lower().endswith("failures")), "forced paging runtime requirements failed")
        else:
            require(not snapshots and not unsupported, "ordinary candidate unexpectedly paged actions")
    return {"status": "PASS", "events": events, "action_payload_snapshot": counters,
            "unsupported_registration_attempts": unsupported, "scope": "Activation only; semantic coverage remains incomplete"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("arm", choices=ARMS)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--bundle-sha256", required=True)
    args = parser.parse_args()
    require(sys.platform == "linux", "Linux capability runner required")
    sys.dont_write_bytecode = True
    frozen = args.bundle.absolute()
    bundle = verify_files(frozen, args.bundle_sha256)
    require(sha(__file__) == bundle["files"]["run_verified_normalizer_f862_v3.py"], "admission runner changed")
    original_path = frozen / "provenance/original-upstream.json"
    require(sha(original_path) == ORIGINAL_MANIFEST_SHA, "original command changed")
    manifest_path = frozen / (args.arm + "-prepared.json")
    manifest = read(manifest_path)
    root = validate_manifest(manifest, read(original_path), args.arm)
    ancestor = root.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    disk = shutil.disk_usage(ancestor)
    require(disk.free >= 25 * 1024**3, "less than 25 GiB free on the output filesystem")
    active = []
    for process in Path("/proc").iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / "cmdline").read_bytes().split(b"\0")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if any(a in (b"build", b"test") for a in argv) and any(a.startswith(b"--output_base=") for a in argv):
            active.append(process.name)
    require(not active, "overlapping native clients: " + str(active))
    require(sha(manifest["binary"]) == manifest["binary_sha256"], "binary changed")
    dump(frozen.parent / (args.arm + "-resource-admission.json"), {
        "arm": args.arm, "utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "bundle_sha256": args.bundle_sha256, "manifest_sha256": sha(manifest_path),
        "output_filesystem_observation_path": str(ancestor), "free_disk_bytes": disk.free,
        "concurrent_native_clients_observed": active, "qualification": "M3_HOLD", "performance_claim": False,
        "resource_scope": "Original scheduling/JVM flags, not hard cgroup ceilings"})
    result = {"status": "CAPABILITY_PROBE_FAILED_OR_INCOMPLETE", "arm": args.arm,
              "qualification": "M3_HOLD", "performance_claim": False}
    try:
        ran = subprocess.run([sys.executable, "-B", str(frozen / "skywalker/scripts/skywalker/workload_smoke.py"),
                              str(manifest_path), "datadog_normalizer"], check=False)
        result.update(runner_returncode=ran.returncode, workload_result_sha256=sha(root / "result.json"))
        underlying = read(root / "result.json")
        result["workload_status"] = underlying["status"]
        result["activation"] = activation(root, args.arm)
        verify_files(frozen, args.bundle_sha256)
        result["frozen_bundle_unchanged"] = True
        if ran.returncode == 0 and underlying["status"] == "CAPABILITY_PROBE_PASS":
            result["status"] = "REGISTERED_CAPABILITY_PASS"
    except Exception as error:
        result["error"] = type(error).__name__ + ": " + str(error)
    dump(frozen.parent / (args.arm + "-registered-result.json"), result)
    print(json.dumps({"arm": args.arm, "status": result["status"], "evidence": str(root)}), flush=True)
    return 0 if result["status"] == "REGISTERED_CAPABILITY_PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
