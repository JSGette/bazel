"""Replay newcomer capture against synthetic raw evidence, without executing any workload.

The actual source loader, immutable v1 helper bundle, six-cell commands and all raw
oracles run unchanged. Only the final evidence-copy operation is mocked. Synthetic
records are verifier tests, never native workload or milestone evidence.
"""
import copy
import hashlib
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest import mock

import capture_normalizer_newcomer as capture
from test_capture_normalizer_reuse import RawCase as ReuseCase
from test_capture_normalizer_reuse import load_source, read_rows, seal, write_json, write_rows


WORK = Path(__file__).resolve().parent
RUNTIME = WORK / "skywalker/scripts/skywalker"
REUSE = WORK / "results/skywalker-m3-normalizer-reuse/d7265b43-v1/frozen"


class RawCase:
    spawn = ReuseCase.spawn
    console = ReuseCase.console

    def __init__(self, temporary, arm="upstream", mode="minimal"):
        self.arm, self.mode = arm, mode
        self.case = f"{arm}-{mode}"
        self.work = temporary / "work"
        self.evidence = self.work / "results/skywalker-m3-normalizer-newcomer/fixture"
        self.frozen = self.evidence / "frozen"
        self.frozen.mkdir(parents=True)
        script = self.work / "capture_normalizer_newcomer.py"
        shutil.copyfile(WORK / script.name, script)
        self.capture = load_source(script)
        original = load_source(RUNTIME / "m3_normalizer_newcomer.py")
        for name in original.FILES:
            shutil.copyfile((REUSE if name in original.OLD_FILES else RUNTIME) / name,
                            self.frozen / name)
        self.newcomer = load_source(self.frozen / "m3_normalizer_newcomer.py")
        self.reuse, self.h = self.newcomer.reuse(), self.newcomer.helpers()
        self.root = temporary / "owned-cases" / self.case
        self.roles = {name: self.root / name for name in ("donor", "newcomer")}
        for role in self.roles.values():
            for name in ("base", "user", "tmp", "repo-cache", "repo-contents"):
                (role / name).mkdir(parents=True)
        shared = self.root / "shared-disk-cache"
        (shared / "cas").mkdir(parents=True)
        (shared / "cas/object").write_bytes(b"synthetic cached bytes\n")
        self.payload = b"synthetic executable bytes; do not execute\n"
        self.artifact = {"workspace": "_main", "output": "bazel-out/k8-fastbuild/bin/pkg/normalize_cmd",
                         "logical_bytes": len(self.payload),
                         "sha256": hashlib.sha256(self.payload).hexdigest()}
        self.executable = self.h.m3_normalizer_warm.artifact_path(self.roles["newcomer"], self.artifact)
        self.seed = temporary / "seed"
        self.rows = [self.spawn(index) for index in range(16)]
        write_rows(self.seed / "provenance/seed/execution.json", self.rows)
        write_rows(self.seed / "provenance/seed/bep.jsonl", self.bep_events("donor"))
        write_json(self.seed / "provenance/seed-proof.json", {"artifact": self.artifact})
        self.binaries = {}
        for name in ("upstream", "candidate"):
            path = temporary / (name + "-never-executed")
            path.write_bytes((name + " synthetic binary pin\n").encode())
            self.binaries[name] = path
        self.source_inventory = temporary / "source-inventory.json"
        source_digest = hashlib.sha256(b"package main\n").hexdigest()
        write_json(self.source_inventory, {
            "source": {"kind": "directory", "mode_before_readonly": 0o755},
            "source/empty": {"kind": "directory", "mode_before_readonly": 0o700},
            "source/main.go": {"kind": "file", "mode_before_readonly": 0o644,
                               "bytes": 13, "sha256": source_digest},
            "source/tool": {"kind": "file", "mode_before_readonly": 0o755,
                            "bytes": 13, "sha256": source_digest},
            "source/link": {"kind": "symlink", "mode_before_readonly": 0o777, "target": "main.go"},
        })
        # Independently spell out native snapshot format: file/directory write bits are removed,
        # while symlink modes and link text are retained, without following or reading the link.
        self.source_snapshot = {
            "source": {"kind": "directory", "mode": 0o555},
            "source/empty": {"kind": "directory", "mode": 0o500},
            "source/main.go": {"kind": "file", "mode": 0o444, "size": 13, "sha256": source_digest},
            "source/tool": {"kind": "file", "mode": 0o555, "size": 13, "sha256": source_digest},
            "source/link": {"kind": "symlink", "mode": 0o777, "target": "main.go"},
        }
        base = {
            "inventory": str(self.source_inventory), "inventory_sha256": capture.common.sha(self.source_inventory),
            "create_new_directories": ["/historical/root/" + name for name in
                                       ("tmp", "repo-cache", "repo-contents", "disk-cache")],
            "argv": [str(self.binaries["upstream"]), "--output_base=/historical/root/base", "build",
                     "--remote_download_outputs=toplevel", "--disk_cache=/historical/root/disk-cache",
                     "--build_event_json_file=/historical/root/bep",
                     "--execution_log_json_file=/historical/root/execution", "--profile=/historical/root/profile",
                     "--", self.h.m3_normalizer.LABEL],
            "shutdown_argv": [str(self.binaries["upstream"]), "--output_base=/historical/root/base", "shutdown"],
        }
        write_json(self.seed / "provenance/upstream-cold-prepared.json", {
            "binary": str(self.binaries["upstream"]), "binary_sha256": capture.common.sha(self.binaries["upstream"]),
            "commands": [base]})
        behavior_root = self.roles["newcomer"] / "normalizer-behavior"
        output = behavior_root / "output/switch.json"
        write_json(output, self.h.m3_normalizer.EXPECTED)
        self.behavior = {"status": "PASS", "returncode": 0, "output": self.h.m3_normalizer.EXPECTED,
                         "output_sha256": capture.common.sha(output),
                         "argv": [str(self.executable), "--json", "--outdir", str(output.parent),
                                  str(behavior_root / "switch.yaml")]}
        (behavior_root / "switch.yaml").write_bytes(self.h.m3_normalizer.INPUT)
        write_json(behavior_root / "result.json", self.behavior)
        write_json(self.seed / "provenance/seed/normalizer-behavior/result.json", self.behavior)
        self.registration = {
            "cases": list(self.newcomer.CASES), "namespace": str(self.root.parent),
            "runtime_files": {name: capture.common.sha(self.frozen / name) for name in self.newcomer.FILES},
            "seed_bundle": {"path": str(self.seed), "sha256": seal(self.seed)},
            "reuse_bundle": {"path": str(REUSE), "sha256": self.newcomer.REUSE_BUNDLE_SHA},
            "candidate": {"binary": str(self.binaries["candidate"]),
                          "binary_sha256": capture.common.sha(self.binaries["candidate"])},
        }
        write_json(self.frozen / "registration.json", self.registration)
        write_json(self.frozen / "candidate-binary.json", {"synthetic_fixture": True})
        write_json(self.frozen / "preparation.json", {"synthetic_fixture": True})
        self.bundle_sha = seal(self.frozen)
        binary = self.binaries["upstream" if arm == "upstream" else "candidate"]
        self.commands = {phase: self.newcomer.phase_command(base, self.root, arm,
            "toplevel" if phase == "late-retrieval" else mode, phase, str(binary))
            for phase in ("donor", "newcomer", "late-retrieval")}
        write_json(self.root / "manifest.json", {
            "case": self.case, "registration": self.registration, "commands": self.commands,
            "shared_cache": str(shared),
            "registration_identity": {"path": str(self.frozen / "registration.json"),
                                      "sha256": capture.common.sha(self.frozen / "registration.json")}})
        self.phases = ("donor", "newcomer", "late-retrieval") if mode == "minimal" else ("donor", "newcomer")
        self.allowed = self.reuse.seed_actions(self.seed / "provenance/seed/execution.json")
        recorded = {}
        for phase in self.phases:
            role = self.roles["donor" if phase == "donor" else "newcomer"]
            directory = self.phase(phase)
            phase_mode = "toplevel" if phase == "late-retrieval" else mode
            if phase_mode == "toplevel":
                executable = self.h.m3_normalizer_warm.artifact_path(role, self.artifact)
                executable.parent.mkdir(parents=True, exist_ok=True)
                executable.write_bytes(self.payload)
            write_rows(directory / "execution.json", [] if phase == "late-retrieval" else self.rows)
            write_rows(directory / "bep.jsonl", self.bep_events(phase))
            write_json(directory / "native-result.json", self.native(phase))
            (directory / "console.log").write_text(self.console(phase), encoding="utf-8")
            materialization = self.h.m3_normalizer_warm.inspect_phase(
                role, directory, self.artifact, phase_mode, require_link=phase != "late-retrieval")
            recorded[phase] = {
                "actions": self.reuse.reuse_actions(directory / "execution.json", self.allowed,
                    empty=phase == "late-retrieval", complete=phase != "late-retrieval"),
                "metrics": self.reuse.build_metrics(directory / "bep.jsonl"),
                "activation": self.h.m3_normalizer_warm.activation_evidence(directory, arm),
                "output": materialization}
        for role_name, role in self.roles.items():
            write_json(self.root / (role_name + "-before-invoke.json"), {
                "absent": {"base": True, "user": True, "disk-cache": True},
                "foreign_servers": [], "server": None, "no_preparation_invocation": True,
                "minimum_start_ticks": 200 if role_name == "donor" else 300,
                "clock_ticks_per_second": 100, "output_base": str(role / "base")})
        identity = self.h.workload_cache.identity(shared)
        write_json(self.root / "shared-cache-before-donor.json", identity)
        cache_seal = self.newcomer.seal_cache(self.root, identity)
        write_json(self.root / "donor-action-bindings.json", self.newcomer.bindings(self.allowed))
        attachment = {
            "status": "PASS", "donor_process": list(self.identity("donor")),
            "newcomer_process": list(self.identity("newcomer")),
            "donor_output_base": str(self.roles["donor"] / "base"),
            "newcomer_output_base": str(self.roles["newcomer"] / "base"),
            "shared_cache": cache_seal, "newcomer_preparation_invocations": 0,
            "donor_bindings_sha256": capture.common.sha(self.root / "donor-action-bindings.json"),
            "newcomer_boundary_sha256": capture.common.sha(self.root / "newcomer-before-invoke.json")}
        write_json(self.root / "attachment.json", attachment)
        shutdown = {}
        for role_name, role in self.roles.items():
            directory = role / ("shutdown" if role_name == "donor" else "final-shutdown")
            shutdown[role_name] = {"returncode": 0, "timed_out": False,
                "argv": self.commands[role_name]["shutdown_argv"]}
            write_json(directory / "native-result.json", shutdown[role_name])
            write_json(directory / "daemon-boundary.json", {"old_identity_gone": True, "server": None})
        self.result = {"case": self.case, "status": "NORMALIZER_NEWCOMER_CAPABILITY_PASS",
            "checks_passed": True, "provenance_and_shutdown_passed": True, "cleanup_or_provenance_errors": [],
            "phases": recorded, "behavior": self.behavior, "attachment": attachment, "shutdown": shutdown}
        write_json(self.root / "result.json", self.result)
        for name in ("sources-before.json", "sources-after.json"):
            write_json(self.root / name, self.source_snapshot)

    def phase(self, phase):
        return self.roles["donor"] / "preparation" if phase == "donor" else self.roles["newcomer"] / (
            "measured" if phase == "newcomer" else phase)

    def identity(self, phase):
        return ("pid:[42]", 101, 201) if phase == "donor" else ("pid:[42]", 102, 301)

    def native(self, phase):
        namespace, pid, ticks = self.identity(phase)
        role = self.roles["donor" if phase == "donor" else "newcomer"]
        return {"argv": self.commands[phase]["argv"], "returncode": 0, "timed_out": False,
            "accounting_errors": [], "instance": {"servers": [{"status": "validated",
                "output_base": str(role / "base"), "pid": pid, "start_ticks": ticks, "pid_namespace": namespace}]}}

    def bep_events(self, phase):
        # Reuse only the raw BEP shape constructor, then supply the different first-build identities.
        self.state = "resident_noop"
        events = ReuseCase.bep_events(self, "late-retrieval" if phase == "late-retrieval" else "preparation")
        ordinal = {"donor": 1, "newcomer": 2, "late-retrieval": 3}[phase]
        events[0]["started"]["uuid"] = f"00000000-0000-0000-0000-{ordinal:012d}"
        cumulative = events[5]["buildMetrics"]["cumulativeMetrics"]
        cumulative["instanceId"] = f"00000000-0000-0000-0000-{10 if phase == 'donor' else 20:012d}"
        cumulative["numBuilds"] = 2 if phase == "late-retrieval" else 1
        return events

    def mutate(self, relative, callback):
        path = self.root / relative
        value = capture.common.read(path)
        callback(value)
        write_json(path, value)

    def mutate_metrics(self, phase, callback):
        path = self.phase(phase) / "bep.jsonl"
        events = read_rows(path)
        callback(events)
        write_rows(path, events)
        metrics = self.reuse.build_metrics(path)
        self.mutate("result.json", lambda value: value["phases"][phase].update(metrics=metrics))

    def mutate_observation(self, callback):
        relative = "newcomer/measured/"
        self.mutate(relative + "physical-artifact-observation.json", callback)
        self.mutate(relative + "materialization-oracle.json", lambda value: callback(value["observation"]))
        self.mutate("result.json", lambda value: callback(value["phases"]["newcomer"]["output"]["observation"]))

    def replay(self):
        # No subprocess helper is reachable: all fixtures are bytes, and common.require_stopped
        # directly reads /proc. Loading the copied real source gives its true evidence-root boundary.
        with mock.patch.object(capture.common, "preserve") as preserved:
            try:
                self.capture.capture(self.evidence, self.bundle_sha, self.case)
            except Exception:
                preserved.assert_not_called()
                raise
            preserved.assert_called_once()
            return preserved.call_args


@unittest.skipUnless(sys.platform == "linux" and Path("/home/jgett").is_dir(),
                     "capture requires canonical Linux /home/jgett evidence roots")
class CaptureNewcomerMutationTest(unittest.TestCase):
    def fixture(self, **kwargs):
        temporary = tempfile.TemporaryDirectory(prefix="capture-newcomer-test-", dir="/home/jgett")
        self.addCleanup(temporary.cleanup)
        return RawCase(Path(temporary.name), **kwargs)

    def rejects(self, case, message):
        with self.assertRaisesRegex(ValueError, message):
            case.replay()

    def test_all_six_cells_replay_actual_frozen_source_without_executing_outputs(self):
        for arm in ("upstream", "candidate", "candidate_action_paging_zero"):
            for mode in ("minimal", "toplevel"):
                with self.subTest(arm=arm, mode=mode):
                    case = self.fixture(arm=arm, mode=mode)
                    assessment = case.replay().args[2]
                    self.assertEqual(assessment["status"], "NORMALIZER_NEWCOMER_CAPABILITY_PASS")
                    self.assertEqual(assessment["artifacts"]["newcomer"]["sha256"], case.artifact["sha256"])
                    self.assertEqual(set(assessment["replayed_phases"]), set(case.phases))
                    if mode == "minimal":
                        self.assertFalse(assessment["physical_observations"]["newcomer"]["present"])
                        self.assertTrue(case.executable.exists())  # Late retrieval stays a separate observation.
                    capture.common.verify_bundle(case.frozen, case.bundle_sha)
                    self.assertFalse(list(case.frozen.rglob("__pycache__")))

    def test_changed_frozen_source_and_unregistered_member_rejected(self):
        for kind in ("source", "extra"):
            with self.subTest(kind=kind):
                case = self.fixture()
                path = case.frozen / ("m3_normalizer_newcomer.py" if kind == "source" else "stale.pyc")
                with path.open("ab") as stream:
                    stream.write(b"\nraise AssertionError('untrusted source')\n")
                self.rejects(case, "frozen member changed|unregistered frozen member")

    def test_wrong_registration_or_self_consistent_command_is_rejected(self):
        for kind in ("digest", "command"):
            case = self.fixture()
            if kind == "digest":
                case.mutate("manifest.json", lambda value: value["registration_identity"].update(sha256="0" * 64))
            else:
                case.mutate("manifest.json", lambda value: value["commands"]["newcomer"]["argv"].insert(-2, "--jobs=999"))
                case.mutate("newcomer/measured/native-result.json", lambda value: value["argv"].insert(-2, "--jobs=999"))
            self.rejects(case, "Registration binding differs")

    def test_first_build_boundary_rejects_prior_namespace_process_or_preparation(self):
        for change in ({"absent": {"base": False, "user": True, "disk-cache": True}},
                       {"foreign_servers": [{"pid": 99}]}, {"server": {"pid": 99}},
                       {"no_preparation_invocation": False}, {"output_base": "/other/base"},
                       {"minimum_start_ticks": 0}, {"minimum_start_ticks": True}):
            with self.subTest(change=change):
                case = self.fixture()
                case.mutate("newcomer-before-invoke.json", lambda value: value.update(change))
                self.rejects(case, "First-build boundary differs")

    def test_first_build_process_must_start_after_boundary(self):
        case = self.fixture()
        case.mutate("newcomer/measured/native-result.json", lambda value:
                    value["instance"]["servers"][0].update(start_ticks=299))
        self.rejects(case, "predates the sealed first-build")

    def test_newcomer_first_invocation_cannot_be_a_primed_second_build(self):
        case = self.fixture()
        case.mutate_metrics("newcomer", lambda events:
            events[5]["buildMetrics"]["cumulativeMetrics"].update(numBuilds=2))
        self.rejects(case, "earlier build")

    def test_newcomer_requires_different_process_and_daemon_ids(self):
        case = self.fixture()
        case.mutate("newcomer/measured/native-result.json", lambda value:
                    value["instance"]["servers"][0].update(pid=101, start_ticks=201))
        case.mutate("newcomer-before-invoke.json", lambda value: value.update(minimum_start_ticks=200))
        self.rejects(case, "different daemon instance")
        case = self.fixture()
        case.mutate_metrics("newcomer", lambda events:
            events[5]["buildMetrics"]["cumulativeMetrics"].update(instanceId="00000000-0000-0000-0000-000000000010"))
        self.rejects(case, "different daemon instance")

    def test_duplicate_missing_uncached_and_mutated_nonlink_actions_are_rejected(self):
        for kind in ("duplicate", "missing", "uncached", "digest", "extra"):
            with self.subTest(kind=kind):
                case = self.fixture()
                rows = copy.deepcopy(case.rows)
                if kind == "duplicate":
                    rows.append(rows[3])
                elif kind == "missing":
                    rows.pop()
                elif kind == "uncached":
                    rows[3].update(cacheHit=False, runner="linux-sandbox")
                elif kind == "digest":
                    rows[3]["actualOutputs"][0]["digest"]["hash"] = "f" * 64
                else:
                    rows[3]["targetLabel"] = "//unregistered:target"
                write_rows(case.phase("newcomer") / "execution.json", rows)
                self.rejects(case, "duplicate cached action|complete cached action set|re-executed|outputs differ")

    def test_shared_cache_replacement_retaining_bytes_is_rejected(self):
        case = self.fixture()
        shared = case.root / "shared-disk-cache"
        shared.rename(case.root / "old-cache")
        shutil.copytree(case.root / "old-cache", shared)
        self.rejects(case, "directory identity changed")

    def test_shared_cache_content_membership_and_inventory_mutations_rejected(self):
        for kind in ("content", "extra", "inventory", "symlink"):
            with self.subTest(kind=kind):
                case = self.fixture()
                shared = case.root / "shared-disk-cache"
                if kind == "content":
                    (shared / "cas/object").write_bytes(b"changed cached bytes\n")
                elif kind == "extra":
                    (shared / "extra").write_bytes(b"new")
                elif kind == "inventory":
                    (case.root / "shared-cache-before-newcomer.jsonl").write_text("{}\n")
                else:
                    (shared / "cas/object").unlink()
                    (shared / "cas/object").symlink_to(case.executable)
                self.rejects(case, "cache contents or membership|cache inventory changed|cache contains symlink")

    def test_donor_cache_and_action_binding_records_are_not_independent_assertions(self):
        case = self.fixture()
        case.mutate("shared-cache-before-donor.json", lambda value: value.update(inode=0))
        self.rejects(case, "Shared cache namespace changed")
        case = self.fixture()
        case.mutate("donor-action-bindings.json", lambda value: value.pop())
        self.rejects(case, "Donor action bindings differ")

    def test_fake_minimal_absence_rejected_even_with_all_redundant_records_changed(self):
        for change in ({"kind": "symlink"}, {"allocated_bytes": 4096}, {"logical_bytes": 1},
                       {"present": True}, {"path": "/different/normalize_cmd"}):
            with self.subTest(change=change):
                case = self.fixture()
                case.mutate_observation(lambda value: value.update(change))
                self.rejects(case, "Minimal output|Materialization contradicts|Historical output observation")

    def test_late_retrieval_requires_same_process_and_same_daemon(self):
        case = self.fixture()
        case.mutate("newcomer/late-retrieval/native-result.json", lambda value:
                    value["instance"]["servers"][0].update(start_ticks=999))
        self.rejects(case, "changed/restarted its daemon")
        case = self.fixture()
        case.mutate_metrics("late-retrieval", lambda events:
            events[5]["buildMetrics"]["cumulativeMetrics"].update(instanceId="00000000-0000-0000-0000-000000000999"))
        self.rejects(case, "changed/restarted its daemon")

    def test_late_retrieval_cannot_execute_cached_or_physical_actions(self):
        case = self.fixture()
        write_rows(case.phase("late-retrieval") / "execution.json", [case.rows[0]])
        self.rejects(case, "re-entered spawn execution")

    def test_shutdown_argv_status_and_owned_process_disappearance_are_bound(self):
        for kind in ("argv", "status", "alive"):
            with self.subTest(kind=kind):
                case = self.fixture()
                if kind == "alive":
                    case.mutate("donor/shutdown/daemon-boundary.json", lambda value: value.update(old_identity_gone=False))
                else:
                    def change(value):
                        if kind == "argv":
                            value["argv"][1] = "--output_base=/other/base"
                        else:
                            value["returncode"] = 33
                    case.mutate("donor/shutdown/native-result.json", change)
                    case.mutate("result.json", lambda value: change(value["shutdown"]["donor"]))
                self.rejects(case, "Owned daemon shutdown differs")

    def test_attachment_boundary_and_preparation_counter_must_match_raw_evidence(self):
        for change in ({"newcomer_boundary_sha256": "0" * 64}, {"donor_bindings_sha256": "0" * 64},
                       {"newcomer_preparation_invocations": 1}, {"newcomer_preparation_invocations": False}):
            case = self.fixture()
            case.mutate("attachment.json", lambda value: value.update(change))
            case.mutate("result.json", lambda value: value["attachment"].update(change))
            self.rejects(case, "Attachment proof differs")

    def test_behavior_command_input_bytes_and_seed_output_digest_are_bound(self):
        for kind in ("argv", "input", "bytes"):
            with self.subTest(kind=kind):
                case = self.fixture()
                root = case.roles["newcomer"] / "normalizer-behavior"
                if kind == "input":
                    (root / "switch.yaml").write_bytes(b"name: changed\n")
                elif kind == "argv":
                    case.mutate("newcomer/normalizer-behavior/result.json", lambda value: value["argv"].__setitem__(0, "/other/executable"))
                    case.mutate("result.json", lambda value: value["behavior"]["argv"].__setitem__(0, "/other/executable"))
                else:
                    output = root / "output/switch.json"
                    output.write_bytes(output.read_bytes() + b"\n")
                    digest = capture.common.sha(output)
                    case.mutate("newcomer/normalizer-behavior/result.json", lambda value: value.update(output_sha256=digest))
                    case.mutate("result.json", lambda value: value["behavior"].update(output_sha256=digest))
                self.rejects(case, "Behavior command/input binding|Behavior bytes differ")

    def test_final_binary_source_seed_and_executable_mutations_rejected(self):
        for kind in ("binary", "source", "seed", "executable"):
            with self.subTest(kind=kind):
                case = self.fixture()
                if kind == "binary":
                    case.binaries["upstream"].write_bytes(b"changed")
                elif kind == "source":
                    case.mutate("sources-after.json", lambda value: value.update(synthetic_source="changed"))
                elif kind == "seed":
                    (case.seed / "provenance/seed/execution.json").write_text("{}\n")
                else:
                    case.executable.write_bytes(b"X" * len(case.payload))
                self.rejects(case, "Binary changed|Source inventory changed|seed member changed|Final executable differs")

    def test_coordinated_source_records_cannot_replace_registered_readonly_inventory(self):
        changes = {
            "missing": lambda value: value.pop("source/main.go"),
            "extra": lambda value: value.update(unregistered={"kind": "directory", "mode": 0o555}),
            "writable_file": lambda value: value["source/main.go"].update(mode=0o644),
            "writable_directory": lambda value: value["source"].update(mode=0o755),
            "symlink_mode": lambda value: value["source/link"].update(mode=0o555),
            "symlink_target": lambda value: value["source/link"].update(target="different.go"),
            "digest": lambda value: value["source/main.go"].update(sha256="f" * 64),
            "size": lambda value: value["source/main.go"].update(size=14),
        }
        for name, change in changes.items():
            with self.subTest(change=name):
                case = self.fixture()
                for filename in ("sources-before.json", "sources-after.json"):
                    case.mutate(filename, change)
                self.rejects(case, "Source inventory changed|registered readonly inventory")

    def test_registered_source_inventory_bytes_must_match_seed_command_digest(self):
        case = self.fixture()
        case.source_inventory.write_bytes(case.source_inventory.read_bytes() + b"\n")
        self.rejects(case, "Registered source inventory digest changed")


if __name__ == "__main__":
    unittest.main()
