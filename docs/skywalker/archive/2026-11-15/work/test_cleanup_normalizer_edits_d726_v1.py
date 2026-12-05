"""Pure cleanup admission mutations; never run a real plan or deletion."""
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import stat
import unittest
from unittest.mock import patch

import cleanup_normalizer_edits_d726_v1 as cleanup


def complete_status():
    return {"post_checkpoint_prototypes": {cleanup.KEY: {
        "status": "FINITE_TOPLEVEL_EDIT_MATRIX_PASS", "passed_cases": 6, "required_cases": 6,
        "qualification": "M3_HOLD", "performance_claim": False,
        "cases": [{"case": case, "accepted_pass": True, "status": "NORMALIZER_EDIT_CAPABILITY_PASS",
                   "runner_returncode": 0, "capture_returncode": 0} for case in cleanup.CASES]}}}


class CleanupAdmissionTest(unittest.TestCase):
    @unittest.skipUnless(os.name == "posix", "Native directory symlink fixture requires POSIX")
    def test_native_file_inventory_skips_install_directory_alias_without_following_it(self):
        with tempfile.TemporaryDirectory() as temporary:
            home = Path(temporary).resolve()
            namespace, evidence = home / "cohort", home / "evidence"
            root = namespace / "case"
            base, install = root / "base", root / "user/install/digest"
            base.mkdir(parents=True)
            install.mkdir(parents=True)
            (install / "not-a-base-diagnostic").write_bytes(b"installation payload")
            (base / "install").symlink_to(install, target_is_directory=True)
            native = base / "command.log"
            native.write_bytes(b"native log")
            capture = evidence / "case-capture"
            capture.mkdir(parents=True)
            (capture / "capture.json").write_text(json.dumps({"files": {}}))
            with patch.object(cleanup, "NAMESPACE", namespace), patch.object(cleanup, "EVIDENCE", evidence), \
                    patch.object(cleanup, "CASES", ("case",)), patch.object(cleanup, "RECOVERY_PINS", {}):
                rows = cleanup.additional_evidence()
                self.assertEqual([row["source"] for row in rows], [str(native)])
                (base / "dangling-log").symlink_to("missing-native.log")
                with self.assertRaisesRegex(RuntimeError, "unregistered native"):
                    cleanup.additional_evidence()

    @unittest.skipUnless(os.name == "posix", "Native symlink/mode fixture requires POSIX")
    def test_captured_native_alias_requires_exact_link_target_bytes_and_mode(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve() / "case"
            base = root / "base"
            base.mkdir(parents=True)
            target, alias = base / "java.actual.log", base / "java.log"
            target.write_bytes(b"native diagnostics")
            alias.symlink_to(target.name)
            pin = {"source_symlink_target": target.name, "bytes": target.stat().st_size,
                   "sha256": cleanup.sha(target), "source_mode": stat.S_IMODE(target.stat().st_mode)}
            self.assertEqual(cleanup.verify_pinned_source(alias, pin, root),
                             {"source_symlink_target": target.name, "resolved_source": str(target)})
            with self.assertRaisesRegex(RuntimeError, "alias differs"):
                cleanup.verify_pinned_source(alias, {**pin, "source_symlink_target": None}, root)
            second = base / "java.same-bytes.log"
            second.write_bytes(target.read_bytes())
            alias.unlink()
            alias.symlink_to(second.name)
            with self.assertRaisesRegex(RuntimeError, "alias differs"):
                cleanup.verify_pinned_source(alias, pin, root)
            alias.unlink()
            alias.write_bytes(target.read_bytes())
            with self.assertRaisesRegex(RuntimeError, "alias differs"):
                cleanup.verify_pinned_source(alias, pin, root)
            alias.unlink()
            alias.symlink_to(target.name)
            target.write_bytes(b"changed native bytes")
            with self.assertRaisesRegex(RuntimeError, "differs from sealed"):
                cleanup.verify_pinned_source(alias, pin, root)
            target.write_bytes(b"native diagnostics")
            target.chmod(pin["source_mode"] ^ 0o100)
            with self.assertRaisesRegex(RuntimeError, "differs from sealed"):
                cleanup.verify_pinned_source(alias, pin, root)

    @unittest.skipUnless(os.name == "posix", "Native symlink fixture requires POSIX")
    def test_even_matching_alias_bytes_cannot_escape_exact_case_base(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve() / "case"
            (root / "base").mkdir(parents=True)
            target = root / "source.log"
            target.write_bytes(b"same")
            alias = root / "base/java.log"
            alias.symlink_to("../source.log")
            with self.assertRaisesRegex(RuntimeError, "escaped owned base"):
                cleanup.source_link_metadata(alias, "../source.log", root)

    @unittest.skipUnless(os.name == "posix", "Native symlink fixture requires POSIX")
    def test_archive_inventory_records_captured_alias_but_rejects_new_alias(self):
        with tempfile.TemporaryDirectory() as temporary:
            home = Path(temporary).resolve()
            namespace, evidence = home / "cohort", home / "evidence"
            root = namespace / "case"
            base = root / "base"
            base.mkdir(parents=True)
            target, alias = base / "java.actual.log", base / "java.log"
            target.write_bytes(b"sealed log")
            alias.symlink_to(target.name)
            capture = evidence / "case-capture"
            capture.mkdir(parents=True)
            pin = {"source": str(alias), "source_symlink_target": target.name,
                   "bytes": target.stat().st_size, "sha256": cleanup.sha(target),
                   "source_mode": stat.S_IMODE(target.stat().st_mode)}
            (capture / "capture.json").write_text(json.dumps({"files": {"run/base/java.log": pin}}))
            with patch.object(cleanup, "NAMESPACE", namespace), patch.object(cleanup, "EVIDENCE", evidence), \
                    patch.object(cleanup, "CASES", ("case",)), patch.object(cleanup, "RECOVERY_PINS", {}):
                rows = cleanup.additional_evidence()
                row = next(row for row in rows if row["source"] == str(alias))
                self.assertEqual(row["source_symlink_target"], target.name)
                self.assertEqual(row["resolved_source"], str(target))
                (base / "new-alias").symlink_to(target.name)
                with self.assertRaisesRegex(RuntimeError, "unregistered native"):
                    cleanup.additional_evidence()

    def test_recorder_recovery_binds_original_process_source_and_unchanged_status(self):
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary).resolve() / "work"
            evidence = work / "results/edits"
            directory = evidence / "recorder-recovery-v2"
            directory.mkdir(parents=True)
            old, new = work / "record_normalizer_edits.py", work / "record_normalizer_edits_v2.py"
            old.write_bytes(b"original recorder")
            new.write_bytes(b"reviewed replacement")
            (directory / "original-recorder.py").write_bytes(old.read_bytes())
            helpers = {"record_normalizer_edits.py": cleanup.sha(old),
                       "record_normalizer_edits_v2.py": cleanup.sha(new)}
            observed = {"status": "IDENTIFIED_RECORDER_REPLACEMENT", "pid": 2768501,
                        "process_start_ticks": 8691653,
                        "argv": ["python3", "-B", str(old), cleanup.NAME, "--matrix-sha256", cleanup.MATRIX_SHA],
                        "original_recorder_sha256": helpers[old.name],
                        "replacement_recorder_sha256": helpers[new.name],
                        "status_before_sha256": "a" * 64, "native_invocations_repeated": False}
            identity = directory / "identified-process.json"
            identity.write_text(json.dumps(observed))
            stopped = {"status": "RECORDER_INTERRUPTED_BEFORE_STATUS_WRITE", "process_signalled": True,
                       "pidfd_exit_observed": True, "native_invocations_repeated": False,
                       "identified_process_sha256": cleanup.sha(identity), "status_after_sha256": "a" * 64}
            interruption = directory / "interruption.json"
            interruption.write_text(json.dumps(stopped))
            pins = {path.name: cleanup.sha(path) for path in directory.iterdir()}
            with patch.object(cleanup, "WORK", work), patch.object(cleanup, "EVIDENCE", evidence), \
                    patch.object(cleanup, "HELPER_PINS", helpers), patch.object(cleanup, "RECOVERY_PINS", pins):
                recovery = cleanup.recording_recovery()
                self.assertFalse(recovery["native_invocations_repeated"])
                self.assertTrue(recovery["status_unchanged_during_interruption"])
                for field, changed in (("pidfd_exit_observed", False), ("status_after_sha256", "b" * 64),
                                       ("native_invocations_repeated", True)):
                    mutation = {**stopped, field: changed}
                    interruption.write_text(json.dumps(mutation))
                    # Even a consistently rehashed envelope cannot erase these semantic checks.
                    pins["interruption.json"] = cleanup.sha(interruption)
                    with self.subTest(field=field), self.assertRaisesRegex(RuntimeError, "interruption"):
                        cleanup.recording_recovery()
                interruption.write_text(json.dumps(stopped))
                pins["interruption.json"] = cleanup.sha(interruption)
                new.write_bytes(b"changed replacement")
                with self.assertRaisesRegex(RuntimeError, "source changed"):
                    cleanup.recording_recovery()

    def test_exact_allowlist_preserves_sources_and_evidence(self):
        paths = cleanup.fixed_targets()
        self.assertEqual(len(paths), 36)
        self.assertEqual(len(set(paths)), 36)
        for case in cleanup.CASES:
            root = cleanup.NAMESPACE / case
            self.assertEqual({path.name for path in paths if path.parent == root}, set(cleanup.CHILDREN))
            for child in ("source", "baseline", "edited", "edited-noop", "final-shutdown", "inventories"):
                preserved = root / child
                self.assertFalse(any(preserved == path or preserved.is_relative_to(path) for path in paths))
        self.assertFalse(any(cleanup.EVIDENCE == path or cleanup.EVIDENCE.is_relative_to(path) for path in paths))
        self.assertTrue(all(path.parent.parent == cleanup.NAMESPACE for path in paths))

    def test_pending_recording_stops_before_evidence_or_source_reads(self):
        with patch.object(cleanup, "read", return_value={}), patch.object(
                cleanup, "sha", side_effect=AssertionError("read after pending-status guard")):
            with self.assertRaisesRegex(RuntimeError, "has not recorded"):
                cleanup.verify_evidence()

    def test_mount_guard_rejects_same_target_and_escaped_descendants(self):
        target = Path("/owned/cache space")
        for mount in ("/owned/cache\\040space", "/owned/cache\\040space/nested"):
            with self.subTest(mount=mount), patch.object(Path, "read_text", return_value="1 0 0:1 / " + mount + " rw - bind x rw\n"):
                with self.assertRaisesRegex(RuntimeError, "mounted target"):
                    cleanup.no_mounted_descendants((target,))
        with patch.object(Path, "read_text", return_value="1 0 0:1 / /owned rw - ext4 x rw\n"):
            cleanup.no_mounted_descendants((target,))

    def test_partial_or_promoted_status_cannot_authorize_cleanup(self):
        baseline = complete_status()
        cleanup.recorded_entry(baseline)
        for field, value in (("status", "PARTIAL_EDIT_EVIDENCE"), ("passed_cases", 5),
                             ("required_cases", 5), ("qualification", "M3_PASS"), ("performance_claim", True)):
            with self.subTest(field=field):
                status = deepcopy(baseline)
                status["post_checkpoint_prototypes"][cleanup.KEY][field] = value
                with self.assertRaisesRegex(RuntimeError, "has not recorded"):
                    cleanup.recorded_entry(status)

    def test_missing_reordered_failed_or_boolean_returncode_case_is_rejected(self):
        baseline = complete_status()
        variants = []
        for mode in ("missing", "reordered", "failed", "unaccepted", "boolean"):
            status = deepcopy(baseline)
            cases = status["post_checkpoint_prototypes"][cleanup.KEY]["cases"]
            if mode == "missing":
                cases.pop()
            elif mode == "reordered":
                cases.reverse()
            elif mode == "failed":
                cases[-1]["capture_returncode"] = 1
            elif mode == "unaccepted":
                cases[-1]["accepted_pass"] = False
            else:
                cases[-1]["runner_returncode"] = False
            variants.append((mode, status))
        for mode, status in variants:
            with self.subTest(mode=mode), self.assertRaisesRegex(RuntimeError, "recorded cases"):
                cleanup.recorded_entry(status)

    def test_command_cache_paths_are_exact_not_prefix_or_split_matches(self):
        root = cleanup.NAMESPACE / cleanup.CASES[0]
        options = (("output_base", "base"), ("output_user_root", "user"),
                   ("repository_cache", "repo-cache"), ("repo_contents_cache", "repo-contents"),
                   ("disk_cache", "disk-cache"))
        command = {"argv": ["binary", *["--" + option + "=" + str(root / child) for option, child in options]],
                   "cwd": str(root / "source"), "environment": {"TMP": str(root / "tmp"), "TMPDIR": str(root / "tmp")},
                   "create_new_directories": [str(root / child) for child in ("tmp", "repo-cache", "repo-contents", "disk-cache")]}
        cleanup.validate_command_paths(command, root)
        for value in (["--output_base", str(root / "base")], ["--output_base_extra=" + str(root / "base")],
                      ["--output_base=" + str(root / "source")], [command["argv"][1], command["argv"][1]]):
            changed = deepcopy(command)
            changed["argv"][1:2] = value
            with self.subTest(value=value), self.assertRaisesRegex(RuntimeError, "cache/output path"):
                cleanup.validate_command_paths(changed, root)
        changed = deepcopy(command)
        changed["environment"]["TMP"] = str(root / "source")
        with self.assertRaisesRegex(RuntimeError, "source/tmp"):
            cleanup.validate_command_paths(changed, root)

    def test_sealed_tree_rejects_byte_drift_and_unindexed_members(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            payload = root / "capture.json"
            payload.write_text("sealed")
            files = {"capture.json": cleanup.sha(payload)}
            cleanup.verify_tree(root, files)
            payload.write_text("changed")
            with self.assertRaisesRegex(RuntimeError, "bytes differ"):
                cleanup.verify_tree(root, files)
            payload.write_text("sealed")
            (root / "extra.json").write_text("unsealed")
            with self.assertRaisesRegex(RuntimeError, "membership"):
                cleanup.verify_tree(root, files)


if __name__ == "__main__":
    unittest.main()
