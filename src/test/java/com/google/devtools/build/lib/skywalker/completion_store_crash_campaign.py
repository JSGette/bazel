"""Crash the actual Java store; verify recovery with independent Python SQLite/SHA256.

Scope: process death, not power loss, torn media, native graph eviction, or exactly-once execution.
The classpath must contain SqliteCompletionStoreTest and its runtime dependencies.
"""
import argparse
from collections import Counter
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import random
import re
import shutil
import sqlite3
import struct
import subprocess
import time


def digest(data, children=()):
    children = sorted(set(children))
    return hashlib.sha256(b"SkyWalkerChunkV1" + struct.pack(">ii", len(data), len(children))
                          + b"".join(bytes.fromhex(child) for child in children) + data).hexdigest()


def verify(database, published, size):
    with closing(sqlite3.connect(database)) as db:
        assert not db.execute("PRAGMA foreign_key_check").fetchall(), "dangling references"
        chunks = dict(db.execute("SELECT digest,data FROM chunks"))
        edges = {}
        for parent, child in db.execute("SELECT parent,child FROM edges ORDER BY child"):
            edges.setdefault(parent, []).append(child)
        for key, data in chunks.items():
            assert digest(data, edges.get(key, ())) == key, "checksum mismatch"
        roots = {key: (snapshot, codec, value, cert) for key, snapshot, codec, value, cert
                 in db.execute("SELECT * FROM completed")}
        assert set(roots) == ({"prior-preserved", "target://:real"} if published else {"prior-preserved"})
        prior = roots["prior-preserved"]
        assert prior[:2] == ("snapshot-1", "test-v1")
        assert chunks[prior[2]] == b"prior-value" and chunks[prior[3]] == b"prior-evidence"
        assert edges[prior[3]] == [prior[2]]
        if published:
            result = roots["target://:real"]
            assert result[:2] == ("snapshot-1", "test-v1")
            assert chunks[result[2]] == b"crash-value" + b"x" * (size - len(b"crash-value"))
            assert chunks[result[3]] == b"crash-evidence" and edges[result[3]] == [result[2]]
        assert len(chunks) == (4 if published else 2), "partially published group"


def run_child(args, database, point, size, log):
    command = [args.java, "-Xmx64m", "-XX:-UsePerfData", "--enable-native-access=ALL-UNNAMED",
               "-Djava.io.tmpdir=" + str(args.jvm_tmp),
               "-Dorg.sqlite.lib.path=" + str(args.native_library.parent),
               "-Dorg.sqlite.lib.name=" + args.native_library.name, "-cp", args.classpath,
               "com.google.devtools.build.lib.skywalker.SqliteCompletionStoreTest",
               str(database), point, str(size)]
    with log.open("w") as output:
        env = dict(os.environ, TMPDIR=str(args.jvm_tmp), TMP=str(args.jvm_tmp), TEMP=str(args.jvm_tmp))
        result = subprocess.run(command, stdout=output, stderr=subprocess.STDOUT, timeout=30, env=env, cwd=args.output)
    assert result.returncode == 73, f"unexpected child exit {result.returncode}: {log}"
    match = re.search(r"SKYWALKER_CRASH_CUTPOINT (\w+) wal_bytes=(\d+)", log.read_text())
    assert match and match[1] == point, f"missing actual crash cutpoint: {log}"
    return int(match[2])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--native-library", type=Path, required=True,
                        help="Verified Linux x86_64 SQLite3.54.1.0 native library extracted from pinned JDBC jar")
    parser.add_argument("--trials", type=int, default=1000)
    parser.add_argument("--seed", type=lambda value: int(value, 0), default=0x5A17C0DE)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    args.native_library = args.native_library.resolve()
    native_sha256 = hashlib.sha256(args.native_library.read_bytes()).hexdigest()
    assert native_sha256 == "9149f234a03da04caba72ce534dfa0f0e5b999ae8d03d630034be65f24c7b44c"
    args.jvm_tmp = args.output.resolve() / "jvm-tmp"
    args.jvm_tmp.mkdir()
    (args.output / "crash-campaign.started").open("x").close()
    started = time.monotonic()
    template = args.output / "template.db"
    run_child(args, template, "BEFORE_COMMIT", 262144, args.output / "template.log")
    with closing(sqlite3.connect(template)) as db:
        assert not db.execute("SELECT * FROM completed").fetchall()
        assert not db.execute("SELECT * FROM chunks").fetchall()
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA synchronous=FULL")
        value, certificate = digest(b"prior-value"), digest(b"prior-evidence", [digest(b"prior-value")])
        db.executemany("INSERT INTO chunks VALUES (?,?)", [(value, b"prior-value"), (certificate, b"prior-evidence")])
        db.execute("INSERT INTO edges VALUES (?,?)", (certificate, value))
        db.execute("INSERT INTO completed VALUES (?,?,?,?,?)", ("prior-preserved", "snapshot-1", "test-v1", value, certificate))
        db.commit()
        db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchall()
    cuts = ["AFTER_CHUNKS", "BEFORE_COMMIT", "AFTER_COMMIT"]
    schedule = [cuts[index % 3] for index in range(args.trials)]
    random.Random(args.seed).shuffle(schedule)
    counts, spill_counts = Counter(), Counter()
    for index, point in enumerate(schedule):
        database = args.output / f"trial-{index:04d}.db"
        shutil.copyfile(template, database)
        # More than the fixture's 128 KiB SQLite cache: exercise uncommitted WAL spill.
        size = 262144 + (index % 4) * 4096
        wal_bytes = run_child(args, database, point, size, args.output / f"trial-{index:04d}.log")
        verify(database, point == "AFTER_COMMIT", size)
        counts[point] += 1
        if wal_bytes > 128 * 1024:
            spill_counts[point] += 1
        if (index + 1) % 100 == 0:
            print(f"verified {index + 1}/{args.trials} process crashes", flush=True)
    assert all(counts[point] > 0 for point in cuts)
    assert spill_counts["AFTER_CHUNKS"] == counts["AFTER_CHUNKS"], "no precommit WAL frames exercised"
    report = {"scope": "reference_store_process_crash_atomicity", "seed": args.seed,
              "trials": args.trials, "setup_processes": 1, "cutpoints": dict(counts),
              "cutpoints_with_wal_frames": dict(spill_counts), "payload_bytes_range": [262144, 274432],
              "native_sha256": native_sha256, "java_tmpdir": str(args.jvm_tmp),
              "checks": ["expected root visibility", "prior root preserved", "foreign key closure",
                         "all envelope SHA256", "exact value/certificate bytes", "no partial group"],
              "excluded": ["power loss", "torn media", "native evaluator", "exactly once execution"],
              "elapsed_seconds": time.monotonic() - started,
              "database_bytes": sum(path.stat().st_size for path in args.output.glob("*.db")), "result": "PASS"}
    (args.output / "crash-result.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
