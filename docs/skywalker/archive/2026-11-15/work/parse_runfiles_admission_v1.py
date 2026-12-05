"""Strict bounded replay of the wide-census-v1 scalar admission report.

This gate covers the new measurement only. The caller must independently verify a fresh daemon,
native output/behavior, and the unchanged ordinary pager error/cleanup snapshot.
"""

import argparse
import hashlib
import io
import json
import re


PREFIX = "SkyWalker finite runfiles admission measurement: "
MARKER = PREFIX[:-2]
PROFILE_ID = "wide-census-v1"
PROFILE_DIGEST = "2984500a9c698170d4c6260ef833852b2c931183316b6153d0a46b239c0c7f80"
MAX_RECORD_CHARACTERS = 16384
MAX_LOG_LINE_CHARACTERS = 1 << 20
MAX_COUNTERS = 67
LONG_MAX = (1 << 63) - 1
PROFILE_FIELDS = (
    ("id", PROFILE_ID), ("files", 2048), ("partitions", 4096), ("edges", 8192),
    ("depth", 64), ("arrayWidth", 2048), ("pathCharacters", 512), ("pathSegments", 32),
    ("prefixCharacters", 64), ("pathCharacterWork", 1 << 20), ("mappingEntries", 2050),
    ("mappingPathCharacters", 640), ("mappingPathSegments", 40),
    ("serializationObjects", 1000000), ("serializationMemos", 100000),
    ("serializationDepth", 128), ("serializationCollectionLength", 65536),
    ("serializationCollectionEntries", 2000000), ("serializationAllocationBytes", 320 << 20),
    ("codecEntries", 8192), ("codecNestedDepth", 64), ("codecPathCharacters", 1024),
    ("codecPathSegments", 64), ("codecPrefixCharacters", 256),
    ("maximumLivePartitions", 16384), ("maximumPages", 32), ("recordBytes", 4 << 20),
    ("attempts", 4), ("reconstructionPasses", 65), ("mappingWorkBytes", 256 << 20),
    ("structuralWorkBytes", 32 << 20), ("certificateWorkBytes", 16 << 20),
    ("retainedBytes", 192 << 20), ("minimumRootBytes", 1 << 30),
    ("controlBytes", 4096), ("ticketBytes", 1024), ("attemptBytes", 256),
    ("cacheCellBytes", 256), ("partitionBytes", 1024), ("slotBytes", 1024),
    ("edgeBytes", 32), ("certificateHeaderBytes", 4096), ("certificatePartitionBytes", 786),
    ("certificateEdgeBytes", 4), ("recordCopyCount", 3), ("pagerRecordCopyCount", 3),
    ("pagerOverheadBytes", 16384),
)
CAPS = dict(PROFILE_FIELDS)
PROFILE_CANONICAL = "skywalker-runfiles-admission-v1\n" + "".join(
    name + "=" + str(value) + "\n" for name, value in PROFILE_FIELDS)
WORKSPACE_BYTES = 636 << 20

SERIALIZATION = (
    ("objects", "uint"), ("memoReservations", "uint"), ("collectionEntries", "uint"),
    ("allocationBytes", "uint"), ("peakDepth", "uint"), ("dagArrays", "uint"),
    ("dagEdges", "uint"), ("dagTypedChecks", "uint"),
)
TRAVERSAL = (
    ("nodes", "uint"), ("examinedEdges", "uint"), ("maximumDepth", "uint"),
    ("pathCharacters", "uint"), ("reconstructionPasses", "uint"),
    ("rebuildNodeVisits", "uint"), ("rebuildEdgeVisits", "uint"),
)
OPERATION = (
    ("encodedBytes", "uint"), ("serialization", ("Measurement", SERIALIZATION)),
    ("traversal", ("TraversalStats", TRAVERSAL)),
)
RETAINED = (
    ("pages", "uint"), ("weakSlots", "uint"), ("pagePartitions", "uint"),
    ("pageEdges", "uint"), ("slotEdges", "uint"), ("pageChargeBytes", "uint"),
    ("slotChargeBytes", "uint"),
)
MEASUREMENT = (
    ("profileId", "text"), ("profileDigest", "text"),
    ("lastSuccessfulPublication", "operation?"), ("lastSuccessfulRestore", "operation?"),
    ("successfulOperationComponentMaxima", "operation?"),
    ("committedPublications", "uint"), ("committedRestores", "uint"),
    ("firstRestoredPages", "uint"), ("current", ("RetainedMeasurement", RETAINED)),
    ("peakPages", "uint"), ("peakWeakSlots", "uint"),
    ("peakPageEdges", "uint"), ("peakSlotEdges", "uint"),
)
TICKETS = (("current", "uint"), ("peak", "uint"))


def require(condition, message):
    if not condition:
        raise ValueError(message)


class _Cursor:
    def __init__(self, text):
        self.text = text
        self.offset = 0
        self.counters = 0

    def expect(self, literal):
        require(self.text.startswith(literal, self.offset),
                "Admission report schema differs at character " + str(self.offset))
        self.offset += len(literal)

    def value(self, kind, depth):
        if kind == "uint":
            match = re.match(r"(?:0|[1-9][0-9]{0,18})", self.text[self.offset:])
            require(match is not None, "Invalid canonical nonnegative counter")
            self.offset += len(match.group())
            value = int(match.group())
            self.counters += 1
            require(value <= LONG_MAX and self.counters <= MAX_COUNTERS,
                    "Admission counter range/count exceeded")
            return value
        if kind == "text":
            match = re.match(r"[a-z0-9-]{1,80}", self.text[self.offset:])
            require(match is not None, "Invalid bounded admission identity")
            self.offset += len(match.group())
            return match.group()
        if kind == "operation?":
            if self.text.startswith("null", self.offset):
                self.offset += 4
                return None
            return self.record("OperationMeasurement", OPERATION, depth)
        name, schema = kind
        return self.record(name, schema, depth)

    def record(self, name, schema, depth=1):
        require(depth <= 3, "Admission report nesting exceeded")
        self.expect(name + "[")
        result = {}
        for index, (field, kind) in enumerate(schema):
            if index:
                self.expect(", ")
            self.expect(field + "=")
            result[field] = self.value(kind, depth + 1)
        self.expect("]")
        return result


def _bounded(value, limit, name):
    require(type(value) is int and 0 <= value <= limit, "Admission bound exceeded: " + name)


def _validate_operation(operation, kind):
    if operation is None:
        return
    _bounded(operation["encodedBytes"], CAPS["recordBytes"], "encodedBytes")
    require(operation["encodedBytes"] > 0, "Successful operation has no encoded bytes")
    serialization = operation["serialization"]
    for name, limit in (
        ("objects", CAPS["serializationObjects"]),
        ("memoReservations", CAPS["serializationMemos"]),
        ("collectionEntries", CAPS["serializationCollectionEntries"]),
        ("allocationBytes", CAPS["serializationAllocationBytes"]),
        ("peakDepth", CAPS["serializationDepth"]),
        ("dagArrays", CAPS["serializationObjects"]),
    ):
        _bounded(serialization[name], limit, name)
    require(serialization["dagArrays"] <= serialization["objects"]
            and serialization["dagEdges"] <= serialization["collectionEntries"],
            "DAG counters exceed their admitted object/collection domain")
    traversal = operation["traversal"]
    for name, limit in (
        ("nodes", CAPS["partitions"]), ("examinedEdges", CAPS["edges"]),
        ("maximumDepth", CAPS["depth"]), ("pathCharacters", CAPS["pathCharacterWork"]),
        ("reconstructionPasses", CAPS["reconstructionPasses"]),
        ("rebuildNodeVisits", CAPS["reconstructionPasses"] * 3 * CAPS["partitions"]),
        ("rebuildEdgeVisits", CAPS["reconstructionPasses"] * 3 * CAPS["edges"]),
    ):
        _bounded(traversal[name], limit, name)
    require(traversal["nodes"] > 0, "Successful operation has no identity partitions")
    if kind == "publication":
        require(all(traversal[name] == 0 for name in (
            "reconstructionPasses", "rebuildNodeVisits", "rebuildEdgeVisits")),
            "Publication reports restoration work")
    if kind == "restore":
        require(traversal["reconstructionPasses"] >= 1,
                "Successful restore has no reconstruction pass")
    require(traversal["rebuildNodeVisits"] <= 3 * traversal["reconstructionPasses"] * traversal["nodes"]
            and traversal["rebuildEdgeVisits"] <= 3 * traversal["reconstructionPasses"] * traversal["examinedEdges"],
            "Reconstruction counters exceed the admitted traversal work")


def _scalars(operation):
    yield operation["encodedBytes"]
    yield from operation["serialization"].values()
    yield from operation["traversal"].values()


def validate_record(row):
    measurement = row["measurement"]
    require(hashlib.sha256(PROFILE_CANONICAL.encode("ascii")).hexdigest() == PROFILE_DIGEST,
            "Parser fixed profile definition changed")
    require(measurement["profileId"] == PROFILE_ID
            and measurement["profileDigest"] == PROFILE_DIGEST,
            "Admission profile identity/digest differs")
    require(row["retainedBytes"] == CAPS["retainedBytes"]
            and row["workspaceBytes"] == WORKSPACE_BYTES
            and row["minimumRootBytes"] == CAPS["minimumRootBytes"],
            "Fixed admission byte domains differ")
    publication = measurement["lastSuccessfulPublication"]
    restore = measurement["lastSuccessfulRestore"]
    maxima = measurement["successfulOperationComponentMaxima"]
    for operation, kind in ((publication, "publication"), (restore, "restore"), (maxima, "maxima")):
        _validate_operation(operation, kind)
    publications = measurement["committedPublications"]
    restores = measurement["committedRestores"]
    first = measurement["firstRestoredPages"]
    require(first <= min(publications, restores), "Distinct restorations exceed committed operations")
    require((publications > 0 or publication is None) and (restores > 0 or restore is None),
            "Operation measurements have no matching committed operation")
    # Diagnostic allocation may fail after a commit; preserve that truthful null in raw parsing.
    # The acceptance gate below requires complete successful observations.
    require((maxima is not None) == (publication is not None or restore is not None),
            "Component maxima presence differs from successful measurements")
    if maxima is not None:
        for operation in (publication, restore):
            if operation is not None:
                require(all(a >= b for a, b in zip(_scalars(maxima), _scalars(operation))),
                        "Component maxima understate a reported successful operation")
    current = measurement["current"]
    pages, slots = current["pages"], current["weakSlots"]
    for name, limit in (("pages", CAPS["maximumPages"]),
                        ("weakSlots", CAPS["maximumLivePartitions"]),
                        ("pagePartitions", pages * CAPS["partitions"]),
                        ("pageEdges", pages * CAPS["edges"]),
                        ("slotEdges", slots * CAPS["edges"])):
        _bounded(current[name], limit, name)
    require(current["pagePartitions"] >= pages, "Retained pages lack their partitions")
    require(pages <= publications, "Retained pages exceed committed publications")
    require(current["slotChargeBytes"] == 1024 * slots + 32 * current["slotEdges"],
            "Weak-slot child-vector accounting differs")
    page_base = 1024 * pages + 1024 * current["pagePartitions"] + 32 * current["pageEdges"]
    cache_bytes = current["pageChargeBytes"] - page_base
    require(cache_bytes >= 0 and cache_bytes % 256 == 0
            and cache_bytes // 256 <= current["pagePartitions"],
            "Page child-vector/cache-cell accounting differs")
    for peak, now, maximum in (
        ("peakPages", pages, min(CAPS["maximumPages"], publications)),
        ("peakWeakSlots", slots, CAPS["maximumLivePartitions"]),
        ("peakPageEdges", current["pageEdges"], CAPS["maximumPages"] * CAPS["edges"]),
        ("peakSlotEdges", current["slotEdges"], CAPS["maximumLivePartitions"] * CAPS["edges"]),
    ):
        require(now <= measurement[peak] <= maximum, "Retained peak is inconsistent: " + peak)
    tickets = row["tickets"]
    require(0 <= tickets["current"] <= tickets["peak"] <= CAPS["maximumPages"],
            "Ticket count/peak exceeds fixed authority bound")
    # This lower bound excludes unreported in-flight attempt charges. The native root ledger is
    # the authority; separately sampled ticket/page counters do not certify one atomic heap state.
    minimum_used = 4096 + current["pageChargeBytes"] + current["slotChargeBytes"]
    require(minimum_used <= CAPS["retainedBytes"], "Retained structural charges exceed reservation")
    require(4096 + tickets["current"] * 1024 <= CAPS["retainedBytes"],
            "Ticket charge exceeds retained reservation")
    return row


def parse_record(line):
    require(type(line) is str, "Admission report must be text")
    line = line.removesuffix("\n").removesuffix("\r")
    require(len(line) <= MAX_RECORD_CHARACTERS, "Admission report exceeds fixed text bound")
    if line.startswith("INFO: "):
        line = line[6:]
    require(line.startswith(PREFIX), "Admission report prefix differs")
    cursor = _Cursor(line[len(PREFIX):])
    row = {"measurement": cursor.record("Measurement", MEASUREMENT)}
    cursor.expect(" tickets=")
    row["tickets"] = cursor.record("RunfilesTicketSnapshot", TICKETS)
    for field in ("retainedBytes", "workspaceBytes", "minimumRootBytes"):
        cursor.expect(" " + field + "=")
        row[field] = cursor.value("uint", 1)
    require(cursor.offset == len(cursor.text), "Trailing admission report data")
    return validate_record(row)


def assess(row, expected_publications=23, expected_first_restores=23):
    for value in (expected_publications, expected_first_restores):
        require(type(value) is int and 0 < value <= LONG_MAX, "Invalid expected operation count")
    require(expected_first_restores <= expected_publications, "Expected restorations exceed publications")
    validate_record(row)
    measurement = row["measurement"]
    require(measurement["committedPublications"] == expected_publications,
            "Fresh-command committed rich publication count differs")
    require(measurement["firstRestoredPages"] == expected_first_restores
            and measurement["committedRestores"] >= expected_first_restores,
            "Fresh-command distinct first-restoration coverage differs")
    require(all(measurement[field] is not None for field in (
        "lastSuccessfulPublication", "lastSuccessfulRestore", "successfulOperationComponentMaxima")),
        "Successful operation measurements are incomplete")
    return {
        "status": "FINITE_RUNFILES_MEASUREMENT_GATE_PASS",
        "schema": "runfiles-admission-v1",
        "profile_id": PROFILE_ID,
        "profile_digest": PROFILE_DIGEST,
        "expected_publications": expected_publications,
        "expected_first_restores": expected_first_restores,
        "record": row,
        "component_maxima_scope": "Independent component maxima may come from different operations.",
        "accounting_scope": "Declared structural charges, with separately sampled ticket counters; not transitive native heap.",
        "required_external_gates": [
            "fresh daemon and exact registered binary/source/command provenance",
            "ordinary pager zero unsupported/failure/synchronous-cold-read/cleanup counters",
            "exact outputs and executable behavior",
        ],
        "whole_object_closure": False,
        "heap_qualification": False,
        "performance_qualification": False,
        "m3_qualification": False,
    }


def parse_lines(lines, expected_publications=23, expected_first_restores=23):
    record = None
    for line in lines:
        require(type(line) is str and len(line) <= MAX_LOG_LINE_CHARACTERS,
                "Console line exceeds parser input bound")
        if MARKER not in line:
            continue
        require(record is None, "Duplicate admission reports in one registered invocation")
        record = parse_record(line)
    require(record is not None, "Missing admission report")
    return assess(record, expected_publications, expected_first_restores)


def parse(text, expected_publications=23, expected_first_restores=23):
    require(type(text) is str, "Console input must be text")
    return parse_lines(io.StringIO(text), expected_publications, expected_first_restores)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("console")
    parser.add_argument("--expected-publications", type=int, default=23)
    parser.add_argument("--expected-first-restores", type=int, default=23)
    args = parser.parse_args()
    with open(args.console, encoding="utf-8") as stream:
        # Bounded readline avoids allocating an arbitrarily long physical console line.
        lines = iter(lambda: stream.readline(MAX_LOG_LINE_CHARACTERS + 1), "")
        result = parse_lines(lines, args.expected_publications, args.expected_first_restores)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
