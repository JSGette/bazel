"""Strict observation oracle; retained nodes are not semantic identity coverage."""
import collections
import json
from pathlib import Path
import re

ACTION = "SkyWalker cumulative async action-payload snapshot (publication may be pending): "
PACKAGE = "SkyWalker cumulative async package-payload snapshot (publication may be pending): "
ACTION_REASONS = "SkyWalker cumulative unsupported registration attempts: "
PACKAGE_REASONS = "SkyWalker cumulative unsupported package registration attempts: "
INVENTORY = "SKYWALKER_RETAINED_GRAPH "
FIELDS = set("serializations deserializations publications evictions residentHandles registeredHandles "
    "unsupportedValues failures encodedResidentBytes peakBufferBytes synchronousColdReads "
    "encodedResidentTargetBytes encodedResidentPressureDebtBytes peakEncodedResidentBytes "
    "leasedEncodedResidentBytes handoffProtectedEncodedResidentBytes unpublishedEncodedResidentBytes "
    "pendingSerializationHandles unmeasuredResidentHandles pressureSweeps pressureCandidatesExamined "
    "pressureEvictions pressureSchedulingFailures queuedEvictionCandidates pendingCleanupKeys "
    "cleanupTasks cleanupRemovals cleanupDroppedKeys cleanupFailures cleanupSchedulingFailures".split())
PREVIOUS_CGO_REASONS = {"nonordinary derived artifact": 1, "rich data or discovered modules": 2,
                        "nonlocal or nonregular output metadata": 4}


def integer(value, name, minimum=0):
    if type(value) is not int or value < minimum:
        raise ValueError("invalid integer field: " + name)
    return value


def unique_pairs(items):
    result = {}
    for key, value in items:
        if key in result:
            raise ValueError("duplicate field: " + key)
        result[key] = value
    return result


def payloads(console, prefix):
    clean = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", console)
    return [line.split(prefix, 1)[1].strip() for line in clean.splitlines() if prefix in line]


def record(text, package=False):
    if not text.startswith("Snapshot[") or not text.endswith("]"):
        raise ValueError("malformed paging snapshot")
    pairs = []
    for part in text[9:-1].split(", "):
        match = re.fullmatch(r"([A-Za-z]+)=([0-9]+)", part)
        if not match:
            raise ValueError("malformed paging metric")
        pairs.append((match[1], int(match[2])))
    result = unique_pairs(pairs)
    expected = FIELDS | ({"labelTransferFailures"} if package else set())
    if set(result) != expected:
        raise ValueError("missing or unexpected paging metric")
    for key, value in result.items():
        if (key == "failures" or key.endswith("Failures")) and value:
            raise ValueError("paging failure or label identity refusal: " + key)
    if result["encodedResidentTargetBytes"] != 0:
        raise ValueError("zero encoded-resident target not active")
    # Async snapshots need not have zero residency/debt/pending work at BuildTool finish.
    return result


def reasons(text):
    if not text.startswith("{") or not text.endswith("}"):
        raise ValueError("malformed unsupported-reasons map")
    if text == "{}":
        return {}
    values = []
    for part in text[1:-1].split(", "):
        key, separator, count = part.rpartition("=")
        if not separator or not key or not count.isdigit() or int(count) < 1:
            raise ValueError("malformed unsupported-reason count")
        values.append((key, int(count)))
    return unique_pairs(values)


def pager(console, package=False):
    rows = payloads(console, PACKAGE if package else ACTION)
    if len(rows) != 1:
        raise ValueError("expected exactly one " + ("package" if package else "action") + " snapshot")
    snapshot = record(rows[0], package)
    maps = payloads(console, PACKAGE_REASONS if package else ACTION_REASONS)
    if len(maps) > 1 or (snapshot["unsupportedValues"] and len(maps) != 1):
        raise ValueError("missing or repeated unsupported reasons")
    unsupported = reasons(maps[0]) if maps else {}
    if sum(unsupported.values()) != snapshot["unsupportedValues"]:
        raise ValueError("unsupported reasons do not account for registration attempts")
    return {"snapshot": snapshot, "unsupported_registration_attempts": unsupported,
            "resident_zero_required": False, "snapshot_is_async": True,
            "attempts_are_unique_graph_nodes": False}


def inventory(text):
    value = json.loads(text, object_pairs_hook=unique_pairs,
                       parse_constant=lambda name: (_ for _ in ()).throw(ValueError(name)))
    if (not isinstance(value, dict) or type(value.get("schemaVersion")) is not int
            or value.get("schemaVersion") != 1 or value.get("status") != "COLLECTED"
            or value.get("scanComplete") is not True or value.get("scope") != "retained_native_graph"):
        raise ValueError("missing, partial, skipped or unsupported graph inventory")
    for key in ("requestClosure", "semanticIdentityCoverage", "distinctPageCount", "decodedHeapMeasurement"):
        if value.get(key) is not False:
            raise ValueError("inventory overclaims scope: " + key)
    for key in ("bucketLimit", "metadataCharacterLimit", "graphSizeBefore", "graphSizeAfter",
                "nodesVisited", "overflowNodes", "oversizedMetadataNodes",
                "stateChangedDuringSampleNodes", "scanNanos"):
        integer(value.get(key), key)
    if not 1 <= value["bucketLimit"] <= 4096 or not 1 <= value["metadataCharacterLimit"] <= 256:
        raise ValueError("inventory limits differ from bounded native contract")
    if not value["graphSizeBefore"] == value["graphSizeAfter"] == value["nodesVisited"] > 0:
        raise ValueError("quiescent graph size and visited node count differ")
    if value["stateChangedDuringSampleNodes"]:
        raise ValueError("native node lifecycle changed during diagnostic scan")
    buckets = value.get("buckets")
    if not isinstance(buckets, list) or len(buckets) > value["bucketLimit"]:
        raise ValueError("invalid bucket array")
    seen, totals, by_function, by_type, by_state = set(), 0, collections.Counter(), collections.Counter(), collections.Counter()
    reference_nodes = 0
    for bucket in buckets:
        fields = ("function", "lifecycle", "valueClass", "valueRole", "metadata", "reference", "residency")
        if set(bucket) != set(fields) | {"nodes"} or type(bucket["reference"]) is not bool:
            raise ValueError("malformed inventory bucket")
        for key in fields:
            if key != "reference" and (not isinstance(bucket[key], str) or not bucket[key]
                    or len(bucket[key].encode("utf-16-le", "surrogatepass")) // 2
                    > value["metadataCharacterLimit"]):
                raise ValueError("invalid bounded bucket label")
        if bucket["reference"]:
            if bucket["residency"] not in ("UNKNOWN", "RESIDENT", "NONRESIDENT", "UNAVAILABLE"):
                raise ValueError("invalid reference residency")
        elif bucket["residency"] != "NOT_REFERENCE":
            raise ValueError("nonreference bucket claims residency")
        identity = tuple(bucket[key] for key in fields)
        if identity in seen:
            raise ValueError("duplicate inventory bucket")
        seen.add(identity)
        count = integer(bucket["nodes"], "bucket nodes", 1)
        totals += count
        by_function[bucket["function"]] += count
        by_type[bucket["valueClass"]] += count
        by_state[bucket["lifecycle"]] += count
        reference_nodes += count if bucket["reference"] else 0
    if totals + value["overflowNodes"] != value["nodesVisited"]:
        raise ValueError("inventory bucket sum plus overflow differs from visited nodes")
    if value["oversizedMetadataNodes"] > value["nodesVisited"]:
        raise ValueError("oversized-metadata count exceeds visited nodes")
    return {"raw": value, "retained_nodes": value["nodesVisited"], "classified_nodes": totals,
            "unclassified_overflow_nodes": value["overflowNodes"],
            "complete_type_breakdown": value["overflowNodes"] == value["oversizedMetadataNodes"] == 0,
            "nodes_by_function": dict(sorted(by_function.items())),
            "nodes_by_raw_value_class": dict(sorted(by_type.items())),
            "nodes_by_lifecycle": dict(sorted(by_state.items())),
            "reference_bearing_nodes": reference_nodes,
            "reference_nodes_are_distinct_pages": False, "semantic_identity_coverage": False}


def inspect(path, require_package, require_complete_types=False):
    result = {"status": "DIAGNOSTIC_FAIL", "performance_claim": False, "qualification": "M3_HOLD"}
    try:
        console = Path(path).read_text(encoding="utf-8")
        result["action"] = pager(console)
        if require_package:
            result["package"] = pager(console, True)
        elif payloads(console, PACKAGE) or payloads(console, PACKAGE_REASONS):
            raise ValueError("undeclared package pager was active")
        rows = payloads(console, INVENTORY)
        if len(rows) != 1:
            raise ValueError("expected exactly one retained graph inventory")
        result["inventory"] = inventory(rows[0])
        if require_complete_types and not result["inventory"]["complete_type_breakdown"]:
            raise ValueError("bounded overflow or oversized names prevent exact type breakdown")
        result["status"] = "DIAGNOSTIC_PASS"
    except (ValueError, KeyError, TypeError, OSError) as error:
        result["error"] = str(error)
    return result
