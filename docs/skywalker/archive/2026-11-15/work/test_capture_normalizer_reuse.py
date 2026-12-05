"""Mutation tests for raw reuse capture; never execute a build or the fixture executable.

The Linux-only fixture honors the helper's actual /home/jgett ownership boundary. All
registration, source-loader, JSONL, action, output, process-identity and cache predicates
run unmocked. Only the final immutable-copy operation is intercepted. These synthetic
records test the verifier, and are not workload or milestone evidence.
"""
import copy
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import types
import unittest
from unittest import mock

import capture_normalizer_reuse as capture


WORK = Path(__file__).resolve().parent
RUNTIME = WORK / "skywalker/scripts/skywalker"


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, sort_keys=True) + "\n", encoding="utf-8")


def write_rows(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")


def read_rows(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]


def seal(root):
    index = root / "bundle-sha256.json"
    write_json(index, {"files": {p.relative_to(root).as_posix(): capture.common.sha(p)
                               for p in root.rglob("*") if p.is_file() and p != index}})
    return capture.common.sha(index)


def load_source(path):
    module = types.ModuleType("reuse_capture_test_fixture")
    module.__file__ = str(path)
    exec(compile(path.read_bytes(), str(path), "exec"), module.__dict__)
    return module


class RawCase:
    """Small raw input fixture. Outputs are constructed, never produced by a subprocess."""

    def __init__(self, temporary, state="resident_noop", arm="upstream", mode="minimal"):
        self.state, self.arm, self.mode = state, arm, mode
        self.case = f"{state}-{arm}-{mode}"
        self.work = temporary / "work"
        self.script = self.work / "capture_normalizer_reuse.py"
        self.evidence = self.work / "results/skywalker-m3-normalizer-reuse/fixture"
        self.frozen = self.evidence / "frozen"
        self.frozen.mkdir(parents=True)
        shutil.copyfile(WORK / "capture_normalizer_reuse.py", self.script)
        self.reuse = load_source(RUNTIME / "m3_normalizer_reuse.py")
        self.h = self.reuse.helpers()
        for name in self.reuse.FILES:
            shutil.copyfile(RUNTIME / name, self.frozen / name)
        self.root = temporary / "owned-cases" / self.case
        for name in ("base", "user", "tmp", "repo-cache", "repo-contents", "disk-cache"):
            (self.root / name).mkdir(parents=True)
        self.payload = b"synthetic executable bytes; do not execute\n"
        self.artifact = {"workspace": "_main", "output": "bazel-out/k8-fastbuild/bin/pkg/normalize_cmd",
                         "logical_bytes": len(self.payload),
                         "sha256": hashlib.sha256(self.payload).hexdigest()}
        self.executable = self.h.m3_normalizer_warm.artifact_path(self.root, self.artifact)
        self.seed = temporary / "seed"
        self.rows = [self.spawn(index) for index in range(16)]
        write_rows(self.seed / "provenance/seed/execution.json", self.rows)
        write_rows(self.seed / "provenance/seed/bep.jsonl", self.bep_events("preparation"))
        write_json(self.seed / "provenance/seed-proof.json", {"artifact": self.artifact})
        base = {
            "create_new_directories": ["/historical/root/tmp"],
            "argv": ["/not-executed/upstream", "--output_base=/historical/root/base", "build",
                     "--remote_download_outputs=toplevel", "--build_event_json_file=/historical/root/bep",
                     "--execution_log_json_file=/historical/root/execution", "--profile=/historical/root/profile",
                     "--", self.h.m3_normalizer.LABEL],
            "shutdown_argv": ["/not-executed/upstream", "--output_base=/historical/root/base", "shutdown"],
        }
        write_json(self.seed / "provenance/upstream-cold-prepared.json",
                   {"binary": "/not-executed/upstream", "commands": [base]})
        output = self.root / "normalizer-behavior/output/switch.json"
        write_json(output, self.h.m3_normalizer.EXPECTED)
        self.behavior = {"status": "PASS", "returncode": 0, "output": self.h.m3_normalizer.EXPECTED,
                         "output_sha256": capture.common.sha(output),
                         "argv": [str(self.executable), "--json", "--outdir", str(output.parent),
                                  str(self.root / "normalizer-behavior/switch.yaml")]}
        (self.root / "normalizer-behavior/switch.yaml").write_bytes(self.h.m3_normalizer.INPUT)
        write_json(self.root / "normalizer-behavior/result.json", self.behavior)
        write_json(self.seed / "provenance/seed/normalizer-behavior/result.json", self.behavior)
        self.registration = {
            "cases": list(self.reuse.CASES), "namespace": str(self.root.parent),
            "runtime_files": {name: capture.common.sha(self.frozen / name) for name in self.reuse.FILES},
            "seed_bundle": {"path": str(self.seed), "sha256": seal(self.seed)},
            "candidate": {"binary": "/not-executed/candidate"},
        }
        write_json(self.frozen / "registration.json", self.registration)
        write_json(self.frozen / "candidate-binary.json", {"synthetic_fixture": True})
        write_json(self.frozen / "preparation.json", {"synthetic_fixture": True})
        self.bundle_sha = seal(self.frozen)
        binary = "/not-executed/upstream" if arm == "upstream" else "/not-executed/candidate"
        self.commands = {phase: self.reuse.phase_command(base, self.root, arm,
            "toplevel" if phase == "late-retrieval" else mode, phase, binary)
            for phase in ("preparation", "measured", "late-retrieval")}
        write_json(self.root / "manifest.json", {
            "case": self.case, "registration": self.registration, "commands": self.commands,
            "registration_identity": {"path": str(self.frozen / "registration.json"),
                                      "sha256": capture.common.sha(self.frozen / "registration.json")}})
        self.phases = ("preparation", "measured", "late-retrieval") if mode == "minimal" else ("preparation", "measured")
        allowed = self.reuse.seed_actions(self.seed / "provenance/seed/execution.json")
        recorded = {}
        for phase in self.phases:
            directory = self.root / phase
            phase_mode = "toplevel" if phase == "late-retrieval" else mode
            if phase_mode == "toplevel":
                self.executable.parent.mkdir(parents=True, exist_ok=True)
                self.executable.write_bytes(self.payload)
            rows = self.rows if phase == "preparation" or (phase == "measured" and state == "restart_reuse") else []
            write_rows(directory / "execution.json", rows)
            write_rows(directory / "bep.jsonl", self.bep_events(phase))
            write_json(directory / "native-result.json", self.native(phase))
            (directory / "console.log").write_text(self.console(phase), encoding="utf-8")
            materialization = self.h.m3_normalizer_warm.inspect_phase(
                self.root, directory, self.artifact, phase_mode, require_link=phase == "preparation")
            recorded[phase] = {
                "actions": self.reuse.reuse_actions(directory / "execution.json", allowed,
                    empty=not rows, complete=phase == "preparation"),
                "metrics": self.reuse.build_metrics(directory / "bep.jsonl"),
                "activation": self.h.m3_normalizer_warm.activation_evidence(directory, arm),
                "output": materialization}
        self.result = {"case": self.case, "status": "NORMALIZER_REUSE_CAPABILITY_PASS",
                       "checks_passed": True, "provenance_and_shutdown_passed": True,
                       "phases": recorded, "behavior": self.behavior,
                       "paging_delta": self.reuse.paging_delta(state,
                           recorded["preparation"]["activation"]["action_payload_snapshot"],
                           recorded["measured"]["activation"]["action_payload_snapshot"])}
        write_json(self.root / "result.json", self.result)
        write_json(self.root / "daemon-transition.json", {
            "state": state, "before": list(self.identity("preparation")),
            "after": list(self.identity("measured")), "status": "PASS"})
        write_json(self.root / "cache-identities-after-preparation.json", self.reuse.cache_identity(self.root))
        for phase in ("preparation-shutdown", "final-shutdown") if state == "restart_reuse" else ("final-shutdown",):
            write_json(self.root / phase / "native-result.json", {
                "returncode": 0, "timed_out": False, "argv": self.commands["preparation"]["shutdown_argv"]})
            write_json(self.root / phase / "daemon-boundary.json", {"old_identity_gone": True, "server": None})
        for name in ("sources-before.json", "sources-after.json"):
            write_json(self.root / name, {"synthetic_source": "unchanged"})

    def spawn(self, index):
        output = self.artifact["output"] if index == 0 else f"bazel-out/k8-fastbuild/bin/lib{index}.a"
        return {"mnemonic": "GoLink" if index == 0 else "GoCompilePkg",
                "targetLabel": self.h.m3_normalizer.LABEL if index == 0 else f"//pkg:lib{index}",
                "listedOutputs": [output], "cacheHit": True, "runner": "disk cache hit",
                "actualOutputs": [{"path": output, "digest": {"hashFunctionName": "SHA-256",
                    "hash": self.artifact["sha256"] if index == 0 else f"{index:064x}",
                    "sizeBytes": str(len(self.payload) if index == 0 else index)}}]}

    def identity(self, phase):
        restarted = self.state == "restart_reuse" and phase != "preparation"
        return "pid:[42]", 102 if restarted else 101, 202 if restarted else 201

    def native(self, phase):
        namespace, pid, ticks = self.identity(phase)
        return {"argv": self.commands[phase]["argv"], "returncode": 0, "timed_out": False,
                "accounting_errors": [], "instance": {"servers": [{"status": "validated",
                    "output_base": str(self.root / "base"), "pid": pid, "start_ticks": ticks,
                    "pid_namespace": namespace}]}}

    def bep_events(self, phase):
        ordinal = {"preparation": 1, "measured": 2, "late-retrieval": 3}[phase]
        restarted = self.state == "restart_reuse" and ordinal > 1
        counts = {"BazelWorkspaceStatusAction": 1}
        if ordinal == 1 or (restarted and ordinal == 2):
            counts.update(GoCompilePkg=15, GoLink=1)
        metrics = {"cumulativeMetrics": {
            "instanceId": f"00000000-0000-0000-0000-{20 if restarted else 10:012d}",
            "numBuilds": ordinal - 1 if restarted else ordinal},
            "actionSummary": {"actionData": [{"mnemonic": name, "actionsExecuted": str(count)}
                                              for name, count in counts.items()]}}
        label = self.h.m3_normalizer.LABEL
        completed = {"targetCompleted": {"label": label}}
        return [
            {"id": {"started": {}}, "started": {"uuid": f"00000000-0000-0000-0000-{ordinal:012d}"}},
            {"id": {"pattern": {"pattern": [label]}}, "expanded": {},
             "children": [{"targetConfigured": {"label": label}}]},
            {"id": {"targetConfigured": {"label": label}}, "configured": {}, "children": [completed]},
            {"id": completed, "completed": {"success": True,
                "outputGroup": [{"name": "default", "fileSets": [{"id": "root"}]}]}},
            {"id": {"namedSet": {"id": "root"}}, "namedSetOfFiles": {"files": [{"name": "pkg/normalize_cmd",
                "pathPrefix": ["bazel-out", "k8-fastbuild", "bin"], "digest": self.artifact["sha256"],
                "length": str(len(self.payload)), "uri": "bytestream://not-read"}]}},
            {"id": {"buildMetrics": {}}, "buildMetrics": metrics},
            {"id": {"buildFinished": {}}, "finished": {"overallSuccess": True}, "lastMessage": True}]

    def console(self, phase):
        if self.arm == "upstream":
            return ""
        events = [("request_started", "target_window=1"), ("target_admitted", self.h.m3_normalizer.LABEL),
                  ("target_completed", self.h.m3_normalizer.LABEL), ("request_completed", "targets=1")]
        result = "".join("SKYWALKER " + json.dumps({"event": event, "subject": subject,
            "invocation": phase, "sequence": sequence}) + "\n"
            for sequence, (event, subject) in enumerate(events, 1))
        if self.arm == "candidate_action_paging_zero":
            counters = {name: 0 for name in ("encodedResidentTargetBytes", "serializations", "deserializations",
                "publications", "evictions", "failures", "synchronousColdReads", "cleanupFailures", "pressureEvictions")}
            result += "SkyWalker cumulative async action-payload snapshot (publication may be pending): Snapshot["
            result += ", ".join(f"{key}={value}" for key, value in counters.items()) + "]\n"
        return result

    def mutate(self, relative, callback):
        path = self.root / relative
        value = capture.common.read(path)
        callback(value)
        write_json(path, value)

    def mutate_observation(self, callback):
        # Change every redundant copy so only the semantic observation predicate can reject it.
        self.mutate("measured/physical-artifact-observation.json", callback)
        self.mutate("measured/materialization-oracle.json", lambda value: callback(value["observation"]))
        self.mutate("result.json", lambda value: callback(value["phases"]["measured"]["output"]["observation"]))

    def replay(self):
        with mock.patch.object(capture, "__file__", str(self.script)), \
             mock.patch.object(capture.common, "preserve") as preserved, \
             mock.patch.object(subprocess, "Popen", side_effect=AssertionError("subprocess forbidden")), \
             mock.patch.object(subprocess, "run", side_effect=AssertionError("subprocess forbidden")):
            try:
                capture.capture(self.evidence, self.bundle_sha, self.case)
            except Exception:
                preserved.assert_not_called()
                raise
            preserved.assert_called_once()
            return preserved.call_args


@unittest.skipUnless(sys.platform == "linux" and Path("/home/jgett").is_dir(),
                     "capture intentionally requires canonical Linux /home/jgett evidence roots")
class CaptureReplayMutationTest(unittest.TestCase):
    def fixture(self, **kwargs):
        temporary = tempfile.TemporaryDirectory(prefix="capture-reuse-test-", dir="/home/jgett")
        self.addCleanup(temporary.cleanup)
        return RawCase(Path(temporary.name), **kwargs)

    def test_all_twelve_finite_cells_replay_without_launching_or_changing_frozen_files(self):
        for state in ("resident_noop", "restart_reuse"):
            for arm in ("upstream", "candidate", "candidate_action_paging_zero"):
                for mode in ("minimal", "toplevel"):
                    with self.subTest(state=state, arm=arm, mode=mode):
                        case = self.fixture(state=state, arm=arm, mode=mode)
                        args = case.replay().args
                        self.assertEqual(args[2]["case"], case.case)
                        self.assertEqual(args[2]["status"], "NORMALIZER_REUSE_CAPABILITY_PASS")
                        self.assertEqual(args[2]["artifact"]["sha256"], case.artifact["sha256"])
                        self.assertIn("no semantic graph persistence", args[2]["scope"])
                        capture.common.verify_bundle(case.frozen, case.bundle_sha)
                        self.assertFalse(list(case.frozen.rglob("__pycache__")))
                        if mode == "minimal":
                            self.assertFalse(args[2]["physical_observations"]["measured"]["present"])
                            self.assertTrue(case.executable.exists())

    def test_changed_frozen_source_is_rejected_before_it_can_execute(self):
        case = self.fixture()
        with (case.frozen / "m3_normalizer_reuse.py").open("a") as stream:
            stream.write("\nraise AssertionError('untrusted source executed')\n")
        with self.assertRaisesRegex(ValueError, "frozen member changed"):
            case.replay()

    def test_unregistered_frozen_member_is_rejected(self):
        case = self.fixture()
        (case.frozen / "old.pyc").write_bytes(b"stale bytecode")
        with self.assertRaisesRegex(ValueError, "unregistered frozen member"):
            case.replay()

    def test_wrong_case_registration_digest_is_rejected(self):
        case = self.fixture()
        case.mutate("manifest.json", lambda value: value["registration_identity"].update(sha256="0" * 64))
        with self.assertRaisesRegex(ValueError, "not bound to registration"):
            case.replay()

    def test_self_consistent_changed_registered_command_is_not_trusted(self):
        case = self.fixture()
        case.mutate("manifest.json", lambda value: value["commands"]["measured"]["argv"].insert(-2, "--jobs=999"))
        case.mutate("measured/native-result.json", lambda value: value["argv"].insert(-2, "--jobs=999"))
        with self.assertRaisesRegex(ValueError, "registered phase commands differ"):
            case.replay()

    def test_native_argv_must_match_frozen_command(self):
        case = self.fixture()
        case.mutate("measured/native-result.json", lambda value: value["argv"].append("//unexpected:target"))
        with self.assertRaisesRegex(ValueError, "executed command differs"):
            case.replay()

    def test_failed_native_result_cannot_inherit_passing_case_status(self):
        case = self.fixture()
        case.mutate("measured/native-result.json", lambda value: value.update(timed_out=True))
        with self.assertRaisesRegex(ValueError, "native command failed"):
            case.replay()

    def test_self_consistent_wrong_historical_artifact_path_is_rejected(self):
        case = self.fixture()
        case.mutate_observation(lambda value: value.update(path=str(case.root / "base/other")))
        with self.assertRaisesRegex(ValueError, "observed artifact path differs"):
            case.replay()

    def test_absent_claim_cannot_hide_a_symlink_or_allocated_bytes(self):
        for change in ({"kind": "symlink"}, {"allocated_bytes": 4096}, {"logical_bytes": 1}):
            with self.subTest(change=change):
                case = self.fixture()
                case.mutate_observation(lambda value: value.update(change))
                with self.assertRaisesRegex(ValueError, "minimal observation contains"):
                    case.replay()

    def test_wrong_toplevel_file_type_is_rejected(self):
        case = self.fixture(mode="toplevel")
        case.mutate_observation(lambda value: value.update(kind="directory"))
        with self.assertRaisesRegex(ValueError, "wrong output shape"):
            case.replay()

    def test_resident_reexecution_rejected_even_when_recorded_summary_still_says_zero(self):
        case = self.fixture()
        write_rows(case.root / "measured/execution.json", [case.rows[0]])
        with self.assertRaisesRegex(ValueError, "re-entered spawn execution"):
            case.replay()

    def test_cached_nonlink_digest_is_bound_to_seed(self):
        case = self.fixture(state="restart_reuse")
        rows = copy.deepcopy(case.rows)
        rows[4]["actualOutputs"][0]["digest"]["hash"] = "f" * 64
        write_rows(case.root / "measured/execution.json", rows)
        with self.assertRaisesRegex(ValueError, "outputs differ from the proven seed"):
            case.replay()

    def test_duplicate_producer_is_rejected(self):
        case = self.fixture(state="restart_reuse")
        write_rows(case.root / "measured/execution.json", case.rows + [case.rows[0]])
        with self.assertRaisesRegex(ValueError, "duplicate cached action"):
            case.replay()

    def test_wrong_default_output_metadata_is_rejected(self):
        case = self.fixture()
        path = case.root / "measured/bep.jsonl"
        events = read_rows(path)
        events[4]["namedSetOfFiles"]["files"][0]["digest"] = "f" * 64
        write_rows(path, events)
        with self.assertRaisesRegex(ValueError, "default output metadata differs"):
            case.replay()

    def test_replaced_cache_directory_is_rejected_even_if_empty_again(self):
        case = self.fixture()
        original = case.root / "disk-cache"
        original.rename(case.root / "old-disk-cache")  # Retain its inode, excluding inode reuse.
        original.mkdir()
        with self.assertRaisesRegex(ValueError, "cache namespace identity changed"):
            case.replay()

    def test_changed_recorded_daemon_transition_is_rejected(self):
        case = self.fixture()
        case.mutate("daemon-transition.json", lambda value: value["after"].__setitem__(2, 999))
        with self.assertRaisesRegex(ValueError, "daemon transition record differs"):
            case.replay()

    def test_resident_daemon_replacement_cannot_be_relabelled_as_same_daemon(self):
        case = self.fixture()
        case.mutate("measured/native-result.json", lambda value: value["instance"]["servers"][0].update(start_ticks=999))
        case.mutate("daemon-transition.json", lambda value: value["after"].__setitem__(2, 999))
        with self.assertRaisesRegex(ValueError, "resident no-op changed/restarted"):
            case.replay()

    def test_restart_claim_requires_a_new_process_identity(self):
        case = self.fixture(state="restart_reuse")
        case.mutate("measured/native-result.json", lambda value: value["instance"]["servers"][0].update(pid=101, start_ticks=201))
        case.mutate("daemon-transition.json", lambda value: value.update(after=value["before"]))
        with self.assertRaisesRegex(ValueError, "restart did not create"):
            case.replay()

    def test_late_retrieval_cannot_silently_restart_daemon(self):
        case = self.fixture()
        case.mutate("late-retrieval/native-result.json", lambda value: value["instance"]["servers"][0].update(start_ticks=999))
        with self.assertRaisesRegex(ValueError, "retrieval changed daemon"):
            case.replay()

    def test_shutdown_cannot_target_another_output_base(self):
        case = self.fixture()
        case.mutate("final-shutdown/native-result.json", lambda value: value["argv"].__setitem__(1, "--output_base=/another/base"))
        with self.assertRaisesRegex(ValueError, "shutdown boundary differs"):
            case.replay()

    def test_restart_requires_successful_owned_preparation_shutdown(self):
        case = self.fixture(state="restart_reuse")
        case.mutate("preparation-shutdown/daemon-boundary.json", lambda value: value.update(old_identity_gone=False))
        with self.assertRaisesRegex(ValueError, "shutdown boundary differs"):
            case.replay()

    def test_behavior_input_cannot_change_while_output_record_is_unchanged(self):
        case = self.fixture()
        (case.root / "normalizer-behavior/switch.yaml").write_bytes(b"name: different\n")
        with self.assertRaisesRegex(ValueError, "behavior command or input differs"):
            case.replay()

    def test_self_consistent_behavior_argv_cannot_read_another_executable(self):
        case = self.fixture()
        case.mutate("normalizer-behavior/result.json", lambda value: value["argv"].__setitem__(0, "/other/normalize_cmd"))
        case.mutate("result.json", lambda value: value["behavior"]["argv"].__setitem__(0, "/other/normalize_cmd"))
        with self.assertRaisesRegex(ValueError, "behavior command or input differs"):
            case.replay()

    def test_semantically_equal_but_changed_behavior_bytes_do_not_pass_seed_digest(self):
        case = self.fixture()
        path = case.root / "normalizer-behavior/output/switch.json"
        path.write_bytes(path.read_bytes() + b"\n")
        digest = capture.common.sha(path)
        case.mutate("normalizer-behavior/result.json", lambda value: value.update(output_sha256=digest))
        case.mutate("result.json", lambda value: value["behavior"].update(output_sha256=digest))
        with self.assertRaisesRegex(ValueError, "behavior bytes differ"):
            case.replay()

    def test_final_executable_must_still_equal_seed(self):
        case = self.fixture()
        case.executable.write_bytes(b"X" * len(case.payload))
        with self.assertRaisesRegex(ValueError, "behavior executable changed"):
            case.replay()

    def test_external_executable_symlink_is_rejected_before_capture(self):
        case = self.fixture()
        outside = case.root / "outside-executable"
        outside.write_bytes(case.payload)
        case.executable.unlink()
        case.executable.symlink_to(outside)
        with self.assertRaisesRegex(ValueError, "artifact path escapes the owned output base"):
            case.replay()

    def test_seed_bytes_cannot_change_after_registration(self):
        case = self.fixture()
        (case.seed / "provenance/seed/execution.json").write_text("{}\n")
        with self.assertRaisesRegex(ValueError, "seed member changed"):
            case.replay()

    def test_recorded_paging_delta_must_match_raw_counters(self):
        case = self.fixture(arm="candidate_action_paging_zero")
        case.mutate("result.json", lambda value: value["paging_delta"]["delta"].update(deserializations=1))
        with self.assertRaisesRegex(ValueError, "paging delta differs"):
            case.replay()


if __name__ == "__main__":
    unittest.main()
