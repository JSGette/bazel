"""Pure fixture checks; no Bazel or produced normalizer executable is launched."""
import copy
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import shutil
import unittest
from unittest import mock

import m3_normalizer_newcomer as newcomer
import test_m3_normalizer_reuse as fixtures


class Fixture(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.ReuseOracleTest()
        self.f.setUp()
        self.addCleanup(self.f.doCleanups)
        self.r, self.h = newcomer.reuse(), newcomer.helpers()
        self.f.h = self.h
        self.iteration = 0

    def rows(self):
        result = [copy.deepcopy(self.f.row)]
        for index in range(15):
            row = copy.deepcopy(self.f.row)
            row["mnemonic"] = "GoCompilePkg"
            row["listedOutputs"] = ["bazel-out/library%d.a" % index]
            row["actualOutputs"][0]["path"] = row["listedOutputs"][0]
            result.append(row)
        return result

    def base(self, source):
        old = str(self.f.root / "old")
        startup = ["/binary/upstream", "--ignore_all_rc_files", "--output_base=" + old + "/base",
                   "--output_user_root=" + old + "/user", "--host_jvm_args=-Xmx512m",
                   "--host_jvm_args=-Djava.io.tmpdir=" + old + "/tmp"]
        return {"argv": startup + ["build", "--jobs=1", "--local_resources=cpu=1",
            "--disk_cache=" + old + "/disk-cache", "--remote_download_outputs=minimal",
            "--repository_cache=" + old + "/repo-cache", "--repo_contents_cache=" + old + "/repo-contents",
            "--build_event_json_file=" + old + "/bep.jsonl", "--execution_log_json_file=" + old + "/execution.json",
            "--profile=" + old + "/profile.json.gz", "--", self.h.m3_normalizer.LABEL],
            "shutdown_argv": startup + ["shutdown"], "cwd": str(source),
            "create_new_directories": [old + "/" + name for name in (*newcomer.ROLE_DIRECTORIES, "disk-cache")],
            "environment": {"TMP": old + "/tmp", "TMPDIR": old + "/tmp", "GOMAXPROCS": "1"}}

    def host_patches(self, stack, foreign=lambda: [], boundary=lambda role: None):
        stack.enter_context(mock.patch.object(self.h.benchmark, "foreign_builds", side_effect=foreign))
        stack.enter_context(mock.patch.object(self.r, "daemon_boundary", side_effect=boundary))
        stack.enter_context(mock.patch.object(newcomer.os, "sysconf", return_value=100, create=True))
        stack.enter_context(mock.patch.object(newcomer.time, "CLOCK_BOOTTIME", 7, create=True))
        stack.enter_context(mock.patch.object(newcomer.time, "clock_gettime_ns", return_value=10**9, create=True))


class BoundaryAndOracleTest(Fixture):
    def test_six_case_commands_share_only_exact_cache_and_preserve_resource_flags(self):
        self.assertEqual(len(newcomer.CASES), 6)
        base = self.base(self.f.root / "source")
        for case in newcomer.CASES:
            arm, mode = newcomer.split_case(case)
            root = self.f.root / case
            commands = {name: newcomer.phase_command(base, root, arm, mode, name, "/binary/pinned")
                        for name in ("donor", "newcomer", "late-retrieval")}
            for name, command in commands.items():
                role = "donor" if name == "donor" else "newcomer"
                argv = command["argv"]
                self.assertIn("--disk_cache=" + str(root / "shared-disk-cache"), argv)
                self.assertIn("--output_base=" + str(root / role / "base"), argv)
                self.assertIn("--repository_cache=" + str(root / role / "repo-cache"), argv)
                self.assertIn("--remote_download_outputs=" + ("toplevel" if name == "late-retrieval" else mode), argv)
                self.assertIn("--jobs=1", argv)
                self.assertEqual(command["environment"]["TMP"], str(root / role / "tmp"))
                self.assertEqual(command["environment"]["GOMAXPROCS"], "1")
                self.assertEqual(argv[-2:], ["--", self.h.m3_normalizer.LABEL])
                self.assertEqual(command["create_new_directories"], [str(root / role / part) for part in newcomer.ROLE_DIRECTORIES])
                for flag in self.r.flags(arm):
                    self.assertEqual(argv.count(flag), 1)
            self.assertNotEqual(commands["donor"]["shutdown_argv"], commands["newcomer"]["shutdown_argv"])
            self.assertEqual(commands["newcomer"]["shutdown_argv"], commands["late-retrieval"]["shutdown_argv"])

    def test_duplicate_split_or_wrong_cache_flag_cannot_hide_private_cache(self):
        base = self.base(self.f.root)
        for change in ("duplicate", "split", "wrong"):
            altered = copy.deepcopy(base)
            if change == "duplicate":
                altered["argv"].insert(-2, "--disk_cache=/private")
            elif change == "split":
                altered["argv"][-2:-2] = ["--disk_cache", "/private"]
            else:
                altered["argv"] = ["--disk_cache=/private" if arg.startswith("--disk_cache=") else arg for arg in altered["argv"]]
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "flag differs"):
                newcomer.phase_command(altered, self.f.root / "run", "upstream", "minimal", "newcomer", "/binary")

    def test_registration_rejects_changed_matrix_timeout_or_qualification_before_io(self):
        template = newcomer.read(Path(newcomer.__file__).with_name("m3-normalizer-newcomer-v1-template.json"))
        for field, value in (("schema", "other"), ("cases", list(newcomer.CASES)[:-1]),
                             ("timeouts", dict(newcomer.TIMEOUTS, build_seconds=901)),
                             ("performance_claim", True), ("qualification", "PASS"),
                             ("unqualified", []), ("protocol", {})):
            with self.subTest(field=field), self.assertRaises(ValueError):
                newcomer.validate(dict(template, **{field: value}), newcomer.CASES[0])

    def test_runtime_rejects_changed_v1_helper_even_if_new_manifest_rehashes_it(self):
        runtime = self.f.root / "runtime"
        frozen = self.f.root / "immutable-helper-bundle"
        runtime.mkdir()
        frozen.mkdir()
        for name in newcomer.FILES:
            shutil.copyfile(Path(newcomer.__file__).with_name(name), runtime / name)
        hashes = {name: newcomer.sha(runtime / name) for name in newcomer.FILES}
        newcomer.dump(frozen / "bundle-sha256.json", {"files": {name: hashes[name] for name in newcomer.OLD_FILES}})
        manifest = {"reuse_bundle": {"path": str(frozen), "sha256": newcomer.REUSE_BUNDLE_SHA},
                    "runtime_files": dict(hashes)}
        # The immutable-bundle verifier itself is unchanged v1 and has its own malformed-bundle
        # tests. Here its authenticated file map is a fixture; exercise the new second binding.
        with mock.patch.object(self.r, "verify_bundle"), mock.patch.object(newcomer, "__file__", str(runtime / "m3_normalizer_newcomer.py")):
            newcomer.verify_runtime(manifest)
            helper = runtime / "m3_normalizer_reuse.py"
            helper.write_bytes(helper.read_bytes() + b"\n# changed helper\n")
            manifest["runtime_files"][helper.name] = newcomer.sha(helper)
            with self.assertRaisesRegex(ValueError, "frozen v1 helper changed"):
                newcomer.verify_runtime(manifest)
        with self.assertRaisesRegex(ValueError, "bundle pin differs"):
            newcomer.verify_runtime(dict(manifest, reuse_bundle={"path": str(frozen), "sha256": "0" * 64}))

    def test_first_boundary_rejects_prior_output_private_cache_or_nonempty_repo(self):
        for name in ("base", "user", "disk-cache", "preparation", "repo-cache/primed"):
            role = self.f.root / name.replace("/", "-")
            newcomer.create_role(role)
            phase = role / "measured"
            phase.mkdir()
            with ExitStack() as stack:
                self.host_patches(stack)
                good = newcomer.fresh_boundary(role, phase)
                self.assertTrue(good["no_preparation_invocation"])
                (role / name).mkdir() if "/" not in name else (role / name).write_text("primed")
                with self.subTest(name=name), self.assertRaises(ValueError):
                    newcomer.fresh_boundary(role, phase)

    def test_first_boundary_rejects_live_server_or_unknown_process_inventory(self):
        role = self.f.root / "requester"
        newcomer.create_role(role)
        phase = role / "measured"
        phase.mkdir()
        for foreign, server in ((None, None), ([{"pid": 1}], None), ([], {"status": "validated"})):
            with self.subTest(foreign=foreign, server=server), ExitStack() as stack:
                self.host_patches(stack, lambda: foreign, lambda role: server)
                with self.assertRaises(ValueError):
                    newcomer.fresh_boundary(role, phase)

    def test_first_boundary_rejects_symlinked_staging_directory(self):
        role = self.f.root / "symlink-requester"
        newcomer.create_role(role)
        phase = role / "measured"
        phase.mkdir()
        (role / "tmp").rmdir()
        (role / "tmp").symlink_to(self.f.root, target_is_directory=True)
        with ExitStack() as stack:
            self.host_patches(stack)
            with self.assertRaisesRegex(ValueError, "noncanonical"):
                newcomer.fresh_boundary(role, phase)

    def test_start_time_build_counter_and_instance_identity_must_all_prove_freshness(self):
        boundary = {"minimum_start_ticks": 100}
        newcomer.check_fresh_process(boundary, ("pid:[42]", 20, 200), {"num_builds": 1})
        for identity, count in ((("pid:[42]", 20, 99), 1), (("pid:[42]", 20, 200), 2)):
            with self.assertRaises(ValueError):
                newcomer.check_fresh_process(boundary, identity, {"num_builds": count})
        first = self.f.first
        next_metrics = dict(self.f.second, instance_id="00000000-0000-0000-0000-000000000020", num_builds=1)
        newcomer.check_attachment(self.f.server, ("pid:[42]", 20, 200), first, next_metrics)
        for process, metrics in ((self.f.server, next_metrics), (("pid:[42]", 20, 200), first),
                                 (("pid:[42]", 20, 200), dict(next_metrics, num_builds=2))):
            with self.assertRaises(ValueError):
                newcomer.check_attachment(self.f.server, process, first, metrics)

    def test_retrieval_is_only_second_build_on_same_newcomer_instance(self):
        newcomer.check_retrieval(self.f.server, self.f.server, self.f.first, self.f.second)
        with self.assertRaises(ValueError):
            newcomer.check_retrieval(self.f.server, self.f.server, self.f.first, dict(self.f.second, num_builds=3))
        with self.assertRaises(ValueError):
            newcomer.check_retrieval(self.f.server, ("pid:[42]", 20, 200), self.f.first, self.f.second)

    def test_same_bytes_in_replacement_cache_directory_do_not_prove_attachment(self):
        root = self.f.root / "cache-case"
        shared = root / "shared-disk-cache"
        shared.mkdir(parents=True)
        (shared / "entry").write_bytes(b"same")
        original = self.h.workload_cache.identity(shared)
        seal = newcomer.seal_cache(root, original)
        newcomer.verify_seal(seal)
        shared.rename(root / "old-cache")
        shared.mkdir()
        (shared / "entry").write_bytes(b"same")
        with self.assertRaisesRegex(ValueError, "identity changed"):
            newcomer.verify_seal(seal)
        with self.assertRaisesRegex(ValueError, "was replaced"):
            newcomer.seal_cache(root, original)

    def test_inventory_detects_changed_extra_or_symlink_cache_payload(self):
        for change in ("content", "extra", "symlink"):
            root = self.f.root / change
            shared = root / "shared-disk-cache"
            shared.mkdir(parents=True)
            payload = shared / "entry"
            payload.write_bytes(b"original")
            seal = newcomer.seal_cache(root, self.h.workload_cache.identity(shared))
            if change == "content":
                payload.write_bytes(b"changed")
            elif change == "extra":
                (shared / "extra").write_bytes(b"unexpected")
            else:
                payload.unlink()
                payload.symlink_to(self.f.root / "outside")
            with self.subTest(change=change), self.assertRaises(ValueError):
                newcomer.verify_seal(seal)

    def test_first_build_needs_all_sixteen_exact_donor_outputs_no_uncached_or_duplicate(self):
        rows = self.rows()
        allowed = self.r.seed_actions(self.f.log(rows))
        self.r.reuse_actions(self.f.log(rows), allowed, complete=True)
        variants = [rows[:-1], rows + rows[:1]]
        for field, value in (("cacheHit", False), ("runner", "remote cache hit"), ("targetLabel", "//wrong:owner"), ("exitCode", 1)):
            altered = copy.deepcopy(rows)
            altered[3][field] = value
            variants.append(altered)
        altered = copy.deepcopy(rows)
        altered[4]["actualOutputs"][0]["digest"]["hash"] = "f" * 64
        variants.append(altered)
        for altered in variants:
            with self.assertRaises(ValueError):
                self.r.reuse_actions(self.f.log(altered), allowed, complete=True)

    def test_minimal_absence_precedes_hashing_and_complete_first_build_oracle(self):
        rows = self.rows()
        allowed = self.r.seed_actions(self.f.log(rows))
        self.f.bep()
        (self.f.phase / "console.log").write_text("")
        with mock.patch.object(self.h.benchmark, "sha", side_effect=AssertionError("must not read executable")):
            result = newcomer.inspect_phase(self.f.root, self.f.phase, self.f.artifact, "minimal", "upstream",
                                            allowed, {"BazelWorkspaceStatusAction": 1})
        self.assertFalse(result["output"]["observation"]["present"])
        self.assertEqual(result["actions"]["disk_cache_hits"], 16)


class SequenceTest(Fixture):
    def simulate(self, mode, fault=None):
        self.iteration += 1
        home = self.f.root / ("simulation-" + str(self.iteration))
        home.mkdir()
        root, frozen, source = home / "run", home / "frozen", home / "source"
        source.mkdir()
        (source / "input").write_text("immutable")
        seed = frozen / "provenance/seed"
        seed.mkdir(parents=True)
        rows = self.rows()
        self.f.log(rows, seed)
        metric = {"cumulativeMetrics": {"instanceId": self.f.first["instance_id"], "numBuilds": 1},
                  "actionSummary": {"actionData": [{"mnemonic": "BazelWorkspaceStatusAction", "actionsExecuted": 1},
                      {"mnemonic": "GoCompilePkg", "actionsExecuted": 15}, {"mnemonic": "GoLink", "actionsExecuted": 1}]}}
        self.f.bep(seed, metric)
        (seed / "normalizer-behavior").mkdir()
        expected = {"output": {"name": "test-switch"}, "output_sha256": "e" * 64}
        newcomer.dump(seed / "normalizer-behavior/result.json", expected)
        binary = home / "not-an-executable"
        binary.write_bytes(b"never executed")
        registration = home / "registration.json"
        registration.write_text("{}")
        registration_identity = {"path": str(registration), "sha256": newcomer.sha(registration)}
        inventory = home / "inventory.jsonl"
        inventory.write_text(json.dumps({"path": "entry", "kind": "file", "logical_bytes": 4,
                                         "sha256": hashlib.sha256(b"seed").hexdigest()}) + "\n")
        commands = {name: newcomer.phase_command(self.base(source), root, "upstream", mode, name, str(binary))
                    for name in ("donor", "newcomer", "late-retrieval")}
        context = {"root": root, "arm": "upstream", "mode": mode, "commands": commands,
                   "binary": str(binary), "binary_sha256": newcomer.sha(binary), "frozen": frozen,
                   "inventory": inventory, "proof": {"artifact": self.f.artifact},
                   "baseline": {"root": str(home / "baseline"), "logical_bytes": 4,
                                "inventory_sha256": newcomer.sha(inventory)}}
        live = {role: False for role in ("donor", "newcomer")}
        counts = {role: 0 for role in live}
        order = []
        process = {"donor": ("pid:[42]", 10, 100), "newcomer": ("pid:[42]", 20, 200)}

        def execute(argv, cwd, env, directory, timeout, marker, interval):
            role = directory.parent.name
            name = role + "/" + directory.name
            order.append(name)
            (directory / "console.log").write_text("")
            self.assertEqual(marker, str(root / role / "base"))
            if "shutdown" in name:
                if fault == "donor-shutdown" and name == "donor/shutdown":
                    return {"returncode": 1, "timed_out": False}
                live[role] = False
                if name == "donor/shutdown":
                    if fault == "newcomer-primed":
                        (root / "newcomer/base").mkdir(parents=True)
                    elif fault == "replaced-cache":
                        (root / "shared-disk-cache").rename(root / "old-cache")
                        shutil.copytree(root / "old-cache", root / "shared-disk-cache")
                return {"returncode": 0, "timed_out": False}
            self.assertIn("--disk_cache=" + str(root / "shared-disk-cache"), argv)
            live[role] = True
            counts[role] += 1
            for part in ("base", "user"):
                (root / role / part).mkdir(exist_ok=True)
            (directory / "profile.json.gz").write_bytes(b"fixture-native-profile")
            phase_rows = copy.deepcopy(rows if directory.name != "late-retrieval" else [])
            if role == "newcomer" and fault == "uncached":
                phase_rows[0]["cacheHit"] = False
            if name == "newcomer/measured" and fault == "missing-action":
                phase_rows.pop()
            if directory.name == "late-retrieval" and fault == "late-spawn":
                phase_rows = rows[:1]
            self.f.log(phase_rows, directory)
            current = copy.deepcopy(metric)
            current["cumulativeMetrics"] = {"instanceId": self.f.first["instance_id"] if role == "donor"
                else "00000000-0000-0000-0000-000000000020", "numBuilds": counts[role]}
            if role == "newcomer" and fault == "hidden-preparation":
                current["cumulativeMetrics"]["numBuilds"] += 1
            if directory.name == "late-retrieval":
                current["actionSummary"]["actionData"] = current["actionSummary"]["actionData"][:1]
            bep = self.f.bep(directory, current)
            events = [json.loads(line) for line in bep.read_text().splitlines()]
            events[0]["started"]["uuid"] = "00000000-0000-0000-0000-%012d" % (1 if role == "donor" else counts[role] + 1)
            bep.write_text("\n".join(json.dumps(event) for event in events))
            if mode == "toplevel" or directory.name == "late-retrieval" or fault == "materialized-minimal":
                artifact = self.h.m3_normalizer_warm.artifact_path(root / role, self.f.artifact)
                artifact.parent.mkdir(parents=True, exist_ok=True)
                artifact.write_bytes(self.f.payload)
            if name == "newcomer/measured":
                if fault == "changed-cache":
                    (root / "shared-disk-cache/entry").write_bytes(b"tampered")
                elif fault == "registration":
                    registration.write_text('{"changed":true}')
            identity = process[role]
            server = {"status": "validated", "pid_namespace": identity[0], "pid": identity[1],
                      "start_ticks": identity[2], "output_base": str(root / role / "base")}
            return {"returncode": 1 if fault == "failed-build" and role == "newcomer" else 0,
                    "timed_out": False, "accounting_errors": [], "instance": {"servers": [server]}}

        def clone(source, destination, inventory, digest):
            destination.mkdir()
            (destination / "entry").write_bytes(b"seed")
            return {"hardlinks_used": False, "logical_bytes": 4, "allocated_bytes": 4096}

        def behavior(role, artifact, env):
            order.append("behavior")
            self.assertEqual(role, root / "newcomer")
            observed = newcomer.read(role / "measured/physical-artifact-observation.json")
            self.assertEqual(observed["present"], mode == "toplevel")
            if mode == "minimal":
                self.assertIn("newcomer/late-retrieval", order)
            return dict(expected, status="PASS")

        real_verify_cache = self.h.m3_normalizer_warm.verify_cache
        def verify_cache(path, inventory, digest, readonly=False):
            if str(path) != context["baseline"]["root"]:
                real_verify_cache(path, inventory, digest, readonly)

        with ExitStack() as stack:
            self.host_patches(stack, lambda: [{"pid": process[role][1]} for role in live if live[role]],
                              lambda role: {"status": "validated"} if live[Path(role).name] else None)
            for patch in (
                mock.patch.object(newcomer, "validate", return_value=context),
                mock.patch.object(newcomer.sys, "platform", "linux"),
                mock.patch.object(newcomer.shutil, "disk_usage", return_value=type("Disk", (), {"free": 100 * 1024**3})()),
                mock.patch.object(self.h.benchmark, "execute", side_effect=execute),
                mock.patch.object(self.h.m3_normalizer_warm, "clone_cache", side_effect=clone),
                mock.patch.object(self.h.m3_normalizer_warm, "run_behavior", side_effect=behavior),
                mock.patch.object(self.h.m3_normalizer_warm, "verify_cache", side_effect=verify_cache),
                mock.patch.object(self.r, "stopped_identity", side_effect=lambda identity: not any(
                    live[role] and process[role] == identity for role in live)),
                mock.patch.object(newcomer, "verify_runtime"),
                mock.patch.object(self.r, "verify_bundle"),
            ):
                stack.enter_context(patch)
            result = newcomer.run({}, "upstream-" + mode, registration_identity)
        return result, order, root

    def test_minimal_newcomer_first_invocation_reuses_without_own_preparation(self):
        result, order, root = self.simulate("minimal")
        self.assertEqual(order, ["donor/preparation", "donor/shutdown", "newcomer/measured",
                                 "newcomer/late-retrieval", "behavior", "newcomer/final-shutdown"])
        self.assertEqual(result["status"], "NORMALIZER_NEWCOMER_CAPABILITY_PASS")
        self.assertEqual(result["attachment"]["newcomer_preparation_invocations"], 0)
        self.assertEqual(result["phases"]["newcomer"]["actions"]["disk_cache_hits"], 16)
        self.assertFalse((root / "newcomer/preparation").exists())
        self.assertFalse((root / "newcomer/disk-cache").exists())
        spans = result["costs"]
        self.assertTrue(all(a["end_ns"] <= b["start_ns"] for a, b in zip(spans, spans[1:])))

    def test_toplevel_has_one_newcomer_build_and_no_late_retrieval(self):
        result, order, _ = self.simulate("toplevel")
        self.assertEqual(result["status"], "NORMALIZER_NEWCOMER_CAPABILITY_PASS")
        self.assertEqual(order, ["donor/preparation", "donor/shutdown", "newcomer/measured", "behavior", "newcomer/final-shutdown"])

    def test_failed_donor_shutdown_prevents_any_newcomer_and_retries_exact_owned_cleanup(self):
        result, order, _ = self.simulate("minimal", "donor-shutdown")
        self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
        self.assertEqual(order, ["donor/preparation", "donor/shutdown", "donor/final-shutdown"])

    def test_primed_newcomer_or_replaced_cache_is_rejected_before_first_build(self):
        for fault in ("newcomer-primed", "replaced-cache"):
            with self.subTest(fault=fault):
                result, order, _ = self.simulate("minimal", fault)
                self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
                self.assertEqual(order, ["donor/preparation", "donor/shutdown"])

    def test_bad_first_build_preserves_failure_and_still_stops_newcomer(self):
        for fault in ("uncached", "missing-action", "hidden-preparation", "changed-cache", "failed-build", "registration"):
            with self.subTest(fault=fault):
                result, order, _ = self.simulate("minimal", fault)
                self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
                self.assertNotIn("behavior", order)
                self.assertEqual(order[-1], "newcomer/final-shutdown")

    def test_materialized_minimal_fails_at_donor_before_newcomer_or_behavior(self):
        result, order, _ = self.simulate("minimal", "materialized-minimal")
        self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
        self.assertEqual(order, ["donor/preparation", "donor/final-shutdown"])

    def test_late_retrieval_cannot_hide_a_spawn(self):
        result, order, _ = self.simulate("minimal", "late-spawn")
        self.assertEqual(result["status"], "FAILED_OR_INCOMPLETE")
        self.assertNotIn("behavior", order)
        self.assertEqual(order[-2:], ["newcomer/late-retrieval", "newcomer/final-shutdown"])


if __name__ == "__main__":
    unittest.main()
