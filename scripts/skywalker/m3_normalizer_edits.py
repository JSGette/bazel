"""Six toplevel source-invalidation capability cells; no performance or M3 qualification.

Every cell owns one stable source copy. Only its registered file changes between three
same-daemon builds. Candidate cells require an independently sealed upstream differential.
Historical helpers and immutable source/cache seeds are never modified.
"""
import argparse
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import time
import uuid
from urllib.parse import urlparse
from urllib.request import url2pathname

import m3_normalizer_reuse as reuse

require, sha, read, dump = reuse.require, reuse.sha, reuse.read, reuse.dump
SCHEMA = "skywalker-normalizer-edits-v1"
PASS = "NORMALIZER_EDIT_CAPABILITY_PASS"
NORMALIZER = "//pkg/networkdevice/profile/profiledefinition/normalize_cmd:normalize_cmd"
SCHEMA_TARGET = "//pkg/networkdevice/profile/profiledefinition/schema_cmd:schema_cmd"
TARGETS = [NORMALIZER, SCHEMA_TARGET]
BASENAMES = {NORMALIZER: "normalize_cmd", SCHEMA_TARGET: "schema_cmd"}
PREFIX = "pkg/networkdevice/profile/profiledefinition/"
PATCHES = {
    "local": {
        "path": PREFIX + "normalize_cmd/cmd/root.go",
        "before": "\tif useJSON {\n\t\tvar err error\n",
        "after": '\tif useJSON {\n\t\tdef.Description = "SkyWalker local edit: " + def.Description\n\t\tvar err error\n',
        "base_sha256": "83451eb4e1077350671f48ac8d6e355339ea630dd945c0f19214c6cc73d7e55f",
        "edited_sha256": "fc4bfbf0c5f4186f9c3d769300ef8839fad3c79d858d8f86a4bf56c93db42fbd",
        "base_bytes": 3701, "edited_bytes": 3764,
        "compile_target": "//" + PREFIX + "normalize_cmd/cmd:cmd",
    },
    "shared": {
        "path": PREFIX + "profile_definition.go",
        "before": '\tDescription  string            `yaml:"description,omitempty" json:"description,omitempty"`\n',
        "after": '\tDescription  string            `yaml:"description,omitempty" json:"description_skywalker_shared,omitempty"`\n',
        "base_sha256": "ad27b044641ec3b70f02c78517614fcedbb9cb0c6d170c1bf8199178a358df58",
        "edited_sha256": "223eed364972beaa66efdde8a5b9dbdcda04a6ea0eb3d9e7aa6c489302b5c832",
        "base_bytes": 3334, "edited_bytes": 3351,
        "compile_target": "//pkg/networkdevice/profile/profiledefinition:profiledefinition",
    },
}
CASES = tuple(f"{kind}-{arm}" for kind in PATCHES for arm in reuse.ARMS)
PHASES = ("baseline", "edited", "edited-noop")
FILES = tuple(dict.fromkeys((*reuse.FILES, "m3_normalizer_edits.py",
    "test_m3_normalizer_edits.py", "m3-normalizer-edits-v1-template.json")))
UNQUALIFIED = ["performance", "minimal output mode", "durable publication endpoint",
               "whole-closure identity", "transitive native heap", "M3 completion"]


def helpers():
    return reuse.helpers()


def case_parts(case):
    require(case in CASES, "unregistered edit case")
    return next((kind, arm) for kind in PATCHES for arm in reuse.ARMS if case == f"{kind}-{arm}")


def runtime_hashes():
    return {name: sha(Path(__file__).with_name(name)) for name in FILES}


def source_record(base):
    return {"snapshot": base["cwd"], "readonly": True,
            "inventory": base["inventory"], "inventory_sha256": base["inventory_sha256"]}


def seed_context(seed):
    require(seed["sha256"] == reuse.SEED_BUNDLE_SHA, "different immutable baseline seed")
    frozen = Path(seed["path"])
    reuse.verify_bundle(frozen, seed["sha256"])
    original = read(frozen / "provenance/upstream-cold-prepared.json")
    base = original["commands"][0]
    require(base["source_revision"] == reuse.SOURCE_REVISION and base["git_tree"] == reuse.SOURCE_TREE,
            "source revision/tree differs")
    proof = read(frozen / "provenance/seed-proof.json")
    require(proof["status"] == "PROVEN_SEED_NOT_A_WARM_COHORT_RESULT", "unproven baseline seed")
    inventory = frozen / "provenance/seed-disk-cache.jsonl"
    helpers().m3_normalizer_warm.verify_cache(proof["baseline"]["root"], inventory,
        proof["baseline"]["inventory_sha256"], readonly=True)
    helpers().workload_commands.verify_snapshot(source_record(base))
    return frozen, original, base, proof, inventory


def baseline_behavior(frozen, base):
    return {"normalizer": read(frozen / "provenance/seed/normalizer-behavior/result.json")["output"],
            "schema": read(Path(base["cwd"]) / PREFIX / "schema/profile_rc_schema.json")}


def prepare(namespace, candidate_provenance, seed):
    frozen, original, base, _, _ = seed_context(seed)
    provenance = read(candidate_provenance)
    template = read(Path(__file__).with_name("m3-normalizer-edits-v1-template.json"))
    candidate = {key: provenance[key] for key in ("revision", "binary", "binary_sha256")}
    candidate["provenance"] = {"path": str(Path(candidate_provenance).resolve()),
                               "sha256": sha(candidate_provenance)}
    return {**template, "namespace": str(Path(namespace).absolute()), "candidate": candidate,
            "upstream": {"binary": original["binary"], "binary_sha256": original["binary_sha256"]},
            "base_command": base, "seed_bundle": {"path": str(frozen), "sha256": seed["sha256"]},
            "runtime_files": runtime_hashes(), "patches": PATCHES,
            "baseline_behavior": baseline_behavior(frozen, base)}


def phase_command(base, root, arm, phase, binary):
    require(phase in PHASES, "unknown edit phase")
    command = helpers().m3_normalizer_warm.phase_command(base, root, "toplevel", phase)
    split = command["argv"].index("--")
    require(command["argv"][split + 1:] == [NORMALIZER], "seed target differs")
    command["argv"][split:] = [*reuse.flags(arm), "--", *TARGETS]
    command["argv"][0] = command["shutdown_argv"][0] = binary
    command["cwd"] = str(root / "source")
    command["source_scope"] = "Owned stable source view; exact staged inventory, not original readonly cwd"
    return command


def validate(manifest, case, oracle=None):
    kind, arm = case_parts(case)
    template = read(Path(__file__).with_name("m3-normalizer-edits-v1-template.json"))
    for key in ("schema", "status", "cases", "targets", "phases", "mode", "timeouts",
                "qualification", "performance_claim", "unqualified", "protocol"):
        require(manifest.get(key) == template[key], "registration scope differs: " + key)
    require(manifest.get("runtime_files") == runtime_hashes(), "runtime dependency bytes changed")
    require(manifest.get("patches") == PATCHES, "mutation bytes changed")
    frozen, original, base, proof, inventory = seed_context(manifest["seed_bundle"])
    require(manifest["base_command"] == base, "baseline command drift")
    require(manifest["baseline_behavior"] == baseline_behavior(frozen, base), "baseline behavior drift")
    require(manifest["upstream"] == {"binary": original["binary"], "binary_sha256": original["binary_sha256"]},
            "upstream binary binding changed")
    candidate = manifest["candidate"]
    require(re.fullmatch(r"[0-9a-f]{40}", candidate["revision"]), "candidate revision is not immutable")
    require(sha(candidate["provenance"]["path"]) == candidate["provenance"]["sha256"], "provenance changed")
    pinned = read(candidate["provenance"]["path"])
    require(all(pinned[key] == candidate[key] for key in ("revision", "binary", "binary_sha256")),
            "candidate build proof differs")
    for record in (manifest["upstream"], candidate):
        binary = Path(record["binary"])
        require(binary.is_absolute() and binary.resolve() == binary and sha(binary) == record["binary_sha256"],
                "binary changed or noncanonical")
    namespace = Path(manifest["namespace"])
    require(namespace.is_absolute() and namespace.resolve() == namespace and not namespace.is_symlink()
            and re.fullmatch(r"/home/[^/]+/skywalker-m3-normalizer-edits-[^/]+/[^/]+", str(namespace)),
            "invalid owned edit namespace")
    root = namespace / case
    require(not root.exists() and not root.is_symlink(), "case root already used")
    for source in (Path(base["cwd"]), Path(proof["baseline"]["root"]), frozen):
        require(not root.is_relative_to(source) and not source.is_relative_to(namespace), "source/seed overlap")
    reference = verify_upstream_oracle(manifest, oracle) if arm != "upstream" else None
    selected = manifest["upstream"] if arm == "upstream" else candidate
    commands = {phase: phase_command(base, root, arm, phase, selected["binary"]) for phase in PHASES}
    return {"kind": kind, "arm": arm, "root": root, "base": base, "frozen": frozen,
            "proof": proof, "inventory": inventory, "selected": selected, "commands": commands,
            "reference": reference}


def inventory_delta(before, after, kind):
    patch = PATCHES[kind]
    require(set(before) == set(after), "source membership changed")
    changed = [path for path in before if before[path] != after[path]]
    require(changed == [patch["path"]], "source change is not exactly the registered path")
    old, new = before[changed[0]], after[changed[0]]
    require(old["kind"] == new["kind"] == "file" and old["mode"] == new["mode"], "source kind/mode changed")
    require(old["sha256"] == patch["base_sha256"] and old["size"] == patch["base_bytes"]
            and new["sha256"] == patch["edited_sha256"] and new["size"] == patch["edited_bytes"],
            "source bytes differ from exact patch")
    return {"path": changed[0], "before": old, "after": new}


def copy_source(original, destination):
    original, destination = Path(original), Path(destination)
    require(original.resolve() == original and not destination.exists() and not destination.is_symlink(),
            "source copy paths unsafe or reused")
    before = helpers().benchmark.snapshot(original)
    for name, row in before.items():
        if row["kind"] == "symlink":
            require(not Path(row["target"]).is_absolute()
                    and (original / name).resolve().is_relative_to(original), "source symlink escapes view")
    shutil.copytree(original, destination, symlinks=True, copy_function=shutil.copyfile)
    # copyfile does not preserve file modes; restore exact inventory modes, never hardlink aliases.
    for name, row in before.items():
        if row["kind"] == "file":
            copied = destination / name
            copied.chmod(row["mode"])
            require((copied.stat().st_dev, copied.stat().st_ino)
                    != ((original / name).stat().st_dev, (original / name).stat().st_ino), "hardlinked source")
    require(helpers().benchmark.snapshot(destination) == before, "source copy inventory differs")
    require(helpers().benchmark.snapshot(original) == before, "original source changed during copy")
    return before


def apply_edit(source, kind):
    patch = PATCHES[kind]
    path = Path(source) / patch["path"]
    require(path.resolve() == path and not path.is_symlink() and path.is_file(), "unsafe mutation path")
    data = path.read_bytes()
    old, new = patch["before"].encode(), patch["after"].encode()
    require(len(data) == patch["base_bytes"] and hashlib.sha256(data).hexdigest() == patch["base_sha256"]
            and data.count(old) == 1, "mutation preimage/anchor changed")
    changed = data.replace(old, new, 1)
    require(len(changed) == patch["edited_bytes"]
            and hashlib.sha256(changed).hexdigest() == patch["edited_sha256"], "mutation postimage differs")
    metadata = path.stat()
    try:
        path.chmod(stat.S_IMODE(metadata.st_mode) | stat.S_IWUSR)
        with path.open("wb") as stream:
            stream.write(changed)
            stream.flush()
            os.fsync(stream.fileno())
    finally:
        path.chmod(stat.S_IMODE(metadata.st_mode))
    after = path.stat()
    require(after.st_size != metadata.st_size and after.st_mtime_ns != metadata.st_mtime_ns,
            "source edit lacks an observable size/mtime change")
    return {"path": patch["path"], "before_mtime_ns": metadata.st_mtime_ns,
            "after_mtime_ns": after.st_mtime_ns, "sha256": sha(path)}


def actions(path):
    result, seen = [], set()
    for row in helpers().m3_normalizer_warm.records(path):
        identity = reuse.action_id(row)
        require(identity not in seen and len(seen) < 128, "duplicate/excessive edit actions")
        seen.add(identity)
        cached, runner = row.get("cacheHit", False), row.get("runner")
        require(type(cached) is bool and isinstance(runner, str) and runner, "missing runner/cache classification")
        require((runner == "disk cache hit") == cached and "remote" not in runner.lower(), "unexpected cache/runner")
        result.append({"identity": [identity[0], identity[1], list(identity[2])],
                       "outputs": reuse.output_fingerprint(row), "cache_hit": cached, "runner": runner,
                       "actual_outputs": sorted(row["actualOutputs"], key=lambda item: item["path"])})
    return sorted(result, key=lambda row: json.dumps(row["identity"]))


def check_edit_actions(kind, rows):
    physical = [row["identity"] for row in rows if not row["cache_hit"]]
    require(sum(row[:2] == ["GoCompilePkg", PATCHES[kind]["compile_target"]] for row in physical) == 1,
            "edited package lacks exactly one physical compiler")
    expected_links = TARGETS if kind == "shared" else [NORMALIZER]
    require(sorted(row[1] for row in physical if row[0] == "GoLink") == sorted(expected_links),
            "changed consumers lack exact physical links")


def check_sequence(identities, metrics):
    require(len(identities) == len(metrics) == 3 and len(set(identities)) == 1, "edit changed its daemon")
    require(len({row["instance_id"] for row in metrics}) == 1
            and len({row["invocation"] for row in metrics}) == 3
            and [row["num_builds"] for row in metrics] == [1, 2, 3], "edit invocation sequence differs")


def activation(phase, arm):
    events, counters, unsupported = [], [], []
    marker = "SkyWalker cumulative async action-payload snapshot (publication may be pending): "
    for line in (Path(phase) / "console.log").read_text(errors="replace").splitlines():
        if "SKYWALKER {" in line:
            events.append(reuse.loads(line.split("SKYWALKER ", 1)[1]))
        if marker in line:
            match = re.fullmatch(r"Snapshot\[(.*)\]", line.split(marker, 1)[1].strip())
            require(match is not None, "malformed payload telemetry")
            fields = match[1].split(", ")
            require(all(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*=[0-9]+", field) for field in fields), "invalid counters")
            row = {name: int(value) for name, value in (field.split("=") for field in fields)}
            require(len(row) == len(fields), "duplicate counters")
            counters.append(row)
        if "SkyWalker cumulative unsupported registration attempts: " in line:
            unsupported.append(line)
    if arm == "upstream":
        require(not events and not counters and not unsupported, "upstream emitted candidate telemetry")
    else:
        require(events and events[0]["event"] == "request_started" and events[0]["subject"] == "target_window=1"
                and events[-1]["event"] == "request_completed" and events[-1]["subject"] == "targets=2", "trace endpoints differ")
        require(len({row["invocation"] for row in events}) == 1
                and all(type(row["sequence"]) is int for row in events)
                and [row["sequence"] for row in events] == list(range(1, len(events) + 1))
                and sum(row["event"] == "request_started" for row in events) == 1
                and sum(row["event"] == "request_completed" for row in events) == 1, "trace identity differs")
        request_id = events[0]["invocation"]
        require(str(uuid.UUID(request_id)) == request_id, "invalid request UUID")
        active = set()
        for row in events:
            if row["event"] == "target_admitted":
                require(not active, "window-one target admissions overlap")
                active.add(row["subject"])
            elif row["event"] == "target_completed":
                require(row["subject"] in active, "target completed without active admission")
                active.remove(row["subject"])
        require(not active, "request ended with an active target")
        for event in ("target_admitted", "target_completed"):
            require([row["subject"] for row in events if row["event"] == event] == TARGETS, "target trace differs")
        for target in TARGETS:
            require(next(i for i, row in enumerate(events) if row["event"] == "target_admitted" and row["subject"] == target)
                    < next(i for i, row in enumerate(events) if row["event"] == "target_completed" and row["subject"] == target),
                    "target completed before admission")
        if arm == "candidate_action_paging_zero":
            require(len(counters) == 1 and counters[0].get("encodedResidentTargetBytes") == 0
                    and counters[0].get("failures") == 0
                    and "deserializations" in counters[0] and "evictions" in counters[0]
                    and all(value == 0 for key, value in counters[0].items() if key.lower().endswith("failures")),
                    "paging failure/target differs")
        else:
            require(not counters and not unsupported, "ordinary candidate unexpectedly paged")
    return {"events": events, "counters": counters, "unsupported": unsupported,
            "scope": "Activation only; unsupported observations preserved, no closure or reclamation claim"}


def outputs(root, phase, *, replay=False):
    h = helpers()
    path = phase / "bep.jsonl"
    status = h.benchmark.bep_result(path, TARGETS, TARGETS)
    require(status["complete"] and status["success"], "BEP target closure failed")
    completed, named = {}, {}
    for event in h.m3_normalizer_warm.records(path):
        label = event.get("id", {}).get("targetCompleted", {}).get("label")
        if label in TARGETS and "completed" in event:
            require(label not in completed, "duplicate target completion")
            completed[label] = event["completed"]
        if "namedSetOfFiles" in event:
            key = event["id"]["namedSet"]["id"]
            require(key not in named and len(named) < 4096, "duplicate/excessive output sets")
            named[key] = event["namedSetOfFiles"]
    result = {}
    if not replay:
        (phase / "executables").mkdir()
    for label in TARGETS:
        record = completed[label]
        groups = [group for group in record.get("outputGroup", []) if group.get("name") == "default"]
        require(record.get("success") is True and len(groups) == 1 and not groups[0].get("incomplete"), "default output group differs")
        pending = [(edge["id"], False) for edge in groups[0].get("fileSets", [])]
        active, visited, selected = set(), set(), []
        while pending:
            key, leaving = pending.pop()
            if leaving:
                active.remove(key)
                visited.add(key)
                continue
            require(key not in active and key in named, "cyclic/missing output set")
            if key in visited:
                continue
            active.add(key)
            pending.append((key, True))
            pending.extend((edge["id"], False) for edge in named[key].get("fileSets", []))
            selected.extend(row for row in named[key].get("files", []) if Path(row.get("name", "")).name == BASENAMES[label])
        require(len(selected) == 1, "expected one reachable executable")
        record = selected[0]
        uri = urlparse(record.get("uri", ""))
        require(uri.scheme == "file" and not uri.netloc and not uri.query and not uri.fragment, "nonlocal executable")
        binary = Path(url2pathname(uri.path))
        require(binary.is_absolute() and binary.is_relative_to(root / "base") and ".." not in binary.parts,
                "executable escapes owned output base")
        relative = "/".join(record.get("pathPrefix", []) + [record["name"]])
        h.m3_normalizer_warm.safe_relative(relative)
        require(relative.startswith("bazel-out/") and binary.as_posix().endswith("/" + relative), "output path binding differs")
        observation_path = phase / (BASENAMES[label] + "-lstat.json")
        if replay:
            observation = read(observation_path)
        else:
            require(binary.resolve().is_relative_to(root / "base") and stat.S_ISREG(binary.lstat().st_mode),
                    "materialized output is not an owned regular file")
            observation = {"present": True, "bytes": binary.stat().st_size, "allocated_bytes": binary.stat().st_blocks * 512}
            dump(observation_path, observation)
        require(observation.get("present") is True and type(observation.get("bytes")) is int
                and observation["bytes"] > 0 and type(observation.get("allocated_bytes")) is int
                and observation["allocated_bytes"] >= 0, "invalid materialization observation")
        require(re.fullmatch(r"[0-9a-f]{64}", record.get("digest", ""))
                and reuse.integer(record.get("length")) == observation["bytes"], "BEP executable digest/length differs")
        retained = phase / "executables" / BASENAMES[label]
        if not replay:
            require(sha(binary) == record["digest"], "materialized executable digest differs")
            shutil.copyfile(binary, retained)
            retained.chmod(0o555)
        require(not retained.is_symlink() and retained.stat().st_size == observation["bytes"]
                and sha(retained) == record["digest"], "retained executable differs")
        result[label] = {"path": relative, "sha256": record["digest"], "bytes": observation["bytes"]}
    return result


def expected_behavior(baseline, kind):
    result = copy.deepcopy(baseline)
    if kind == "local":
        result["normalizer"]["description"] = "SkyWalker local edit: " + result["normalizer"]["description"]
    else:
        result["normalizer"]["description_skywalker_shared"] = result["normalizer"].pop("description")
        properties = result["schema"]["$defs"]["ProfileDefinition"]["properties"]
        properties["description_skywalker_shared"] = properties.pop("description")
    return result


def behavior_commands(phase):
    probe = phase / "behavior"
    return {
        "normalizer": [str(phase / "executables/normalize_cmd"), "--json", "--outdir", str(probe / "normalized"), str(probe / "switch.yaml")],
        "schema": [str(phase / "executables/schema_cmd"), "--output", str(probe / "schema.json")],
    }


def read_behavior(phase, baseline):
    probe = phase / "behavior"
    for name, argv in behavior_commands(phase).items():
        record = read(probe / (name + "-process.json"))
        require(record == {"argv": argv, "returncode": 0}, "behavior process evidence differs")
        require((probe / (name + ".stderr")).read_bytes() == b"", "behavior stderr differs")
        expected = b"" if name == "normalizer" else ("File generated at " + str(probe / "schema.json") + "\n").encode()
        require((probe / (name + ".stdout")).read_bytes() == expected, "unexpected behavior stdout")
    source, outdir = probe / "switch.yaml", probe / "normalized"
    require(source.read_bytes() == helpers().m3_normalizer.INPUT
            and sorted(path.name for path in outdir.iterdir()) == ["switch.json"], "behavior mutated input/output membership")
    value = {"normalizer": read(outdir / "switch.json"), "schema": read(probe / "schema.json")}
    if phase.name == "baseline":
        require(value == baseline, "baseline full behavior differs from pinned seed/source")
    return {"value": value, "normalizer_sha256": sha(outdir / "switch.json"), "schema_sha256": sha(probe / "schema.json")}


def behavior(phase, environment, baseline):
    probe = phase / "behavior"
    probe.mkdir()
    source, outdir = probe / "switch.yaml", probe / "normalized"
    source.write_bytes(helpers().m3_normalizer.INPUT)
    outdir.mkdir()
    for name, argv in behavior_commands(phase).items():
        try:
            ran = subprocess.run(argv, cwd=probe, env=environment, capture_output=True, timeout=30)
        except subprocess.TimeoutExpired as failure:
            (probe / (name + ".stdout")).write_bytes(failure.stdout or b"")
            (probe / (name + ".stderr")).write_bytes(failure.stderr or b"")
            dump(probe / (name + "-process.json"), {"argv": argv, "returncode": None, "timed_out": True})
            raise ValueError("behavior command timed out") from failure
        (probe / (name + ".stdout")).write_bytes(ran.stdout)
        (probe / (name + ".stderr")).write_bytes(ran.stderr)
        dump(probe / (name + "-process.json"), {"argv": argv, "returncode": ran.returncode})
        require(ran.returncode == 0 and not ran.stderr, "behavior command failed")
        expected = b"" if name == "normalizer" else ("File generated at " + str(probe / "schema.json") + "\n").encode()
        require(ran.stdout == expected, "unexpected behavior stdout")
    result = read_behavior(phase, baseline)
    dump(probe / "value.json", result["value"])
    return result


def phase_summary(root, phase, arm, environment, baseline, *, replay=False):
    artifact = outputs(root, phase, replay=replay)
    rows = actions(phase / "execution.json")
    for label, output in artifact.items():
        producers = [row for row in rows if row["identity"][:2] == ["GoLink", label]]
        require(len(producers) <= 1, "duplicate executable link")
        if producers:
            require(output["path"] in producers[0]["identity"][2], "link output mismatch")
            produced = [item for item in producers[0]["actual_outputs"] if item["path"] == output["path"]]
            require(len(produced) == 1 and produced[0]["digest"]["hash"] == output["sha256"]
                    and reuse.integer(produced[0]["digest"]["sizeBytes"]) == output["bytes"],
                    "link producer digest differs from materialized BEP output")
        if phase.name == "baseline":
            require(len(producers) == 1, "baseline lacks executable producer/cache evidence")
    metrics = reuse.build_metrics(phase / "bep.jsonl")
    active = activation(phase, arm)
    # SkyWalkerRequest creates its own UUID. It is not the BEP build invocation UUID;
    # each domain is checked independently within this phase's owned raw evidence.
    observed_behavior = read_behavior(phase, baseline) if replay else behavior(phase, environment, baseline)
    require(all(sha(phase / "executables" / BASENAMES[label]) == output["sha256"]
                for label, output in artifact.items()), "behavior changed an executable")
    return {"outputs": artifact, "actions": rows, "metrics": metrics,
            "activation": active, "behavior": observed_behavior}


def differential(phases, kind):
    base, edited, noop = (phases[name] for name in PHASES)
    require(edited["behavior"]["value"] == expected_behavior(base["behavior"]["value"], kind), "mutant behavior differs")
    require(noop["behavior"] == edited["behavior"] and noop["outputs"] == edited["outputs"], "mutant no-op outputs changed")
    require(not noop["actions"] and all(name == "BazelWorkspaceStatusAction" and value <= 1
        for name, value in noop["metrics"]["actions"].items()), "mutant no-op executed actions")
    check_edit_actions(kind, edited["actions"])
    for label in TARGETS:
        changed = base["outputs"][label]["sha256"] != edited["outputs"][label]["sha256"]
        require(changed == (kind == "shared" or label == NORMALIZER), "consumer binary change differs")
    return {name: {"outputs": phases[name]["outputs"], "actions": phases[name]["actions"],
                   "logical_actions": phases[name]["metrics"]["actions"], "behavior": phases[name]["behavior"]}
            for name in PHASES}


def evidence_files(root):
    allowed = (*PHASES, "final-shutdown", "inventories")
    result = {}
    for name in ("manifest.json", "admission.json"):
        path = root / name
        if path.exists():
            require(not path.is_symlink() and path.resolve().is_relative_to(root), "evidence path escapes cell")
            result[name] = {"sha256": sha(path), "bytes": path.stat().st_size}
    for name in allowed:
        for path in sorted((root / name).rglob("*")):
            require(not path.is_symlink() and path.resolve().is_relative_to(root), "evidence path escapes cell")
            if path.is_file():
                result[path.relative_to(root).as_posix()] = {"sha256": sha(path), "bytes": path.stat().st_size}
    return result


def verify_case(root):
    index = read(root / "evidence.json")
    require(index == evidence_files(root), "sealed case evidence changed")
    result = read(root / "result.json")
    require(result["status"] == PASS and result["evidence_sha256"] == sha(root / "evidence.json"), "case not sealed PASS")
    recorded = read(root / "manifest.json")
    manifest = recorded["manifest"]
    require(result["manifest_sha256"] == manifest_digest(manifest) and recorded["case"] == result["case"], "case manifest changed")
    kind, arm = case_parts(result["case"])
    require(kind == result["kind"], "case mutation kind changed")
    selected = manifest["upstream"] if arm == "upstream" else manifest["candidate"]
    expected_commands = {name: phase_command(manifest["base_command"], root, arm, name, selected["binary"])
                         for name in PHASES}
    require(recorded["commands"] == expected_commands, "recorded source view/commands differ")
    identities, metrics = [], []
    cache_ids = None
    source_id = read(root / "inventories/source-view.json")
    for phase in PHASES:
        directory = root / phase
        actual = phase_summary(root, directory, arm, None, manifest["baseline_behavior"], replay=True)
        require(actual == result["phases"][phase], "raw phase evidence differs from assessment")
        metrics.append(actual["metrics"])
        native = read(directory / "native-result.json")
        require(native["argv"] == expected_commands[phase]["argv"]
                and native["cwd"] == expected_commands[phase]["cwd"]
                and native["instance"]["binary_sha256"] == selected["binary_sha256"], "native command/source/binary binding differs")
        identities.append(reuse.server_identity(native, root / "base"))
        current_ids = read(directory / "cache-identities.json")
        require(cache_ids is None or current_ids == cache_ids, "recorded caches changed between phases")
        cache_ids = current_ids
        require(read(directory / "source-view.json") == source_id, "recorded source view changed")
    check_sequence(identities, metrics)
    before, after = read(root / "inventories/baseline.json"), read(root / "inventories/edited.json")
    require(inventory_delta(before, after, kind) == result["source_delta"]
            and read(root / "inventories/final.json") == after, "source inventory proof differs")
    shutdown = read(root / "final-shutdown/native-result.json")
    boundary = read(root / "final-shutdown/daemon-boundary.json")
    require(shutdown["returncode"] == 0 and shutdown["timed_out"] is False
            and shutdown["argv"] == expected_commands["baseline"]["shutdown_argv"]
            and boundary["old_identity_gone"] is True
            and (boundary["server"] is None or boundary["server"].get("status") == "stale"), "shutdown proof differs")
    actual_differential = differential(result["phases"], result["kind"])
    require(result["differential"] == actual_differential, "case differential changed")
    if arm != "upstream":
        reference = verify_upstream_oracle(manifest, recorded.get("upstream_oracle"))
        require(actual_differential == reference["cases"][kind]["differential"],
                "candidate differs from sealed upstream differential")
    return result


def seal_upstream(manifest, output):
    require(manifest["runtime_files"] == runtime_hashes(), "runtime bytes changed before sealing")
    rows = {}
    for kind in PATCHES:
        root = Path(manifest["namespace"]) / f"{kind}-upstream"
        result = verify_case(root)
        require(result["case"] == f"{kind}-upstream" and result["manifest_sha256"] == manifest_digest(manifest), "upstream provenance differs")
        rows[kind] = {"root": str(root), "result_sha256": sha(root / "result.json"),
                      "evidence_sha256": sha(root / "evidence.json"), "differential": result["differential"]}
    value = {"schema": SCHEMA, "status": "UPSTREAM_DIFFERENTIAL_SEALED", "manifest_sha256": manifest_digest(manifest),
             "cases": rows, "qualification": "M3_HOLD", "performance_claim": False}
    dump(output, value)
    return value


def manifest_digest(manifest):
    return hashlib.sha256(json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def verify_upstream_oracle(manifest, oracle):
    require(oracle is not None and sha(oracle["path"]) == oracle["sha256"], "candidate requires pinned sealed upstream oracle")
    value = read(oracle["path"])
    require(value["schema"] == SCHEMA and value["status"] == "UPSTREAM_DIFFERENTIAL_SEALED"
            and value["manifest_sha256"] == manifest_digest(manifest) and set(value["cases"]) == set(PATCHES)
            and value.get("qualification") == "M3_HOLD" and value.get("performance_claim") is False,
            "upstream seal binding differs")
    for kind, row in value["cases"].items():
        root = Path(manifest["namespace"]) / f"{kind}-upstream"
        require(row["root"] == str(root) and sha(root / "result.json") == row["result_sha256"]
                and sha(root / "evidence.json") == row["evidence_sha256"], "upstream proof changed")
        require(read(root / "result.json")["case"] == f"{kind}-upstream",
                "sealed oracle contains a non-upstream case")
        require(verify_case(root)["differential"] == row["differential"], "upstream differential differs")
    return value


def run(manifest, case, registration, oracle=None):
    lifecycle_start = time.monotonic_ns()
    lifecycle_cpu_start = time.process_time_ns()
    costs = reuse.Costs()
    context = costs.call("admission", lambda: validate(manifest, case, oracle))
    root, h = context["root"], helpers()
    require(sys.platform == "linux" and h.benchmark.foreign_builds() == [], "Linux with no other owned build required")
    ancestor = root.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    original = Path(context["base"]["cwd"])
    source_bytes = sum(row.get("size", 0) for row in h.benchmark.snapshot(original).values())
    free = shutil.disk_usage(ancestor).free
    require(free >= (25 << 30) + source_bytes + context["proof"]["baseline"]["logical_bytes"], "insufficient copy/build disk space")
    root.mkdir(parents=True)
    dump(root / "admission.json", {"free_disk_bytes": free, "source_copy_logical_bytes": source_bytes,
        "seed_copy_logical_bytes": context["proof"]["baseline"]["logical_bytes"], "foreign_builds": [],
        "os_cache": "warm/uncontrolled", "qualification": "M3_HOLD", "performance_claim": False})
    (root / "inventories").mkdir()
    for name in ("tmp", "repo-cache", "repo-contents"):
        (root / name).mkdir()
    env = {key: os.environ[key] for key in h.benchmark.SAFE_ENV if key in os.environ}
    env.update(context["commands"]["baseline"]["environment"])
    dump(root / "manifest.json", {"registration": registration, "manifest": manifest, "case": case,
        "commands": context["commands"], "upstream_oracle": oracle, "environment": env})
    result = {"status": "FAILED_OR_INCOMPLETE", "case": case, "kind": context["kind"], "phases": {},
              "manifest_sha256": manifest_digest(manifest), "qualification": "M3_HOLD", "performance_claim": False}
    before = None
    expected = None
    identities, metrics = [], []
    last_identity = None

    def unchanged_registration():
        require(sha(registration["path"]) == registration["sha256"], "registration changed")
        require(sha(context["selected"]["binary"]) == context["selected"]["binary_sha256"], "binary changed")

    try:
        before = costs.call("owned_source_copy", lambda: copy_source(original, root / "source"))
        dump(root / "inventories/baseline.json", before)
        source_id = h.workload_cache.identity(root / "source")
        dump(root / "inventories/source-view.json", source_id)
        expected = before
        clone = costs.call("baseline_seed_copy", lambda: h.m3_normalizer_warm.clone_cache(
            context["proof"]["baseline"]["root"], root / "disk-cache", context["inventory"],
            context["proof"]["baseline"]["inventory_sha256"]))
        dump(root / "inventories/cache-clone.json", clone)
        cache_ids = None
        for phase in PHASES:
            if phase == "edited":
                result["edit"] = apply_edit(root / "source", context["kind"])
                expected = h.benchmark.snapshot(root / "source")
                result["source_delta"] = inventory_delta(before, expected, context["kind"])
                dump(root / "inventories/edited.json", expected)
            require(h.benchmark.snapshot(root / "source") == expected, "source changed between phases")
            require(h.workload_cache.identity(root / "source") == source_id, "source view identity changed")
            unchanged_registration()
            directory = root / phase
            directory.mkdir()
            command = context["commands"][phase]
            native = costs.call(phase + "_native", lambda: h.benchmark.execute(command["argv"], command["cwd"], env,
                directory, manifest["timeouts"]["build_seconds"], str(root / "base"), 0.5))
            native["cwd"] = command["cwd"]
            dump(directory / "native-result.json", native)
            last_identity = reuse.server_identity(native, root / "base")
            identities.append(last_identity)
            require((directory / "profile.json.gz").stat().st_size > 0, "missing profile evidence")
            summary = costs.call(phase + "_oracles", lambda: phase_summary(root, directory, context["arm"], env, manifest["baseline_behavior"]))
            result["phases"][phase] = summary
            metrics.append(summary["metrics"])
            current_ids = reuse.cache_identity(root)
            require(cache_ids is None or current_ids == cache_ids, "cache/output identity changed")
            cache_ids = current_ids
            dump(directory / "cache-identities.json", current_ids)
            dump(directory / "source-view.json", h.workload_cache.identity(root / "source"))
            require(h.benchmark.snapshot(root / "source") == expected, "build/probe modified source")
        check_sequence(identities, metrics)
        result["differential"] = differential(result["phases"], context["kind"])
        if context["reference"] is not None:
            require(result["differential"] == context["reference"]["cases"][context["kind"]]["differential"],
                    "candidate differs from sealed upstream differential")
        result["checks_passed"] = True
    except Exception as error:
        result["error"] = type(error).__name__ + ": " + str(error)
    finally:
        try:
            require(sha(context["selected"]["binary"]) == context["selected"]["binary_sha256"], "shutdown binary changed")
            directory = root / "final-shutdown"
            directory.mkdir()
            command = context["commands"]["baseline"]
            native = costs.call("shutdown_and_retirement_tail", lambda: h.benchmark.execute(command["shutdown_argv"],
                command["cwd"] if (root / "source").exists() else str(original), env, directory,
                manifest["timeouts"]["shutdown_seconds"], str(root / "base"), 0.5))
            dump(directory / "native-result.json", native)
            boundary = reuse.daemon_boundary(root)
            gone = last_identity is None or reuse.stopped_identity(last_identity)
            dump(directory / "daemon-boundary.json", {"server": boundary, "old_identity_gone": gone})
            require(native["returncode"] == 0 and not native["timed_out"] and gone
                    and (boundary is None or boundary.get("status") == "stale"), "owned daemon did not stop")
            unchanged_registration()
            require(manifest["runtime_files"] == runtime_hashes(), "runtime bytes changed")
            helpers().workload_commands.verify_snapshot(source_record(context["base"]))
            h.m3_normalizer_warm.verify_cache(context["proof"]["baseline"]["root"], context["inventory"],
                context["proof"]["baseline"]["inventory_sha256"], readonly=True)
            require(before is not None and h.benchmark.snapshot(original) == before, "original source changed")
            final = h.benchmark.snapshot(root / "source")
            dump(root / "inventories/final.json", final)
            require(final == expected, "owned source changed after its registered stage")
            require(h.workload_cache.identity(root / "source") == source_id, "final source view changed")
            if context["reference"] is not None:
                verify_upstream_oracle(manifest, oracle)
            result["cleanup_passed"] = True
        except Exception as error:
            result["cleanup_error"] = type(error).__name__ + ": " + str(error)
        result["costs"] = costs.spans
        result["cost_scope"] = (
            "Lifecycle wall time and harness process CPU include admission, copies, all inventories,"
            " source mutation, native waits, executable probes, shutdown, provenance rechecks and evidence indexing."
            " Named spans are partial breakdowns, not the lifecycle sum. Harness CPU excludes native/child CPU;"
            " native process observations remain separate. Final result serialization is outside the envelope;"
            " no isolated durable-publication latency, whole-heap or performance claim.")
        dump(root / "evidence.json", evidence_files(root))
        result["evidence_sha256"] = sha(root / "evidence.json")
        if result.get("checks_passed") and result.get("cleanup_passed"):
            result["status"] = PASS
        result["lifecycle"] = {
            "wall_seconds": (time.monotonic_ns() - lifecycle_start) / 1e9,
            "harness_process_cpu_seconds": (time.process_time_ns() - lifecycle_cpu_start) / 1e9,
            "scope": "Admission through final evidence index; excludes final result serialization and native/child CPU"}
        dump(root / "result.json", result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prep = commands.add_parser("prepare")
    prep.add_argument("--namespace", required=True)
    prep.add_argument("--candidate-provenance", type=Path, required=True)
    prep.add_argument("--seed-bundle", type=Path, required=True)
    prep.add_argument("--output", type=Path, required=True)
    for name in ("run", "seal-upstream"):
        child = commands.add_parser(name)
        child.add_argument("--manifest", type=Path, required=True)
        child.add_argument("--sha256", required=True)
        if name == "run":
            child.add_argument("--case", choices=CASES, required=True)
            child.add_argument("--upstream-oracle", type=Path)
            child.add_argument("--upstream-oracle-sha256")
            child.add_argument("--check", action="store_true")
        else:
            child.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "prepare":
        value = prepare(args.namespace, args.candidate_provenance,
                        {"path": str(args.seed_bundle), "sha256": reuse.SEED_BUNDLE_SHA})
        dump(args.output, value)
        print(json.dumps({"status": value["status"], "sha256": sha(args.output)}))
        return 0
    require(sha(args.manifest) == args.sha256, "registration pin differs")
    manifest = read(args.manifest)
    if args.command == "seal-upstream":
        value = seal_upstream(manifest, args.output)
        print(json.dumps({"status": value["status"], "sha256": sha(args.output)}))
        return 0
    require(bool(args.upstream_oracle) == bool(args.upstream_oracle_sha256), "incomplete oracle binding")
    oracle = {"path": str(args.upstream_oracle.resolve()), "sha256": args.upstream_oracle_sha256} if args.upstream_oracle else None
    if args.check:
        context = validate(manifest, args.case, oracle)
        print(json.dumps({"status": "VALIDATED_NOT_RUN", "commands": context["commands"]}))
        return 0
    value = run(manifest, args.case, {"path": str(args.manifest.resolve()), "sha256": args.sha256}, oracle)
    print(json.dumps({"status": value["status"], "case": args.case, "qualification": "M3_HOLD"}))
    return 0 if value["status"] == PASS else 1


if __name__ == "__main__":
    raise SystemExit(main())
