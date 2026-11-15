"""Acceptance equivalence and bounded-read fixtures; never execute native binaries."""
import copy
import itertools
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import benchmark
import m3_wide_three as original
import m3_wide_three_stream as streaming


class StreamingWideTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.binaries, self.rows = {}, []
        for label in original.TARGETS:
            name = label.rsplit(":", 1)[1]
            path = self.root / "base/execroot/_main/bazel-out/bin" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"fixture " + name.encode())
            self.binaries[label] = path
            output = path.relative_to(self.root / "base/execroot/_main").as_posix()
            self.rows.append({"mnemonic": "GoLink", "targetLabel": label, "runner": "local", "listedOutputs": [output],
                "actualOutputs": [{"path": output, "digest": {"hashFunctionName": "SHA-256", "hash": benchmark.sha(path),
                    "sizeBytes": str(path.stat().st_size)}}]})
        self.rows.append({"mnemonic": "GoCompilePkg", "runner": "local"})

    def save(self, rows=None, tail=""):
        path = self.root / "execution.json"
        path.write_text("\n".join(json.dumps(row, indent=2) for row in (self.rows if rows is None else rows)) + tail)
        return path

    def test_every_small_ordering_returns_exact_original_evidence(self):
        for rows in itertools.permutations(self.rows):
            self.save(rows)
            self.assertEqual(original.producer_evidence(self.root, self.binaries),
                streaming.producer_evidence(self.root, self.binaries))

    def test_chunk_boundaries_preserve_decoder_values(self):
        path = self.save()
        for size in (1, 2, 7, 31, 1024):
            self.assertEqual(list(streaming.records(path, size)), self.rows)

    def test_adversarial_producers_and_digest_failures_rejected_by_both(self):
        variants = [self.rows[1:], self.rows + [self.rows[0]], self.rows[:-1], self.rows + [{"exitCode": 2}], self.rows + [[]]]
        for key, value in (("targetLabel", "//wrong:label"), ("mnemonic", "Other"), ("cacheHit", True),
                           ("cacheHit", 0), ("runner", "disk cache hit"), ("runner", ""), ("runner", 2),
                           ("status", "FAILED"), ("exitCode", 3)):
            rows = copy.deepcopy(self.rows)
            rows[0][key] = value
            variants.append(rows)
        for mode in ("missing", "duplicate", "hash", "size", "algorithm", "compile_cached"):
            rows = copy.deepcopy(self.rows)
            outputs = rows[0]["actualOutputs"]
            if mode == "missing":
                outputs.clear()
            elif mode == "duplicate":
                outputs *= 2
            elif mode == "compile_cached":
                rows[-1]["cacheHit"] = True
            else:
                key, value = {"hash": ("hash", "a" * 64), "size": ("sizeBytes", "999"),
                              "algorithm": ("hashFunctionName", "MD5")}[mode]
                outputs[0]["digest"][key] = value
            variants.append(rows)
        for rows in variants:
            self.save(rows)
            for oracle in (original, streaming):
                with self.subTest(oracle=oracle.__name__, rows=rows):
                    with self.assertRaises((ValueError, TypeError, AttributeError)):
                        oracle.producer_evidence(self.root, self.binaries)

    def test_malformed_tail_cannot_be_hidden_after_good_producers(self):
        for tail in ('\n{"unfinished":', '\ngarbage'):
            self.save(tail=tail)
            for oracle in (original, streaming):
                with self.assertRaises(ValueError):
                    oracle.producer_evidence(self.root, self.binaries)

    def test_whole_log_read_forbidden_and_all_extra_records_counted(self):
        path = self.save()
        with path.open("a") as stream:
            for _ in range(10000):
                stream.write('\n{"runner":"local","arguments":["' + "x" * 1000 + '"]}')
        expected = original.producer_evidence(self.root, self.binaries)
        with mock.patch.object(Path, "read_text", side_effect=AssertionError("whole-file read forbidden")):
            actual = streaming.producer_evidence(self.root, self.binaries)
        self.assertEqual(actual, expected)
        self.assertEqual(actual["logged_spawns"], 10004)


if __name__ == "__main__":
    unittest.main()
