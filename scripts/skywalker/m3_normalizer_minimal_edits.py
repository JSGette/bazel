"""Six minimal source-edit capability cells, each with one separately charged retrieval.

The two selected executable paths are observed with OS lstat before artifact reads.
Local GoLink products and preexisting files are distinguished from explicit retrieval.
This is not a whole-closure unnecessary-byte, remote-execution, or performance proof.
Historical v1 edit/reuse helpers and their immutable seeds remain unchanged.
"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import time

import m3_normalizer_edits as edits

reuse = edits.reuse
require, sha, read, dump = edits.require, edits.sha, edits.read, edits.dump
helpers, case_parts = edits.helpers, edits.case_parts
source_record, seed_context, baseline_behavior = edits.source_record, edits.seed_context, edits.baseline_behavior
copy_source, apply_edit, inventory_delta = edits.copy_source, edits.apply_edit, edits.inventory_delta
manifest_digest = edits.manifest_digest
PATCHES, CASES, TARGETS = edits.PATCHES, edits.CASES, edits.TARGETS
NORMALIZER, SCHEMA_TARGET, BASENAMES = edits.NORMALIZER, edits.SCHEMA_TARGET, edits.BASENAMES
SCHEMA = "skywalker-normalizer-minimal-edits-v1"
PASS = "NORMALIZER_MINIMAL_EDIT_CAPABILITY_PASS"
PHASES = ("baseline-minimal", "baseline-toplevel-retrieval", "edited-minimal", "edited-noop-minimal")
MODES = dict(zip(PHASES, ("minimal", "toplevel", "minimal", "minimal")))
FILES = (*edits.FILES, "m3_normalizer_minimal_edits.py", "test_m3_normalizer_minimal_edits.py",
         "m3-normalizer-minimal-edits-v1-template.json")
MEASUREMENT = "OS lstat before any executable read in this phase"
SCOPE = ("Two selected executable paths only; local production, explicit retrieval and preexisting "
         "bytes are distinct. Transient writes, other outputs and whole-closure unnecessary bytes "
         "are unmeasured. No performance or M3 qualification.")


def runtime_hashes():
    return {name: sha(Path(__file__).with_name(name)) for name in FILES}


def prepare(namespace, candidate_provenance, seed):
    frozen, original, base, proof, _ = seed_context(seed)
    provenance = read(candidate_provenance)
    template = read(Path(__file__).with_name("m3-normalizer-minimal-edits-v1-template.json"))
    candidate = {key: provenance[key] for key in ("revision", "binary", "binary_sha256")}
    candidate["provenance"] = {"path": str(Path(candidate_provenance).resolve()),
                               "sha256": sha(candidate_provenance)}
    return {**template, "namespace": str(Path(namespace).absolute()), "candidate": candidate,
            "upstream": {"binary": original["binary"], "binary_sha256": original["binary_sha256"]},
            "base_command": base, "seed_bundle": {"path": str(frozen), "sha256": seed["sha256"]},
            "runtime_files": runtime_hashes(), "patches": PATCHES,
            "baseline_behavior": baseline_behavior(frozen, base), "seed_artifact": proof["artifact"]}


def phase_command(base, root, arm, phase, binary):
    require(phase in PHASES, "unknown minimal edit phase")
    command = helpers().m3_normalizer_warm.phase_command(base, root, MODES[phase], phase)
    split = command["argv"].index("--")
    require(command["argv"][split + 1:] == [NORMALIZER], "seed target differs")
    command["argv"][split:] = [*reuse.flags(arm), "--", *TARGETS]
    command["argv"][0] = command["shutdown_argv"][0] = binary
    command["cwd"] = str(root / "source")
    command["source_scope"] = "Owned stable source view; exact staged inventory, not original readonly cwd"
    return command


def validate(manifest, case, oracle=None):
    kind, arm = case_parts(case)
    template = read(Path(__file__).with_name("m3-normalizer-minimal-edits-v1-template.json"))
    for key in ("schema", "status", "cases", "targets", "phases", "modes", "timeouts",
                "qualification", "performance_claim", "unqualified", "protocol"):
        require(manifest.get(key) == template[key], "registration scope differs: " + key)
    require(manifest.get("runtime_files") == runtime_hashes(), "runtime dependency bytes changed")
    require(manifest.get("patches") == PATCHES, "mutation bytes changed")
    frozen, original, base, proof, inventory = seed_context(manifest["seed_bundle"])
    require(manifest["base_command"] == base, "baseline command drift")
    require(manifest["baseline_behavior"] == baseline_behavior(frozen, base), "baseline behavior drift")
    require(manifest["upstream"] == {"binary": original["binary"], "binary_sha256": original["binary_sha256"]},
            "upstream binary binding changed")
    require(manifest["seed_artifact"] == proof["artifact"], "baseline artifact changed")
    output_paths(manifest)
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
            and re.fullmatch(r"/home/[^/]+/skywalker-m3-normalizer-minimal-edits-[^/]+/[^/]+", str(namespace)),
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


def output_paths(manifest):
    seed = manifest["seed_artifact"]
    # The second target has the same pinned rules_go executable layout/configuration.
    suffix = "normalize_cmd/normalize_cmd_/normalize_cmd"
    require(seed["output"].endswith(suffix), "unexpected seed executable layout")
    paths = {NORMALIZER: seed["output"], SCHEMA_TARGET:
             seed["output"][:-len(suffix)] + "schema_cmd/schema_cmd_/schema_cmd"}
    warm = helpers().m3_normalizer_warm
    workspace = warm.safe_relative(seed["workspace"])
    require(len(workspace.parts) == 1, "workspace must be one directory name")
    require(re.fullmatch(r"[0-9a-f]{64}", seed["sha256"])
            and type(seed["logical_bytes"]) is int and seed["logical_bytes"] > 0,
            "invalid baseline executable digest/size")
    for relative in paths.values():
        require(warm.safe_relative(relative).parts[0] == "bazel-out", "unexpected output root")
    return paths


def artifact_path(root, manifest, label):
    relative = output_paths(manifest)[label]
    path = root / "base/execroot" / manifest["seed_artifact"]["workspace"] / relative
    require(path.resolve(strict=False).is_relative_to((root / "base").resolve()),
            "executable path escapes owned output base")
    return path


def observe(path):
    """No executable read, hash, virtual-filesystem request, or behavior invocation."""
    try:
        value = path.lstat()
    except FileNotFoundError:
        return {"path": str(path), "present": False, "kind": "absent", "logical_bytes": 0,
                "allocated_bytes": 0, "measurement": MEASUREMENT}
    kind = "regular" if stat.S_ISREG(value.st_mode) else "symlink" if stat.S_ISLNK(value.st_mode) else "other"
    require(hasattr(value, "st_blocks"), "allocated-byte observation requires POSIX stat blocks")
    return {"path": str(path), "present": True, "kind": kind,
            "logical_bytes": value.st_size, "allocated_bytes": value.st_blocks * 512,
            "device": value.st_dev, "inode": value.st_ino,
            "mtime_ns": value.st_mtime_ns, "ctime_ns": value.st_ctime_ns,
            "measurement": MEASUREMENT}


def seal_observation(root, phase, manifest, boundary):
    require(boundary in ("before", "after"), "unknown observation boundary")
    # Observe BOTH paths before opening either executable, including the local schema product.
    rows = {label: observe(artifact_path(root, manifest, label)) for label in TARGETS}
    dump(phase / (boundary + "-artifact-lstat.json"), rows)
    return rows


def validate_observations(root, manifest, rows):
    require(set(rows) == set(TARGETS), "physical observation target set differs")
    for label, row in rows.items():
        # Replay uses only lexical paths: an archived output base may have been purged.
        expected = root / "base/execroot" / manifest["seed_artifact"]["workspace"] / output_paths(manifest)[label]
        require(row.get("path") == str(expected) and row.get("measurement") == MEASUREMENT
                and type(row.get("present")) is bool, "physical observation binding differs")
        base = {"path", "present", "kind", "logical_bytes", "allocated_bytes", "measurement"}
        require(type(row.get("logical_bytes")) is int and row["logical_bytes"] >= 0
                and type(row.get("allocated_bytes")) is int and row["allocated_bytes"] >= 0,
                "invalid logical/allocated byte observation")
        if row["present"]:
            require(set(row) == base | {"device", "inode", "mtime_ns", "ctime_ns"}
                    and row["kind"] == "regular" and row["logical_bytes"] > 0
                    and all(type(row[key]) is int and row[key] >= 0
                            for key in ("device", "inode", "mtime_ns", "ctime_ns")),
                    "present output is not an observed regular file")
        else:
            require(set(row) == base and row["kind"] == "absent"
                    and row["logical_bytes"] == row["allocated_bytes"] == 0,
                    "fake physical absence")


def output_metadata(phase, manifest):
    """Read only BEP metadata. An absent cached artifact may have a non-file URI."""
    warm = helpers().m3_normalizer_warm
    status = helpers().benchmark.bep_result(phase / "bep.jsonl", TARGETS, TARGETS)
    require(status["complete"] and status["success"], "BEP target closure failed")
    completed, named = {}, {}
    for event in warm.records(phase / "bep.jsonl"):
        label = event.get("id", {}).get("targetCompleted", {}).get("label")
        if label in TARGETS and "completed" in event:
            require(label not in completed, "duplicate target completion")
            completed[label] = event["completed"]
        if "namedSetOfFiles" in event:
            key = event["id"]["namedSet"]["id"]
            require(key not in named and len(named) < 4096, "duplicate/excessive output sets")
            node = event["namedSetOfFiles"]
            named[key] = (node.get("fileSets", []), [row for row in node.get("files", [])
                          if Path(row.get("name", "")).name in BASENAMES.values()])
    require(set(completed) == set(TARGETS), "missing target completion")
    result = {}
    for label in TARGETS:
        record = completed[label]
        groups = [group for group in record.get("outputGroup", []) if group.get("name") == "default"]
        require(record.get("success") is True and len(groups) == 1 and not groups[0].get("incomplete"),
                "default output group differs")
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
            pending.extend((edge["id"], False) for edge in named[key][0])
            selected.extend(row for row in named[key][1] if Path(row["name"]).name == BASENAMES[label])
        require(len(selected) == 1, "expected one reachable executable")
        record = selected[0]
        relative = "/".join(record.get("pathPrefix", []) + [record["name"]])
        require(relative == output_paths(manifest)[label], "reachable executable path differs")
        size = reuse.integer(record.get("length"))
        require(re.fullmatch(r"[0-9a-f]{64}", record.get("digest", "")) and size > 0,
                "invalid BEP executable digest/length")
        result[label] = {"path": relative, "sha256": record["digest"], "bytes": size}
    return result


def classify(phase, manifest, before, after, outputs, rows, previous):
    name = phase.name
    require(name in PHASES, "unknown materialization phase")
    require((previous is None) == (name == PHASES[0]), "missing/unexpected preceding phase")
    if previous is not None:
        require(before == previous["materialization"]["after"], "physical state changed between phases")
        require(all(outputs[label]["path"] == previous["outputs"][label]["path"] for label in TARGETS),
                "output paths changed between phases")
    categories = {}
    for label, output in outputs.items():
        producers = [row for row in rows if row["identity"][:2] == ["GoLink", label]]
        require(len(producers) <= 1, "duplicate executable link")
        # No other action is permitted to masquerade as a selected executable's producer.
        writers = [row for row in rows if output["path"] in row["identity"][2]]
        require(writers == producers, "executable has a foreign or missing producer")
        if producers:
            require(output["path"] in producers[0]["identity"][2], "link output mismatch")
            actual = [item for item in producers[0]["actual_outputs"] if item["path"] == output["path"]]
            require(len(actual) == 1 and actual[0]["digest"]["hash"] == output["sha256"]
                    and reuse.integer(actual[0]["digest"]["sizeBytes"]) == output["bytes"],
                    "link producer digest differs from BEP output")
        if name == PHASES[0]:
            require(not before[label]["present"] and len(producers) == 1, "baseline is not a fresh produced/cache-hit output")
            if label == NORMALIZER:
                seed = manifest["seed_artifact"]
                require(producers[0]["cache_hit"] and output["sha256"] == seed["sha256"]
                        and output["bytes"] == seed["logical_bytes"], "baseline normalizer differs from cached seed")
            category = "cached_absent" if producers[0]["cache_hit"] else "local_production"
        elif name == PHASES[1]:
            require(not rows and outputs == previous["outputs"], "retrieval executed a spawn or changed baseline outputs")
            category = "preexisting" if before[label]["present"] else "explicit_retrieval"
        elif producers:
            require(name == PHASES[2] and not producers[0]["cache_hit"], "edited executable was not locally produced")
            category = "local_production"
        else:
            require(outputs[label] == previous["outputs"][label], "unproduced executable changed")
            category = "preexisting"
        if category == "cached_absent":
            require(not after[label]["present"], "minimal cached executable was physically materialized")
        else:
            require(after[label]["present"] and after[label]["logical_bytes"] == output["bytes"],
                    "required local/retrieved/preexisting executable missing or wrong size")
        if category == "preexisting":
            require(before[label]["present"] and before[label] == after[label], "preexisting output was replaced or missing")
        categories[label] = category
    totals = {category + "_logical_bytes": sum(after[label]["logical_bytes"] for label in TARGETS
               if categories[label] == category) for category in
              ("cached_absent", "local_production", "explicit_retrieval", "preexisting")}
    return {"before": before, "after": after, "categories": categories, "totals": totals, "scope": SCOPE}


def retain_outputs(root, phase, manifest, outputs, *, replay):
    if not replay:
        (phase / "executables").mkdir()
    for label, output in outputs.items():
        retained = phase / "executables" / BASENAMES[label]
        if not replay:
            path = artifact_path(root, manifest, label)
            require(stat.S_ISREG(path.lstat().st_mode) and sha(path) == output["sha256"],
                    "materialized executable digest differs")
            shutil.copyfile(path, retained)
            retained.chmod(0o555)
        require(not retained.is_symlink() and retained.stat().st_size == output["bytes"]
                and sha(retained) == output["sha256"], "retained executable differs")


def phase_summary(root, phase, arm, environment, manifest, previous, *, replay=False):
    before, after = (read(phase / (name + "-artifact-lstat.json")) for name in ("before", "after"))
    validate_observations(root, manifest, before)
    validate_observations(root, manifest, after)
    outputs = output_metadata(phase, manifest)
    rows = edits.actions(phase / "execution.json")
    physical = classify(phase, manifest, before, after, outputs, rows, previous)
    metrics = reuse.build_metrics(phase / "bep.jsonl")
    if phase.name in (PHASES[1], PHASES[3]):
        require(not rows and all(name == "BazelWorkspaceStatusAction" and value <= 1
                for name, value in metrics["actions"].items()), "retrieval/no-op executed actions")
    active = edits.activation(phase, arm)
    behavior = None
    if phase.name == PHASES[0]:
        require(not (phase / "executables").exists() and not (phase / "behavior").exists(),
                "baseline minimal evidence contains forbidden executable reads")
    else:
        retain_outputs(root, phase, manifest, outputs, replay=replay)
        operation = edits.read_behavior if replay else edits.behavior
        behavior = (operation(phase, manifest["baseline_behavior"]) if replay else
                    operation(phase, environment, manifest["baseline_behavior"]))
        if phase.name == PHASES[1]:
            require(behavior["value"] == manifest["baseline_behavior"], "retrieved baseline full behavior differs")
        require(all(sha(phase / "executables" / BASENAMES[label]) == output["sha256"]
                    for label, output in outputs.items()), "behavior changed an executable")
    return {"outputs": outputs, "actions": rows, "metrics": metrics, "activation": active,
            "behavior": behavior, "materialization": physical}


def differential(phases, kind):
    require(set(phases) == set(PHASES), "four-phase protocol incomplete")
    baseline, retrieval, edited, noop = (phases[name] for name in PHASES)
    require(baseline["behavior"] is None and retrieval["outputs"] == baseline["outputs"],
            "baseline retrieval evidence differs")
    semantic = edits.differential({"baseline": {**baseline, "behavior": retrieval["behavior"]},
                                   "edited": edited, "edited-noop": noop}, kind)
    # Allocation, inode, timestamps and native timing are retained but not compared across cells.
    return {"semantic": semantic, "materialization": {
        name: phases[name]["materialization"]["categories"] for name in PHASES},
        "retrieval": {"outputs": retrieval["outputs"], "actions": retrieval["actions"],
                      "logical_actions": retrieval["metrics"]["actions"], "behavior": retrieval["behavior"]}}


def check_sequence(identities, metrics):
    require(len(identities) == len(metrics) == 4 and len(set(identities)) == 1, "minimal edit changed its daemon")
    require(len({row["instance_id"] for row in metrics}) == 1
            and len({row["invocation"] for row in metrics}) == 4
            and [row["num_builds"] for row in metrics] == [1, 2, 3, 4], "minimal edit invocation sequence differs")


def pinned_source_inventory(path, expected_sha):
    require(sha(path) == expected_sha, "pinned source inventory bytes changed")
    result = {}
    for name, row in read(path).items():
        value = {"kind": row["kind"], "mode": row["mode_before_readonly"]}
        if row["kind"] == "symlink":
            value["target"] = row["target"]
        else:
            value["mode"] &= ~0o222
            if row["kind"] == "file":
                value.update(size=row["bytes"], sha256=row["sha256"])
        result[name] = value
    return result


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
    previous = None
    for phase in PHASES:
        directory = root / phase
        actual = phase_summary(root, directory, arm, None, manifest, previous, replay=True)
        require(actual == result["phases"][phase], "raw phase evidence differs from assessment")
        previous = actual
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
    require(before == pinned_source_inventory(root / "inventories/original-source.json",
            manifest["base_command"]["inventory_sha256"]), "source baseline differs from pinned inventory")
    require(inventory_delta(before, after, kind) == result["source_delta"]
            and read(root / "inventories/final.json") == after, "source inventory proof differs")
    shutdown = read(root / "final-shutdown/native-result.json")
    boundary = read(root / "final-shutdown/daemon-boundary.json")
    require(shutdown["returncode"] == 0 and shutdown["timed_out"] is False
            and shutdown.get("accounting_errors") == []
            and shutdown["instance"]["binary_sha256"] == selected["binary_sha256"]
            and shutdown["argv"] == expected_commands[PHASES[0]]["shutdown_argv"]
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
    env.update(context["commands"][PHASES[0]]["environment"])
    dump(root / "manifest.json", {"registration": registration, "manifest": manifest, "case": case,
        "commands": context["commands"], "upstream_oracle": oracle, "environment": env})
    result = {"status": "FAILED_OR_INCOMPLETE", "case": case, "kind": context["kind"], "phases": {},
              "manifest_sha256": manifest_digest(manifest), "qualification": "M3_HOLD", "performance_claim": False}
    before = None
    expected = None
    identities, metrics = [], []
    last_identity = None
    previous = None

    def unchanged_registration():
        require(manifest["runtime_files"] == runtime_hashes(), "runtime bytes changed")
        require(sha(registration["path"]) == registration["sha256"], "registration changed")
        require(sha(context["selected"]["binary"]) == context["selected"]["binary_sha256"], "binary changed")

    try:
        unchanged_registration()
        shutil.copyfile(context["base"]["inventory"], root / "inventories/original-source.json")
        before = costs.call("owned_source_copy", lambda: copy_source(original, root / "source"))
        require(before == pinned_source_inventory(root / "inventories/original-source.json",
                context["base"]["inventory_sha256"]), "source baseline differs from pinned inventory")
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
            if phase == "edited-minimal":
                result["edit"] = apply_edit(root / "source", context["kind"])
                expected = h.benchmark.snapshot(root / "source")
                result["source_delta"] = inventory_delta(before, expected, context["kind"])
                dump(root / "inventories/edited.json", expected)
            require(h.benchmark.snapshot(root / "source") == expected, "source changed between phases")
            require(h.workload_cache.identity(root / "source") == source_id, "source view identity changed")
            unchanged_registration()
            directory = root / phase
            directory.mkdir()
            seal_observation(root, directory, manifest, "before")
            command = context["commands"][phase]
            native = costs.call(phase + "_native", lambda: h.benchmark.execute(command["argv"], command["cwd"], env,
                directory, manifest["timeouts"]["build_seconds"], str(root / "base"), 0.5))
            native["cwd"] = command["cwd"]
            dump(directory / "native-result.json", native)
            seal_observation(root, directory, manifest, "after")
            last_identity = reuse.server_identity(native, root / "base")
            identities.append(last_identity)
            require((directory / "profile.json.gz").stat().st_size > 0, "missing profile evidence")
            summary = costs.call(phase + "_oracles", lambda: phase_summary(root, directory, context["arm"], env, manifest, previous))
            result["phases"][phase] = summary
            previous = summary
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
            command = context["commands"][PHASES[0]]
            native = costs.call("shutdown_and_retirement_tail", lambda: h.benchmark.execute(command["shutdown_argv"],
                command["cwd"] if (root / "source").exists() else str(original), env, directory,
                manifest["timeouts"]["shutdown_seconds"], str(root / "base"), 0.5))
            dump(directory / "native-result.json", native)
            boundary = reuse.daemon_boundary(root)
            gone = last_identity is None or reuse.stopped_identity(last_identity)
            dump(directory / "daemon-boundary.json", {"server": boundary, "old_identity_gone": gone})
            require(native["returncode"] == 0 and native["timed_out"] is False
                    and native.get("accounting_errors") == []
                    and native["instance"]["binary_sha256"] == context["selected"]["binary_sha256"] and gone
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
            " Baseline toplevel retrieval has its own native and oracle spans; no isolated"
            " durable-publication latency, whole-heap or performance claim.")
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
