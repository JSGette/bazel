"""Bounded raw-wire and accounting mutations for the native runfiles measurement."""

from copy import deepcopy
import hashlib
import unittest

import parse_runfiles_admission_v1 as parser


def operation(publication=False):
    return {
        "encodedBytes": 1500000 if publication else 70000,
        "serialization": {
            "objects": 40000 if publication else 1000,
            "memoReservations": 18000 if publication else 300,
            "collectionEntries": 40000 if publication else 1500,
            "allocationBytes": (260 if publication else 20) << 20,
            "peakDepth": 70 if publication else 20,
            "dagArrays": 60 if publication else 20,
            "dagEdges": 4000 if publication else 400,
            "dagTypedChecks": 100 if publication else 10,
        },
        "traversal": {
            "nodes": 3881 if publication else 200,
            "examinedEdges": 7742 if publication else 400,
            "maximumDepth": 61 if publication else 12,
            "pathCharacters": 395986 if publication else 16000,
            "reconstructionPasses": 0 if publication else 1,
            "rebuildNodeVisits": 0 if publication else 600,
            "rebuildEdgeVisits": 0 if publication else 1200,
        },
    }


def fixture():
    maximum = operation(True)
    maximum["traversal"].update(reconstructionPasses=1, rebuildNodeVisits=600, rebuildEdgeVisits=1200)
    return {
        "measurement": {
            "profileId": "wide-census-v1",
            "profileDigest": "2984500a9c698170d4c6260ef833852b2c931183316b6153d0a46b239c0c7f80",
            "lastSuccessfulPublication": operation(True),
            "lastSuccessfulRestore": operation(),
            "successfulOperationComponentMaxima": maximum,
            "committedPublications": 23,
            "committedRestores": 29,
            "firstRestoredPages": 23,
            "current": {
                "pages": 23, "weakSlots": 9000, "pagePartitions": 89000,
                "pageEdges": 170000, "slotEdges": 20000,
                "pageChargeBytes": 1024 * 23 + 1024 * 89000 + 32 * 170000 + 256 * 23,
                "slotChargeBytes": 1024 * 9000 + 32 * 20000,
            },
            "peakPages": 23, "peakWeakSlots": 11000,
            "peakPageEdges": 175000, "peakSlotEdges": 24000,
        },
        "tickets": {"current": 23, "peak": 23},
        "retainedBytes": 192 << 20,
        "workspaceBytes": 636 << 20,
        "minimumRootBytes": 1 << 30,
    }


def native_record(name, fields):
    names = {"lastSuccessfulPublication": "OperationMeasurement",
             "lastSuccessfulRestore": "OperationMeasurement",
             "successfulOperationComponentMaxima": "OperationMeasurement",
             "serialization": "Measurement", "traversal": "TraversalStats",
             "current": "RetainedMeasurement"}
    values = []
    for field, value in fields.items():
        if isinstance(value, dict):
            text = native_record(names[field], value)
        else:
            text = "null" if value is None else str(value)
        values.append(field + "=" + text)
    return name + "[" + ", ".join(values) + "]"


def wire(row=None):
    row = fixture() if row is None else row
    return ("INFO: SkyWalker finite runfiles admission measurement: "
            + native_record("Measurement", row["measurement"])
            + " tickets=" + native_record("RunfilesTicketSnapshot", row["tickets"])
            + " retainedBytes=" + str(row["retainedBytes"])
            + " workspaceBytes=" + str(row["workspaceBytes"])
            + " minimumRootBytes=" + str(row["minimumRootBytes"]))


class WireTest(unittest.TestCase):
    def test_java_canonical_golden_profile_and_valid_report(self):
        self.assertEqual(len(parser.PROFILE_CANONICAL.encode("ascii")), 1068)
        self.assertEqual(hashlib.sha256(parser.PROFILE_CANONICAL.encode("ascii")).hexdigest(),
                         "2984500a9c698170d4c6260ef833852b2c931183316b6153d0a46b239c0c7f80")
        row = fixture()
        self.assertEqual(parser.parse_record(wire(row)), row)
        self.assertEqual(parser.parse_record(wire(row)[6:] + "\r\n"), row)
        result = parser.parse("ordinary native progress\n" + wire(row) + "\nfinished\n")
        self.assertEqual(result["status"], "FINITE_RUNFILES_MEASUREMENT_GATE_PASS")
        self.assertEqual(result["record"], row)
        for field in ("whole_object_closure", "heap_qualification", "performance_qualification",
                      "m3_qualification"):
            self.assertIs(result[field], False)
        self.assertEqual(len(result["required_external_gates"]), 3)

    def test_field_addition_removal_duplication_reordering_and_record_type_fail(self):
        original = wire()
        changes = (
            original.replace("profileId=", "extra=1, profileId=", 1),
            original.replace("committedPublications=23, ", "", 1),
            original.replace("committedPublications=23, ", "committedPublications=23, committedPublications=23, ", 1),
            original.replace("committedPublications=23, committedRestores=29",
                             "committedRestores=29, committedPublications=23"),
            original.replace("TraversalStats[", "UnknownTraversal[", 1),
            original.replace(", ", ",", 1),
        )
        for changed in changes:
            with self.subTest(changed=changed[:100]), self.assertRaises(ValueError):
                parser.parse_record(changed)

    def test_canonical_nonnegative_signed_long_numbers_only(self):
        original = wire()
        for bad in ("-1", "+23", "023", "23.0", "2.3e1", "true", "NaN", "Infinity",
                    str(1 << 63), "9" * 100, "23\x00"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                parser.parse_record(original.replace("committedRestores=29", "committedRestores=" + bad))
        row = fixture()
        row["measurement"]["committedRestores"] = (1 << 63) - 1
        self.assertEqual(parser.parse_record(wire(row)), row)

    def test_fixed_text_bound_and_trailing_nested_or_injected_data_fail(self):
        for text in (wire() + " ", wire() + "__import__('os')", wire() + "]",
                     wire().replace("objects=40000", "objects=Measurement[objects=40000]", 1),
                     parser.PREFIX + "x" * parser.MAX_RECORD_CHARACTERS):
            with self.subTest(length=len(text)), self.assertRaises(ValueError):
                parser.parse_record(text)

    def test_duplicate_missing_malformed_and_wrong_prefix_reports_fail(self):
        for text in ("no report", wire() + "\n" + wire(), wire() + "\n" + parser.MARKER,
                     "WARNING: " + wire()[6:], "\x1b[32m" + wire(),
                     "x" * (parser.MAX_LOG_LINE_CHARACTERS + 1)):
            with self.subTest(length=len(text)), self.assertRaises(ValueError):
                parser.parse(text)

    def test_streaming_scan_consumes_once_and_keeps_one_report(self):
        seen = []
        def lines():
            for index, line in enumerate(("start\n", wire() + "\n", "end\n")):
                seen.append(index)
                yield line
        result = parser.parse_lines(lines())
        self.assertEqual(seen, [0, 1, 2])
        self.assertEqual(result["record"]["measurement"]["firstRestoredPages"], 23)


class AccountingTest(unittest.TestCase):
    def test_profile_digest_and_exact_byte_domains_cannot_drift(self):
        for key, value in (("profileId", "tiny-v1"), ("profileDigest", "0" * 64)):
            row = fixture()
            row["measurement"][key] = value
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "identity/digest"):
                parser.parse_record(wire(row))
        for key in ("retainedBytes", "workspaceBytes", "minimumRootBytes"):
            row = fixture()
            row[key] += 1
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "byte domains"):
                parser.parse_record(wire(row))

    def test_every_fixed_serialization_and_traversal_cap_is_enforced(self):
        for section, key, value in (
            ("serialization", "objects", 1000001),
            ("serialization", "memoReservations", 100001),
            ("serialization", "collectionEntries", 2000001),
            ("serialization", "allocationBytes", (320 << 20) + 1),
            ("serialization", "peakDepth", 129),
            ("serialization", "dagArrays", 1000001),
            ("traversal", "nodes", 4097), ("traversal", "examinedEdges", 8193),
            ("traversal", "maximumDepth", 65), ("traversal", "pathCharacters", (1 << 20) + 1),
            ("traversal", "reconstructionPasses", 66),
            ("traversal", "rebuildNodeVisits", 65 * 3 * 4096 + 1),
            ("traversal", "rebuildEdgeVisits", 65 * 3 * 8192 + 1),
        ):
            row = fixture()
            row["measurement"]["lastSuccessfulRestore"][section][key] = value
            with self.subTest(section=section, key=key), self.assertRaises(ValueError):
                parser.parse_record(wire(row))
        row = fixture()
        row["measurement"]["lastSuccessfulPublication"]["encodedBytes"] = (4 << 20) + 1
        with self.assertRaises(ValueError):
            parser.parse_record(wire(row))

    def test_dag_and_reconstruction_work_are_not_unbounded_scalars(self):
        for section, key, value in (("serialization", "dagEdges", 1501),
                                    ("serialization", "dagArrays", 1001),
                                    ("traversal", "rebuildNodeVisits", 601),
                                    ("traversal", "rebuildEdgeVisits", 1201),
                                    ("traversal", "reconstructionPasses", 0)):
            row = fixture()
            row["measurement"]["lastSuccessfulRestore"][section][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                parser.parse_record(wire(row))
        row = fixture()
        row["measurement"]["lastSuccessfulPublication"]["traversal"]["reconstructionPasses"] = 1
        with self.assertRaisesRegex(ValueError, "Publication reports"):
            parser.parse_record(wire(row))

    def test_maxima_may_be_composite_but_cannot_understate_either_last_operation(self):
        row = fixture()
        parser.parse_record(wire(row))  # Neither last operation equals the composite maximum.
        for section, key in ((None, "encodedBytes"), ("serialization", "allocationBytes"),
                             ("traversal", "rebuildNodeVisits")):
            changed = deepcopy(row)
            maximum = changed["measurement"]["successfulOperationComponentMaxima"]
            (maximum if section is None else maximum[section])[key] = 0
            with self.subTest(key=key), self.assertRaises(ValueError):
                parser.parse_record(wire(changed))

    def test_high_alias_edge_vectors_must_be_paid_even_with_few_partitions(self):
        row = fixture()
        current = row["measurement"]["current"]
        current.update(pages=1, weakSlots=3, pagePartitions=3, pageEdges=8192, slotEdges=8192,
                       pageChargeBytes=1024 + 3 * 1024 + 8192 * 32,
                       slotChargeBytes=3 * 1024 + 8192 * 32)
        parser.parse_record(wire(row))
        for key in ("slotChargeBytes", "pageChargeBytes"):
            changed = deepcopy(row)
            changed["measurement"]["current"][key] -= 8192 * 32
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "accounting"):
                parser.parse_record(wire(changed))

    def test_invented_cache_residual_retained_overflow_and_false_peaks_fail(self):
        mutations = (("current", "pageChargeBytes", 1), (None, "peakPages", -1),
                     (None, "peakWeakSlots", -3000), (None, "peakPageEdges", -6000),
                     (None, "peakSlotEdges", -5000))
        for section, key, delta in mutations:
            row = fixture()
            value = row["measurement"] if section is None else row["measurement"][section]
            value[key] += delta
            with self.subTest(key=key), self.assertRaises(ValueError):
                parser.parse_record(wire(row))
        row = fixture()
        current = row["measurement"]["current"]
        current["slotEdges"] = 4000000
        current["slotChargeBytes"] = current["weakSlots"] * 1024 + current["slotEdges"] * 32
        row["measurement"]["peakSlotEdges"] = current["slotEdges"]
        with self.assertRaisesRegex(ValueError, "structural charges"):
            parser.parse_record(wire(row))

    def test_ticket_counts_are_bounded_without_inventing_atomic_page_equivalence(self):
        row = fixture()
        row["tickets"] = {"current": 0, "peak": 23}
        parser.parse_record(wire(row))
        for current, peak in ((24, 23), (33, 33), (0, 33)):
            row["tickets"] = {"current": current, "peak": peak}
            with self.subTest(current=current, peak=peak), self.assertRaisesRegex(ValueError, "Ticket"):
                parser.parse_record(wire(row))


class FreshCoverageTest(unittest.TestCase):
    def test_23_distinct_first_restores_cannot_be_replaced_by_repeat_restores(self):
        row = fixture()
        row["measurement"]["firstRestoredPages"] = 22
        row["measurement"]["committedRestores"] = 1000
        parser.parse_record(wire(row))
        with self.assertRaisesRegex(ValueError, "distinct first-restoration"):
            parser.parse(wire(row))
        row = fixture()
        row["measurement"]["committedPublications"] = 24
        with self.assertRaisesRegex(ValueError, "publication count"):
            parser.parse(wire(row))

    def test_distinct_counts_cannot_exceed_publication_or_restore_counts(self):
        for key in ("committedPublications", "committedRestores"):
            row = fixture()
            row["measurement"][key] = 22
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "Distinct restorations"):
                parser.parse_record(wire(row))

    def test_truthful_missing_diagnostics_parse_but_cannot_qualify(self):
        row = fixture()
        row["measurement"]["lastSuccessfulPublication"] = None
        parser.parse_record(wire(row))
        with self.assertRaisesRegex(ValueError, "measurements are incomplete"):
            parser.parse(wire(row))

    def test_expected_counts_must_be_explicit_positive_integers(self):
        for values in ((0, 0), (True, 1), (23, 24), (1 << 63, 23)):
            with self.subTest(values=values), self.assertRaises(ValueError):
                parser.assess(fixture(), *values)


if __name__ == "__main__":
    unittest.main()
