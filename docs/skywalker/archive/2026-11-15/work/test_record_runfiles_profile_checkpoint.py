"""Pure negative acceptance checks; no native jobs or real status writes."""

from copy import deepcopy
import importlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import record_runfiles_profile_checkpoint as record


def all_cases():
    return record.REQUIRED_EXECUTED | record.previous.REQUIRED_EXECUTED


def targets():
    return {"baseline/Target" + str(i) for i in range(117)} | record.ADDED_TARGETS


def status_fixture():
    return {
        "revision": "packaged-revision",
        "source_tree": "packaged-tree",
        "deliverable_artifacts": {"binary": "untouched"},
        "latest_tested_checkpoint": "packaged-checkpoint",
        "latest_validation_binary": {"revision": "old-binary"},
        "overall_status": "INCOMPLETE",
        "milestones": {"M0": "HOLD", "M3": "HOLD"},
        "latest_source_revision": record.BASE_REVISION,
        "source_state": "prior source proof",
        "post_checkpoint_prototypes": {
            record.BASE_ENTRY: {
                "snapshot": record.BASE_SNAPSHOT,
                "source_revision": record.BASE_REVISION,
                "native_targets": 117,
                "preserved_failed_attempt": {"snapshot": "paging214", "hash": "old-214"},
                "preserved_retirement_failure": {"snapshot": "paging215", "hash": "old-215"},
            },
            "independent_workload": {"status": "PASS", "cache_cleanup": {"preserved": True}},
        },
        "latest_evidence": {"independent": "unchanged"},
        "validation_totals": {"historical": 123},
    }


def entry_fixture():
    return {
        "snapshot": "paging999",
        "source_revision": "b" * 40,
        "native_passed_cases": 6000,
        "native_skipped_cases": 32,
        "native_unique_cases": 6032,
        "native_targets": 119,
        "provenance": {"commit": "sealed-commit"},
        "native_runs": [{"summary": "sealed-focused"}, {"summary": "sealed-regression"}],
        "qualification": "M0_M3_INCOMPLETE",
        "performance_claim": False,
    }


class ExecutionProofTest(unittest.TestCase):
    def test_every_new_and_previous_assertion_must_execute(self):
        cases = all_cases()
        record.validate_required_execution(cases, set())
        for case in cases:
            with self.subTest(missing=case), self.assertRaisesRegex(ValueError, "did not execute"):
                record.validate_required_execution(cases - {case}, set())
            with self.subTest(skipped=case), self.assertRaisesRegex(ValueError, "did not execute"):
                record.validate_required_execution(cases, {case})

    def test_both_ambiguous_commit_outcomes_are_required(self):
        required = {case for case in record.REQUIRED_EXECUTED if "opaqueAmbiguous" in case[1]}
        self.assertEqual(len(required), 4)
        for method in ("opaqueAmbiguousRemoval", "opaqueAmbiguousReplacement"):
            self.assertEqual({case[1].split("=")[-1] for case in required
                              if case[1].startswith(method)}, {"false]", "true]"})

    def test_exact_target_membership_rejects_same_count_substitution(self):
        expected = targets()
        record.validate_campaign(expected, expected, all_cases(), set(),
                                 "Build completed successfully; 119 tests pass")
        substitute = (expected - {next(iter(expected))}) | {"unrelated/Pass"}
        for changed in (substitute, expected - {next(iter(expected))}, expected | {"extra/Pass"}):
            with self.subTest(changed=changed), self.assertRaisesRegex(ValueError, "exact 119"):
                record.validate_campaign(changed, expected, all_cases(), set(),
                                         "Build completed successfully; 119 tests pass")

    def test_success_log_cannot_replace_native_cases_or_change_target_count(self):
        for log in ("119 tests pass", "Build completed successfully; 118 tests pass",
                    "Build completed successfully; 1190 tests pass"):
            with self.subTest(log=log), self.assertRaisesRegex(ValueError, "did not pass"):
                record.validate_campaign(targets(), targets(), all_cases(), set(), log)
        with self.assertRaisesRegex(ValueError, "did not execute"):
            record.validate_campaign(targets(), targets(), {("unrelated", "pass")}, set(),
                                     "Build completed successfully; 119 tests pass")

    def test_import_does_not_validate_or_write_evidence(self):
        with mock.patch.object(record.proof, "validate_snapshot", side_effect=AssertionError), \
             mock.patch.object(record.proof, "read_json", side_effect=AssertionError), \
             mock.patch("os.replace", side_effect=AssertionError):
            importlib.reload(record)


class BaselineMembershipTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.summaries = {}
        for label, names in (("paging216-full-focused", range(20)),
                             ("paging216-full-regression", range(20, 117))):
            directory = self.root / label
            directory.mkdir()
            path = directory / "summary.json"
            path.write_text(json.dumps({"snapshot": label, "targets": [
                {"target": "baseline/Target" + str(i)} for i in names]}), encoding="utf-8")
            self.summaries[label] = {"summary_sha256": record.proof.digest(path)}
        self.commit_path = self.root / "paging216-commit.json"
        self.commit_path.write_text(json.dumps({"revision": record.BASE_REVISION,
                                               "validation": self.summaries}), encoding="utf-8")
        self.patches = [mock.patch.object(record.proof, "EVIDENCE", self.root),
                        mock.patch.object(record, "BASE_COMMIT_SHA",
                                          record.proof.digest(self.commit_path))]
        for patch in self.patches:
            patch.start()
            self.addCleanup(patch.stop)

    def test_sealed_baseline_extends_by_exact_two_targets(self):
        self.assertEqual(record.expected_targets(), targets())

    def test_replaced_baseline_summary_or_commit_is_rejected(self):
        path = self.root / "paging216-full-focused/summary.json"
        raw = path.read_bytes()
        path.write_bytes(raw + b" ")
        with self.assertRaisesRegex(ValueError, "membership attestation changed"):
            record.expected_targets()
        path.write_bytes(raw)
        self.commit_path.write_bytes(self.commit_path.read_bytes() + b" ")
        with self.assertRaisesRegex(ValueError, "commit attestation changed"):
            record.expected_targets()


class StatusScopeTest(unittest.TestCase):
    def test_only_new_source_entry_and_latest_source_fields_change(self):
        before = status_fixture()
        unchanged = deepcopy(before)
        after = record.amended_status(before, entry_fixture())
        self.assertEqual(before, unchanged)
        for key in ("revision", "source_tree", "deliverable_artifacts", "latest_tested_checkpoint",
                    "latest_validation_binary", "overall_status", "milestones"):
            self.assertEqual(after[key], before[key])
        for key, value in before["post_checkpoint_prototypes"].items():
            self.assertEqual(after["post_checkpoint_prototypes"][key], value)
        self.assertEqual(after["latest_evidence"]["independent"], "unchanged")
        self.assertEqual(after["validation_totals"]["historical"], 123)
        added = after["post_checkpoint_prototypes"][record.ENTRY]
        self.assertEqual(added["prior_source_entry_sha256"],
                         record.canonical_sha(before["post_checkpoint_prototypes"][record.BASE_ENTRY]))
        self.assertFalse(added["performance_claim"])
        self.assertEqual(added["qualification"], "M0_M3_INCOMPLETE")
        self.assertEqual(record.amended_status(after, entry_fixture()), after)

    def test_other_source_checkpoint_or_conflicting_entry_cannot_be_overwritten(self):
        current = status_fixture()
        current["latest_source_revision"] = "c" * 40
        with self.assertRaisesRegex(ValueError, "Another source checkpoint"):
            record.amended_status(current, entry_fixture())
        current = status_fixture()
        current["post_checkpoint_prototypes"][record.ENTRY] = {"different": True}
        with self.assertRaisesRegex(ValueError, "Existing profile entry differs"):
            record.amended_status(current, entry_fixture())

    def test_missing_or_changed_prior_source_proof_is_rejected(self):
        for field, value in (("snapshot", "paging215"), ("source_revision", "c" * 40),
                             ("native_targets", 116)):
            current = status_fixture()
            current["post_checkpoint_prototypes"][record.BASE_ENTRY][field] = value
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "216 source entry"):
                record.amended_status(current, entry_fixture())

    def test_default_cli_only_checks_and_explicit_record_uses_compare_and_swap(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "status.json"
            path.write_text(json.dumps(status_fixture()), encoding="utf-8")
            before = path.read_bytes()
            with mock.patch.object(record.proof, "STATUS", path), \
                 mock.patch.object(record, "build_entry", return_value=entry_fixture()), \
                 mock.patch("sys.stdout", new_callable=io.StringIO):
                record.main(["paging999"])
                self.assertEqual(path.read_bytes(), before)
                record.main(["paging999", "--record"])
                written = json.loads(path.read_bytes())
                self.assertEqual(written, record.amended_status(json.loads(before), entry_fixture()))
                path.write_bytes(b"concurrent replacement")
                with self.assertRaisesRegex(ValueError, "Status changed"):
                    record.write_status(before, written)
                self.assertEqual(path.read_bytes(), b"concurrent replacement")
                self.assertEqual(set(Path(directory).iterdir()), {path})


class CaptureOnlyTest(unittest.TestCase):
    def test_invalid_label_and_uncommitted_source_fail_before_native_acceptance(self):
        for label in ("../paging999", "/paging999", "paging999/", "paging999\x00"):
            with self.subTest(label=label), \
                 mock.patch.object(record.proof, "validate_snapshot") as validate, \
                 self.assertRaisesRegex(ValueError, "Invalid snapshot"):
                record.build_entry(label)
            validate.assert_not_called()
        with mock.patch.object(record.proof, "validate_snapshot",
                               return_value=({"revision": record.BASE_REVISION}, {})), \
             self.assertRaisesRegex(ValueError, "not committed"):
            record.build_entry("paging999")

    def test_raw_capture_rejection_cannot_be_replaced_by_passing_summary(self):
        commit = {"revision": "b" * 40, "validation": {"paging999-full": {}}}
        with mock.patch.object(record.proof, "validate_snapshot", return_value=(commit, {})), \
             mock.patch.object(record.proof, "validate_run", side_effect=ValueError("raw hash changed")), \
             self.assertRaisesRegex(ValueError, "raw hash changed"):
            record.build_entry("paging999")


if __name__ == "__main__":
    unittest.main()
