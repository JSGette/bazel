"""Finite protocol/fault proof; synthetic clocks are never native performance evidence."""

from dataclasses import replace
from pathlib import Path
import struct
import tempfile
import unittest

import native_timing_v4 as old
import native_timing_v5 as n
from test_native_timing_v4 import IDS, INVOCATION, encode_identity, event, identity, lifecycle, text


def complete(events, key, accepted=21, committed=28, thread=1):
    return events + [event(n.ACCEPTED, key, accepted, thread=thread),
                     event(n.COMMITTED, key, committed, thread=thread + 10)]


def fixture_events():
    result = []
    for index in range(4):
        start = index * 30 + 10
        result += complete(lifecycle(identity(index), start=start, spawn=index, thread=index + 1),
                           identity(index), start + 10, start + 20, thread=index + 1)
    return result


def encode(events=None, complete=True, version=n.VERSION):
    events = fixture_events() if events is None else events
    data = struct.pack(">Ii", n.MAGIC, version)
    for header in (INVOCATION, n.CLOCK):
        data += struct.pack(">H", len(header)) + header.encode("ascii")
    data += struct.pack(">q", 1)
    for record in events:
        frame = struct.pack(">Bqqi", n.EVENTS.index(record.kind), record.nanos,
                            record.thread, record.spawn) + text(record.runner)
        frame += encode_identity(record.identity) + bytes((record.related is not None,))
        if record.related is not None:
            frame += encode_identity(record.related)
        data += struct.pack(">i", len(frame)) + frame
    return data + struct.pack(">iBqq", -1, complete, len(events), 1000)


class NativeCompletionTimingTests(unittest.TestCase):
    def read(self, events):
        return n.parse(encode(events), INVOCATION)

    def test_all_registered_actions_require_both_endpoints(self):
        proof = n.fixture_oracle(self.read(fixture_events()), IDS)
        self.assertEqual(proof["covered_actions"], 4)
        self.assertEqual(proof["physical_spawns"], 4)
        self.assertFalse(proof["all_native_endpoints_qualified"])
        self.assertFalse(proof["performance_claim"])
        for action in proof["actions"]:
            self.assertEqual(action["acceptance_to_graph_callback_ns"], 10)
            self.assertIsNone(action["durable_publication_ns"])
        with self.assertRaisesRegex(ValueError, "Missing required"):
            n.fixture_oracle(self.read(fixture_events()[:-11]), IDS)

    def test_alias_node_commit_is_not_another_physical_producer(self):
        winner, alias = identity(0), identity(1)
        records = complete(lifecycle(winner), winner)
        records += [event("DEPENDENCY_DEMAND", alias, 30, thread=2),
                    event("COMPUTE_ATTEMPT", alias, 31, thread=2),
                    event("ACTION_BINDING", alias, 32, alias, thread=2),
                    event("EXECUTION_OWNER_SELECTION", alias, 33, winner, thread=2),
                    event(n.ACCEPTED, alias, 34, thread=2),
                    event(n.COMMITTED, alias, 40, thread=12)]
        actions = n.assess(self.read(records))["actions"]
        self.assertEqual([a["outcome"] for a in actions], ["local_sandbox_dispatch", "shared_selection"])
        self.assertEqual(sum(len(a["spawns"]) for a in actions), 1)
        self.assertEqual(actions[1]["selected_owner"], actions[0]["identity"])
        self.assertEqual(sum(a["graph_value_committed_ns"] is not None for a in actions), 2)

    def test_cache_hit_commits_without_execution_selection(self):
        key = identity()
        records = complete(lifecycle(key, spawn=None, cache="ACTION_CACHE_HIT"), key)
        action = n.assess(self.read(records))["actions"][0]
        self.assertEqual(action["outcome"], "accepted_cache_hit")
        self.assertIsNone(action["selected_owner"])
        self.assertEqual(action["spawns"], [])
        self.assertEqual(action["acceptance_to_graph_callback_ns"], 7)

    def test_failed_or_cancelled_publication_cannot_qualify_success(self):
        key = identity()
        records = lifecycle(key) + [event(n.ACCEPTED, key, 21)]
        trace = self.read(records)
        with self.assertRaisesRegex(ValueError, "lacks accepted result/graph commit"):
            n.assess(trace)
        diagnostic = n.assess(trace, require_committed=False)
        self.assertEqual(diagnostic["status"], "DIAGNOSTIC_ONLY")
        self.assertIsNone(diagnostic["actions"][0]["graph_value_committed_ns"])

    def test_reversed_duplicate_missing_and_cross_identity_endpoints_fail(self):
        key = identity()
        base = complete(lifecycle(key), key)
        mutations = [base[:-2] + [replace(base[-2], nanos=29), base[-1]],
                     base + [base[-1]], base + [base[-2]],
                     base[:-2] + [base[-1]],
                     base[:-1] + [replace(base[-1], identity=identity(2))],
                     base[:-2] + [replace(base[-2], thread=99), base[-1]]]
        for records in mutations:
            with self.subTest(records=records), self.assertRaises(ValueError):
                n.assess(self.read(records))

    def test_rewind_generation_and_empty_evidence_are_rejected(self):
        key = identity()
        records = complete(lifecycle(key), key) + lifecycle(key, start=50, spawn=1)
        with self.assertRaises(ValueError):
            n.assess(self.read(records))
        with self.assertRaisesRegex(ValueError, "No computed lifecycle"):
            n.assess(self.read([]))

    def test_orphan_and_premature_completion_cannot_hide_behind_valid_lifecycle(self):
        key, orphan = identity(), identity(2)
        base = complete(lifecycle(key), key)
        with self.assertRaisesRegex(ValueError, "exact requested-node computation"):
            n.assess(self.read(base + [event(n.ACCEPTED, orphan, 30),
                                      event(n.COMMITTED, orphan, 40)]))
        for accepted in (11, 15):
            with self.subTest(accepted=accepted), self.assertRaisesRegex(ValueError, "before"):
                n.assess(self.read(complete(lifecycle(key), key, accepted=accepted)))

    def test_completion_correlates_requested_owner_when_output_identity_differs(self):
        requested, output = identity(), identity(1)
        records = complete(lifecycle(requested, output=output), requested)
        report = n.assess(self.read(records))["actions"]
        self.assertEqual(len(report), 1)
        self.assertEqual(report[0]["identity"]["label"], requested.label)
        self.assertEqual(report[0]["spawns"][0]["output_owner"]["label"], output.label)
        self.assertEqual(report[0]["graph_value_committed_ns"], 28)

    def test_incomplete_footer_caps_and_old_protocol_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "footer"):
            n.parse(encode(complete=False), INVOCATION)
        with self.assertRaisesRegex(ValueError, "format"):
            n.parse(encode(version=1), INVOCATION)
        with self.assertRaisesRegex(ValueError, "format"):
            old.parse(encode(), INVOCATION)
        with self.assertRaisesRegex(ValueError, "record cap"):
            n.parse(encode([event("ROOT_DEMAND", identity(), 10)] * (n.MAX_RECORDS + 1)), INVOCATION)
        header = encode([])[:-21]
        with self.assertRaisesRegex(ValueError, "frame length"):
            n.parse(header + struct.pack(">i", n.MAX_FRAME + 1), INVOCATION)

    def test_completion_events_cannot_smuggle_spawn_or_relation_fields(self):
        key = identity()
        for bad in (event(n.ACCEPTED, key, 21, spawn=1),
                    event(n.COMMITTED, key, 28, related=key)):
            with self.subTest(event=bad), self.assertRaises(ValueError):
                self.read([bad])

    def test_only_successful_published_final_file_qualifies(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / n.FINAL_NAME
            path.write_bytes(encode())
            proof = n.validate_published(root, INVOCATION, IDS, 0)
            self.assertTrue(proof["final_published"])
            self.assertEqual(len(proof["trace_sha256"]), 64)
            with self.assertRaisesRegex(ValueError, "did not succeed"):
                n.validate_published(root, INVOCATION, IDS, 1)
            partial = root / (n.FINAL_NAME + ".partial." + INVOCATION)
            partial.write_bytes(b"unretired")
            with self.assertRaisesRegex(ValueError, "partial"):
                n.validate_published(root, INVOCATION, IDS, 0)


if __name__ == "__main__":
    unittest.main()
