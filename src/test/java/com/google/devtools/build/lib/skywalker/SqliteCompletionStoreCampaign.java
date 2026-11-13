// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Seeded reference-store transitions. This is not a native evaluator or concurrency benchmark. */
public final class SqliteCompletionStoreCampaign {
  private SqliteCompletionStoreCampaign() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 3) {
      throw new IllegalArgumentException("expected: fresh-output-directory operations seed");
    }
    Path directory = Path.of(args[0]);
    Files.createDirectories(directory);
    Files.createFile(directory.resolve("order-campaign.started"));
    int operations = Integer.parseInt(args[1]);
    long seed = Long.decode(args[2]);
    var random = new Random(seed);
    var expected = new HashMap<CandidateKey, String>();
    var pins = new HashMap<CandidateKey, SqliteCompletionStore.Pin>();
    var counts = new TreeMap<String, Long>();
    Path database = directory.resolve("order.db");
    SqliteCompletionStore store = open(database);
    long started = System.nanoTime();
    long peak = 0;
    try {
      for (int step = 0; step < operations; step++) {
        CandidateKey key = key(random.nextInt(128));
        switch (random.nextInt(12)) {
          case 0, 1, 2 -> {
            String payload = "seed=" + seed + ";generation=" + step;
            try (var batch = store.newBatch()) {
              var common = batch.put(bytes("shared support"), List.of());
              var value = batch.put(bytes(payload), List.of(common));
              var certificate = batch.put(bytes("certificate:" + payload), List.of(common, value));
              try (var ready = batch.complete(key, value, certificate)) {
                check(!ready.durableReady().isDone(), "uncommitted result reported durable");
                peak = Math.max(peak, store.pendingBytes().peakBytes());
                if (random.nextInt(4) == 0) {
                  count(counts, "publication_abandoned");
                } else if (expected.containsKey(key)) {
                  try {
                    batch.commit();
                    throw new AssertionError("conflicting semantic identity was overwritten");
                  } catch (IOException e) {
                    check(causedByConflict(e), "unexpected publication failure: " + e);
                  }
                  count(counts, "publication_conflict_rejected");
                } else {
                  batch.commit();
                  check(ready.durableReady().isDone(), "commit did not resolve durability");
                  expected.put(key, payload);
                  count(counts, "publication_committed");
                }
              }
            }
          }
          case 3, 4 -> {
            verify(store, key, expected.get(key));
            count(counts, expected.containsKey(key) ? "lookup_hit" : "lookup_miss");
          }
          case 5 -> {
            if (pins.containsKey(key)) {
              count(counts, "pin_already_held");
            } else {
              var candidate = store.lookup(key);
              check(
                  candidate.isPresent() == expected.containsKey(key),
                  "pin candidate disagrees with model");
              if (candidate.isPresent()) {
                pins.put(key, candidate.orElseThrow());
                count(counts, "pin_acquired");
                check(!store.remove(key), "active pin failed to protect completed root");
                count(counts, "remove_retained");
              } else {
                count(counts, "pin_missing");
              }
            }
          }
          case 6 -> {
            var pin = pins.remove(key);
            if (pin != null) {
              pin.close();
              pin.close();
              count(counts, "pin_released_twice_idempotently");
            } else {
              count(counts, "pin_release_noop");
            }
          }
          case 7, 8 -> {
            boolean shouldRemove = expected.containsKey(key) && !pins.containsKey(key);
            check(store.remove(key) == shouldRemove, "remove disagrees with retained-root model");
            if (shouldRemove) {
              expected.remove(key);
              count(counts, "remove_present");
            } else {
              count(counts, pins.containsKey(key) ? "remove_retained" : "remove_missing");
            }
          }
          case 9 -> {
            counts.merge("garbage_collected_chunks", (long) store.collectGarbage(), Long::sum);
            count(counts, "garbage_collection_passes");
          }
          case 10, 11 -> {
            for (var pin : pins.values()) {
              pin.close();
            }
            pins.clear();
            store.close();
            store = open(database);
            count(counts, "reopened");
          }
          default -> throw new AssertionError();
        }
        check(store.pendingBytes().usedBytes() == 0, "publication buffer reservation leaked");
      }
      for (int slot = 0; slot < 128; slot++) {
        verify(store, key(slot), expected.get(key(slot)));
      }
      for (String required :
          List.of(
              "publication_committed",
              "publication_abandoned",
              "publication_conflict_rejected",
              "lookup_hit",
              "lookup_miss",
              "pin_acquired",
              "remove_retained",
              "remove_present",
              "garbage_collection_passes",
              "reopened")) {
        check(counts.getOrDefault(required, 0L) > 0, "missing transition coverage: " + required);
      }
      StringBuilder report =
          new StringBuilder("{\n  \"scope\":\"reference_store_sequential_state_transitions\",\n")
              .append("  \"seed\":")
              .append(seed)
              .append(",\n  \"operations\":")
              .append(operations)
              .append(",\n  \"final_roots\":")
              .append(expected.size())
              .append(",\n  \"peak_encoded_pending_bytes\":")
              .append(peak)
              .append(",\n  \"elapsed_seconds\":")
              .append((System.nanoTime() - started) / 1e9)
              .append(",\n  \"transitions\":{");
      boolean comma = false;
      for (var entry : counts.entrySet()) {
        if (comma) {
          report.append(',');
        }
        report.append("\n    \"").append(entry.getKey()).append("\":").append(entry.getValue());
        comma = true;
      }
      report.append("\n  },\n  \"result\":\"PASS\"\n}\n");
      Files.writeString(directory.resolve("order-result.json"), report, StandardCharsets.UTF_8);
      System.out.print(report);
    } finally {
      for (var pin : pins.values()) {
        pin.close();
      }
      store.close();
    }
  }

  private static void verify(SqliteCompletionStore store, CandidateKey key, String expected)
      throws Exception {
    var found = store.lookup(key);
    check(found.isPresent() == (expected != null), "lookup disagrees with expected roots");
    if (found.isPresent()) {
      try (var pin = found.orElseThrow();
          var value = store.read(pin.candidate().value(), new ByteBudget(4096));
          var certificate = store.read(pin.candidate().certificate(), new ByteBudget(4096))) {
        check(
            StandardCharsets.UTF_8.decode(value.bytes()).toString().equals(expected),
            "wrong value bytes");
        check(
            StandardCharsets.UTF_8
                .decode(certificate.bytes())
                .toString()
                .equals("certificate:" + expected),
            "wrong certificate bytes");
        check(
            certificate.children().contains(pin.candidate().value()),
            "certificate lost value reference");
        for (var child : value.children()) {
          try (var support = store.read(child, new ByteBudget(4096))) {
            check(
                StandardCharsets.UTF_8.decode(support.bytes()).toString().equals("shared support"),
                "retained closure lost support");
          }
        }
      }
    }
  }

  private static CandidateKey key(int slot) {
    return new CandidateKey("slot:" + slot / 4, "snapshot:" + slot % 4, "model-v1");
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static SqliteCompletionStore open(Path database) throws IOException {
    return SqliteCompletionStore.open(database, 1024 * 1024, 64);
  }

  private static void count(Map<String, Long> counts, String transition) {
    counts.merge(transition, 1L, Long::sum);
  }

  private static boolean causedByConflict(Throwable error) {
    return error != null
        && (String.valueOf(error.getMessage()).contains("conflicting completion")
            || causedByConflict(error.getCause()));
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
