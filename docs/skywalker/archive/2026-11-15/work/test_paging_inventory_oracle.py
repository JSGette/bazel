"""Pure parser fixtures; no Bazel or workload execution."""
import copy
import json
from pathlib import Path
import tempfile
import unittest

import paging_inventory_oracle as oracle


def snapshot(package=False, **updates):
    data = dict.fromkeys(oracle.FIELDS, 0)
    if package:
        data["labelTransferFailures"] = 0
    data.update(updates)
    return "Snapshot[" + ", ".join(str(k) + "=" + str(v) for k, v in sorted(data.items())) + "]"


def inventory():
    return {"schemaVersion": 1, "status": "COLLECTED", "scope": "retained_native_graph",
        "requestClosure": False, "semanticIdentityCoverage": False, "distinctPageCount": False,
        "decodedHeapMeasurement": False, "bucketLimit": 512, "metadataCharacterLimit": 256,
        "graphSizeBefore": 9, "graphSizeAfter": 9, "nodesVisited": 9, "overflowNodes": 0,
        "oversizedMetadataNodes": 0, "stateChangedDuringSampleNodes": 0,
        "scanNanos": 200, "scanComplete": True, "buckets": [
            {"function": "ACTION_EXECUTION", "lifecycle": "DONE", "valueClass": "ActionHandle",
             "valueRole": "CURRENT", "metadata": "UNWRAPPED", "reference": True,
             "residency": "NONRESIDENT", "nodes": 4},
            {"function": "PACKAGE", "lifecycle": "DONE", "valueClass": "PackageHandle",
             "valueRole": "CURRENT", "metadata": "WRAPPED_NO_ERROR", "reference": True,
             "residency": "RESIDENT", "nodes": 5}]}


class PagingInventoryOracleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "console.log"

    def inspect(self, lines, package=True, complete=False):
        self.path.write_text("\n".join(lines))
        return oracle.inspect(self.path, package, complete)

    def test_separate_pagers_allow_pending_and_resident_top_level_leases(self):
        result = self.inspect([
            "INFO: " + oracle.ACTION + snapshot(publications=11, evictions=20),
            "INFO: " + oracle.PACKAGE + snapshot(True, residentHandles=3, leasedEncodedResidentBytes=900,
                                                pendingSerializationHandles=1),
            "INFO: " + oracle.INVENTORY + json.dumps(inventory())])
        self.assertEqual(result["status"], "DIAGNOSTIC_PASS")
        self.assertEqual(result["action"]["snapshot"]["publications"], 11)
        self.assertEqual(result["package"]["snapshot"]["residentHandles"], 3)
        self.assertEqual(result["inventory"]["retained_nodes"], 9)

    def test_missing_or_duplicate_snapshot_does_not_borrow_other_pager(self):
        for lines in ([oracle.PACKAGE + snapshot(True)],
                      [oracle.ACTION + snapshot(), oracle.ACTION + snapshot()]):
            with self.subTest(lines=lines):
                self.assertEqual(self.inspect(lines)["status"], "DIAGNOSTIC_FAIL")

    def test_failures_identity_refusal_missing_field_duplicate_and_negative_rejected(self):
        for text, package in ((snapshot(failures=1), False), (snapshot(cleanupFailures=1), False),
                (snapshot(True, labelTransferFailures=1), True),
                (snapshot(encodedResidentTargetBytes=5), False),
                (snapshot().replace("failures=0, ", ""), False),
                (snapshot().replace("failures=0", "failures=0, failures=0"), False),
                (snapshot().replace("failures=0", "failures=-1"), False)):
            with self.subTest(text=text), self.assertRaises(ValueError):
                oracle.record(text, package)

    def test_all_unsupported_attempts_require_reason_accounting(self):
        text = oracle.ACTION + snapshot(unsupportedValues=7) + "\n" + oracle.ACTION_REASONS + (
            "{nonordinary derived artifact=1, rich data or discovered modules=2, "
            "nonlocal or nonregular output metadata=4}")
        self.assertEqual(oracle.pager(text)["unsupported_registration_attempts"], oracle.PREVIOUS_CGO_REASONS)
        for changed in (text.splitlines()[0], text.replace("metadata=4", "metadata=3"),
                        text + "\n" + oracle.ACTION_REASONS + "{another=7}"):
            with self.subTest(text=changed), self.assertRaises(ValueError):
                oracle.pager(changed)

    def test_complete_inventory_and_overflow_are_accounted_separately(self):
        value = inventory()
        value["buckets"][1]["nodes"] = 3
        value["overflowNodes"] = 2
        result = oracle.inventory(json.dumps(value))
        self.assertEqual(result["retained_nodes"], 9)
        self.assertEqual(result["classified_nodes"], 7)
        self.assertFalse(result["complete_type_breakdown"])
        self.assertFalse(result["semantic_identity_coverage"])

    def test_skipped_partial_unsupported_error_and_unstable_scans_rejected(self):
        for update in ({"status": "UNSUPPORTED_BACKEND"}, {"status": "ERROR"},
                {"status": "PARTIAL_INTERRUPTED"}, {"status": "SKIPPED"}, {"scanComplete": False},
                {"graphSizeAfter": 8}, {"nodesVisited": 8}, {"stateChangedDuringSampleNodes": 1}):
            value = inventory()
            value.update(update)
            with self.subTest(update=update), self.assertRaises(ValueError):
                oracle.inventory(json.dumps(value))

    def test_bad_counts_duplicate_buckets_and_scope_overclaim_rejected(self):
        for kind in ("sum", "bool", "negative", "duplicate", "scope", "label"):
            value = inventory()
            if kind == "sum":
                value["buckets"][0]["nodes"] += 1
            elif kind == "bool":
                value["buckets"][0]["nodes"] = True
            elif kind == "negative":
                value["overflowNodes"] = -1
            elif kind == "duplicate":
                value["buckets"][1] = copy.deepcopy(value["buckets"][0])
            elif kind == "scope":
                value["semanticIdentityCoverage"] = True
            else:
                value["buckets"][0]["valueClass"] = "x" * 257
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                oracle.inventory(json.dumps(value))

    def test_duplicate_json_fields_and_wrong_top_level_rejected(self):
        for value in ("[]", "null", '{"schemaVersion":1,"schemaVersion":1}', "NaN"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                oracle.inventory(value)

    def test_cgo_requires_no_package_snapshot_and_complete_type_breakdown(self):
        lines = [oracle.ACTION + snapshot(), oracle.INVENTORY + json.dumps(inventory())]
        self.assertEqual(self.inspect(lines, False, True)["status"], "DIAGNOSTIC_PASS")
        self.assertEqual(self.inspect(lines + [oracle.PACKAGE + snapshot(True)], False)["status"], "DIAGNOSTIC_FAIL")
        value = inventory()
        value["oversizedMetadataNodes"] = 1
        self.assertEqual(self.inspect([lines[0], oracle.INVENTORY + json.dumps(value)], False, True)["status"], "DIAGNOSTIC_FAIL")

    def test_missing_and_duplicate_inventory_never_pass(self):
        lines = [oracle.ACTION + snapshot(), oracle.PACKAGE + snapshot(True)]
        for suffix in ([], [oracle.INVENTORY + json.dumps(inventory())] * 2):
            self.assertEqual(self.inspect(lines + suffix)["status"], "DIAGNOSTIC_FAIL")


if __name__ == "__main__":
    unittest.main()
