"""Protocol/fault fixtures only. Synthetic timestamps do not qualify native performance."""

from dataclasses import replace
from pathlib import Path
import struct
import tempfile
import unittest

import native_timing_v4 as n


INVOCATION = "e33a3016-19dd-4c58-9d32-49416e15326f"
IDS = ["%03d" % index for index in range(4)]


def identity(number=0):
    return n.Identity(1, ("", "", "action_%03d" % number), "a" * 64, (), True, 0, True)


def event(kind, key, at, related=None, spawn=-1, thread=1):
    return n.Event(kind, at, thread, spawn, "linux-sandbox" if spawn >= 0 else "", key, related)


def lifecycle(key, start=10, spawn=0, thread=1, output=None, selected=None, cache="ACTION_CACHE_MISS"):
    output = key if output is None else output
    selected = key if selected is None else selected
    events = [event("DEPENDENCY_DEMAND", key, start, thread=thread),
              event("COMPUTE_ATTEMPT", key, start + 1, thread=thread),
              event("ACTION_BINDING", key, start + 2, output, thread=thread),
              event(cache, key, start + 3, thread=thread)]
    if cache == "ACTION_CACHE_MISS":
        events.append(event("EXECUTION_OWNER_SELECTION", key, start + 4, selected, thread=thread))
        if spawn is not None:
            events += [event(kind, output, start + index + 5, spawn=spawn, thread=thread)
                       for index, kind in enumerate(("SPAWN_STRATEGY_ENTER", "RUNNER_DISPATCH",
                           "SANDBOX_HELPER_LAUNCH_BEGIN", "SANDBOX_HELPER_LAUNCH_RETURN"))]
    return events


def fixture_events():
    result = []
    for index in range(4):
        result += lifecycle(identity(index), start=index * 20 + 10, spawn=index, thread=index + 1)
    status = n.Identity(2, index=0, shareable=False)
    result += lifecycle(status, start=100, spawn=None, thread=5)
    return result


def text(value):
    encoded = value.encode("utf-8")
    return struct.pack(">i", len(encoded)) + encoded


def encode_identity(key):
    data = bytes((key.kind,))
    if key.kind == 1:
        data += b"".join(text(value) for value in key.label)
        data += bytes((key.configuration is not None,))
        if key.configuration is not None:
            data += text(key.configuration)
        data += bytes((bool(key.platform),))
        if key.platform:
            data += b"".join(text(value) for value in key.platform)
        data += bytes((key.transition,))
    return data + struct.pack(">iB", key.index, key.shareable)


def encode(events=None, complete=True, invocation=INVOCATION, count=None, end=1000):
    events = fixture_events() if events is None else events
    data = struct.pack(">Ii", n.MAGIC, n.VERSION)
    for header in (invocation, n.CLOCK):
        data += struct.pack(">H", len(header)) + header.encode("ascii")
    data += struct.pack(">q", 1)
    for record in events:
        frame = struct.pack(">Bqqi", n.EVENTS.index(record.kind), record.nanos,
                            record.thread, record.spawn) + text(record.runner)
        frame += encode_identity(record.identity) + bytes((record.related is not None,))
        if record.related is not None:
            frame += encode_identity(record.related)
        data += struct.pack(">i", len(frame)) + frame
    return data + struct.pack(">iBqq", -1, complete, len(events) if count is None else count, end)


def payloads():
    return [{"identity": identity, "started_monotonic_ns": 10**16 + index * 100,
             "finished_monotonic_ns": 10**16 + index * 100 + 50,
             "children": [{"cpu_ns": 100000000}] * 3}
            for index, identity in enumerate(IDS)]


class NativeTimingTests(unittest.TestCase):
    def oracle(self, events=None):
        return n.fixture_oracle(n.parse(encode(events), INVOCATION), IDS)

    def test_cold_fixture_has_all_four_exact_pipelines_and_nonspawn_status(self):
        value = n.attach_payloads(self.oracle(), payloads())
        self.assertEqual(value["covered_actions"], 4)
        self.assertEqual(value["auxiliary_nonspawn_actions"], 1)
        self.assertEqual(value["physical_spawns"], 4)
        self.assertFalse(value["all_native_endpoints_qualified"])
        self.assertEqual(value["cross_clock_alignment"], "UNQUALIFIED")
        for action in value["actions"]:
            self.assertEqual(action["demand_to_cache_decision_ns"], 3)
            self.assertIsNone(action["native_to_payload_latency_ns"])
        for payload in value["payloads"]:
            self.assertIsNone(payload["native_to_payload_latency_ns"])
            self.assertEqual(payload["native_identity"]["label"][2],
                             "action_" + payload["fixture_identity"])

    def test_queue_order_does_not_replace_timestamp_order(self):
        events = fixture_events()
        self.assertEqual(self.oracle(list(reversed(events))), self.oracle(events))

    def test_repeated_demands_and_unbound_initial_restart_are_not_deduplicated(self):
        events = fixture_events()
        events += [event("DEPENDENCY_DEMAND", identity(0), 3),
                   event("COMPUTE_ATTEMPT", identity(0), 4),
                   event("DEPENDENCY_DEMAND", identity(0), 5)]
        value = self.oracle(events)["actions"][0]
        self.assertEqual(value["request_count"], 3)
        self.assertEqual(value["compute_attempts"], 2)
        self.assertEqual(value["restarted_compute_attempts"], 1)
        self.assertEqual(value["first_demand_ns"], 3)

    def test_missing_every_mandatory_endpoint_holds(self):
        for kind in ("DEPENDENCY_DEMAND", "COMPUTE_ATTEMPT", "ACTION_BINDING",
                     "ACTION_CACHE_MISS", "EXECUTION_OWNER_SELECTION", "SPAWN_STRATEGY_ENTER",
                     "RUNNER_DISPATCH", "SANDBOX_HELPER_LAUNCH_BEGIN", "SANDBOX_HELPER_LAUNCH_RETURN"):
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                self.oracle([item for item in fixture_events()
                             if not (item.identity == identity(0) and item.kind == kind)])

    def test_remote_analysis_early_return_and_unfinished_final_restart_fail(self):
        events = [event("DEPENDENCY_DEMAND", identity(0), 2), event("COMPUTE_ATTEMPT", identity(0), 3)]
        with self.assertRaisesRegex(ValueError, "Missing action binding"):
            n.analyze_lifecycles(n.parse(encode(events), INVOCATION))
        with self.assertRaisesRegex(ValueError, "Final compute"):
            self.oracle(fixture_events() + [event("COMPUTE_ATTEMPT", identity(0), 120)])

    def test_demand_without_compute_and_cache_hit_are_distinct_not_fabricated_execution(self):
        requests = [event("ROOT_DEMAND", identity(0), 2)]
        value = n.analyze_lifecycles(n.parse(encode(requests), INVOCATION))[0]
        self.assertEqual(value["outcome"], "demand_without_compute")
        self.assertIsNone(value["cache_decision"])
        self.assertEqual(value["spawns"], [])
        hit = n.analyze_lifecycles(n.parse(encode(lifecycle(identity(0), cache="ACTION_CACHE_HIT")),
                                         INVOCATION))[0]
        self.assertEqual(hit["outcome"], "accepted_cache_hit")
        self.assertEqual(hit["spawns"], [])
        for changed in (requests, lifecycle(identity(0), cache="ACTION_CACHE_HIT")):
            with self.assertRaises(ValueError):
                self.oracle(changed)

    def test_explicit_alias_selection_is_not_inferred_from_output_binding(self):
        winner, alias = identity(0), identity(1)
        events = lifecycle(winner, start=10)
        events += [event("DEPENDENCY_DEMAND", alias, 30, thread=2),
                   event("COMPUTE_ATTEMPT", alias, 31, thread=2),
                   event("ACTION_BINDING", alias, 32, alias, thread=2),
                   event("EXECUTION_OWNER_SELECTION", alias, 33, winner, thread=2)]
        values = n.analyze_lifecycles(n.parse(encode(events), INVOCATION))
        self.assertEqual(values[1]["outcome"], "shared_selection")
        self.assertEqual(values[1]["selected_owner"], values[0]["identity"])
        self.assertNotEqual(values[1]["output_owner"], values[1]["selected_owner"])
        with self.assertRaisesRegex(ValueError, "Missing accepted cache"):
            n.analyze_lifecycles(n.parse(encode(events[:-1]), INVOCATION))

    def test_aliased_cache_decisions_must_keep_exact_requested_identity(self):
        output = replace(identity(0), label=("", "p", "output-owner"))
        one = lifecycle(identity(0), start=10, output=output, cache="ACTION_CACHE_HIT")
        two = lifecycle(identity(1), start=30, output=output, cache="ACTION_CACHE_HIT", thread=2)
        values = n.analyze_lifecycles(n.parse(encode(one + two), INVOCATION))
        self.assertEqual(len(values), 2)
        self.assertNotEqual(values[0]["identity"], values[1]["identity"])
        self.assertEqual(values[0]["output_owner"], values[1]["output_owner"])
        conflated = [replace(item, identity=output) if item.kind == "ACTION_CACHE_HIT" else item
                     for item in one + two]
        with self.assertRaises(ValueError):
            n.analyze_lifecycles(n.parse(encode(conflated), INVOCATION))

    def test_spawn_uses_exact_self_selected_request_even_when_output_owner_differs(self):
        requested = identity(0)
        output = replace(requested, label=("", "p", "diagnostic-output-owner"))
        values = n.analyze_lifecycles(n.parse(encode(lifecycle(requested, output=output)), INVOCATION))
        self.assertEqual(len(values), 1)
        self.assertEqual(values[0]["identity"]["label"], requested.label)
        self.assertEqual(values[0]["spawns"][0]["output_owner"]["label"], output.label)

    def test_distinct_configurations_same_label_are_not_collapsed(self):
        extra = replace(identity(0), configuration="b" * 64)
        with self.assertRaisesRegex(ValueError, "ambiguous configured"):
            self.oracle(fixture_events() + lifecycle(extra, start=140, spawn=9, thread=9))

    def test_unknown_auxiliary_filewrite_requires_new_cohort_not_silent_fallback(self):
        extra = replace(identity(0), index=1)
        with self.assertRaisesRegex(ValueError, "Unexpected/ambiguous"):
            self.oracle(fixture_events() + lifecycle(extra, start=140, spawn=None, thread=9))

    def test_overflow_footer_truncation_count_and_trailing_bytes_fail(self):
        data = encode()
        for malformed in (encode(complete=False), encode(count=0), data[:-1], data[:-21],
                          data[:10], data + b"trailing"):
            with self.subTest(size=len(malformed)), self.assertRaises(ValueError):
                n.parse(malformed, INVOCATION)

    def test_unknown_event_runner_relation_and_outside_cut_fail(self):
        original = fixture_events()
        mutations = [replace(original[0], nanos=0), replace(original[0], thread=0),
                     replace(original[0], related=identity(0)),
                     replace(original[5], runner="worker")]
        for changed in mutations:
            with self.subTest(event=changed), self.assertRaises(ValueError):
                n.parse(encode([changed]), INVOCATION)
        with self.assertRaisesRegex(ValueError, "different invocation"):
            n.parse(encode(), "e33a3016-19dd-4c58-9d32-49416e153260")

    def test_noncanonical_boolean_unknown_owner_and_oversized_frame_fail_before_allocation(self):
        data = bytearray(encode([]))
        data[-17] = 2  # Footer boolean.
        with self.assertRaisesRegex(ValueError, "boolean"):
            n.parse(bytes(data), INVOCATION)
        with self.assertRaisesRegex(ValueError, "owner tag"):
            n.parse(encode([event("ROOT_DEMAND", n.Identity(3), 2)]), INVOCATION)
        header = encode([])[:-21]
        with self.assertRaisesRegex(ValueError, "frame length"):
            n.parse(header + struct.pack(">i", 2**31 - 1), INVOCATION)

    def test_published_path_requires_success_final_file_and_no_partial(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            partial = root / (n.FINAL_NAME + ".partial." + INVOCATION)
            partial.write_bytes(encode())
            with self.assertRaises(FileNotFoundError):
                n.validate_published(root, INVOCATION, IDS, 0)
            final = root / n.FINAL_NAME
            final.write_bytes(encode())
            with self.assertRaisesRegex(ValueError, "partial"):
                n.validate_published(root, INVOCATION, IDS, 0)
            partial.unlink()
            with self.assertRaisesRegex(ValueError, "did not succeed"):
                n.validate_published(root, INVOCATION, IDS, 1)
            proof = n.validate_published(root, INVOCATION, IDS, 0)
            self.assertTrue(proof["final_published"])
            self.assertEqual(len(proof["sha256"]), 64)

    def test_missing_payload_start_and_action_conflation_fail(self):
        for change in (lambda values: values[0].pop("started_monotonic_ns"),
                       lambda values: values[0].update(identity="001"),
                       lambda values: values[0]["children"].pop()):
            values = payloads()
            change(values)
            with self.assertRaises(ValueError):
                n.attach_payloads(self.oracle(), values)

    def test_fixture_event_expansion_fails_before_unbounded_relationship_work(self):
        events = fixture_events() + [event("DEPENDENCY_DEMAND", identity(0), 2)] * 513
        with self.assertRaisesRegex(ValueError, "per-identity event cap"):
            self.oracle(events)


if __name__ == "__main__":
    unittest.main()
