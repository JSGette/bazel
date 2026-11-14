// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Opt-in census of retained native nodes after evaluator quiescence, without resolving values.
 *
 * <p>This streams the graph's live entry view; it never copies keys or traverses dependencies. The
 * table has an explicit bucket ceiling and bounded metadata strings. It does not measure decoded
 * heap, current-request reachability, distinct pages, or semantic identity coverage. A tree
 * projection and its action reference are separate reference-bearing nodes, even if they share a
 * page. Background paging can change residency during the scan; this is not an atomic snapshot.
 * Backends must explicitly support non-hydrating raw inspection. Unsupported backends are skipped
 * before reading graph sizes, entries or values; their graph sizes are reported as -1 (unknown).
 */
public final class RetainedGraphInventory {
  public static final int DEFAULT_BUCKET_LIMIT = 512;
  public static final int MAXIMUM_BUCKET_LIMIT = 4096;
  public static final int MAXIMUM_METADATA_CHARACTERS = 256;
  private static final String OVERSIZED = "<metadata-name-exceeds-limit>";

  private RetainedGraphInventory() {}

  public enum Status {
    COLLECTED,
    PARTIAL_INTERRUPTED,
    UNSUPPORTED_BACKEND
  }

  public record Bucket(
      String function,
      String lifecycle,
      String valueClass,
      String valueRole,
      String metadata,
      boolean reference,
      String residency) {}

  public record BucketCount(Bucket bucket, long nodes) {}

  public record Snapshot(
      Status status,
      int bucketLimit,
      int graphSizeBefore,
      int graphSizeAfter,
      long nodesVisited,
      long overflowNodes,
      long oversizedMetadataNodes,
      long stateChangedDuringSampleNodes,
      long scanNanos,
      boolean scanComplete,
      List<BucketCount> buckets) {
    public Snapshot {
      buckets = List.copyOf(buckets);
    }

    /** Bounded aggregate JSON; no keys, labels, payloads, exception text or toString callbacks. */
    public String toJson() {
      var out = new StringBuilder();
      out.append("{\"schemaVersion\":1,\"status\":");
      string(out, status.name());
      out.append(",\"scope\":\"retained_native_graph\"")
          .append(
              ",\"consistency\":\"weakly_consistent_live_view_after_evaluation;"
                  + "_background_residency_may_change\"")
          .append(",\"requestClosure\":false,\"semanticIdentityCoverage\":false")
          .append(",\"distinctPageCount\":false,\"decodedHeapMeasurement\":false")
          .append(",\"bucketLimit\":")
          .append(bucketLimit)
          .append(",\"metadataCharacterLimit\":")
          .append(MAXIMUM_METADATA_CHARACTERS)
          .append(",\"graphSizeBefore\":")
          .append(graphSizeBefore)
          .append(",\"graphSizeAfter\":")
          .append(graphSizeAfter)
          .append(",\"nodesVisited\":")
          .append(nodesVisited)
          .append(",\"overflowNodes\":")
          .append(overflowNodes)
          .append(",\"oversizedMetadataNodes\":")
          .append(oversizedMetadataNodes)
          .append(",\"stateChangedDuringSampleNodes\":")
          .append(stateChangedDuringSampleNodes)
          .append(",\"scanNanos\":")
          .append(scanNanos)
          .append(",\"scanComplete\":")
          .append(scanComplete)
          .append(",\"buckets\":[");
      boolean comma = false;
      for (BucketCount count : buckets) {
        if (comma) {
          out.append(',');
        }
        comma = true;
        Bucket bucket = count.bucket();
        out.append("{\"function\":");
        string(out, bucket.function());
        out.append(",\"lifecycle\":");
        string(out, bucket.lifecycle());
        out.append(",\"valueClass\":");
        string(out, bucket.valueClass());
        out.append(",\"valueRole\":");
        string(out, bucket.valueRole());
        out.append(",\"metadata\":");
        string(out, bucket.metadata());
        out.append(",\"reference\":").append(bucket.reference()).append(",\"residency\":");
        string(out, bucket.residency());
        out.append(",\"nodes\":").append(count.nodes()).append('}');
      }
      return out.append("]}").toString();
    }
  }

  public static Snapshot capture(InMemoryGraph graph) {
    return capture(graph, DEFAULT_BUCKET_LIMIT);
  }

  /**
   * Caller must quiesce native evaluation first; this method adds no runtime evaluation barrier.
   */
  public static Snapshot capture(InMemoryGraph graph, int bucketLimit) {
    Objects.requireNonNull(graph);
    if (bucketLimit < 1 || bucketLimit > MAXIMUM_BUCKET_LIMIT) {
      throw new IllegalArgumentException("inventory bucket limit must be 1..4096");
    }
    if (!graph.supportsNonHydratingRawNodeInspection()) {
      return new Snapshot(
          Status.UNSUPPORTED_BACKEND, bucketLimit, -1, -1, 0, 0, 0, 0, 0, false, List.of());
    }
    long start = System.nanoTime();
    int before = graph.valuesSize();
    Map<Bucket, Long> counts = new HashMap<>();
    long visited = 0;
    long overflow = 0;
    long oversized = 0;
    long changed = 0;
    boolean complete = true;
    for (InMemoryNodeEntry entry : graph.getAllNodeEntries()) {
      if (Thread.currentThread().isInterrupted()) {
        complete = false;
        break;
      }
      visited++;
      var state = entry.getLifecycleState();
      SkyValue wrapped = entry.getValueMaybeWithMetadataNonBlocking();
      SkyValue raw =
          wrapped == null ? entry.toValueNonBlocking() : ValueWithMetadata.justValue(wrapped);
      String function = entry.getKey().functionName().getName();
      String valueClass = raw == null ? "<null>" : raw.getClass().getName();
      if (function.length() > MAXIMUM_METADATA_CHARACTERS
          || valueClass.length() > MAXIMUM_METADATA_CHARACTERS) {
        oversized++;
      }
      String role =
          raw == IncrementalInMemoryNodeEntry.CLEARED_SKY_VALUE
              ? "CLEARED"
              : wrapped != null ? "CURRENT" : raw != null ? "LAST_BUILD" : "NONE";
      String metadata =
          wrapped instanceof ValueWithMetadata withMetadata
              ? (withMetadata.hasError() ? "WRAPPED_ERROR" : "WRAPPED_NO_ERROR")
              : wrapped != null ? "UNWRAPPED" : raw != null ? "UNKNOWN_LAST_BUILD" : "NONE";
      boolean reference = raw instanceof SkyValueReference;
      String residency =
          reference ? ((SkyValueReference) raw).residencyForDiagnostics().name() : "NOT_REFERENCE";
      Bucket bucket =
          new Bucket(
              bounded(function),
              state.name(),
              bounded(valueClass),
              role,
              metadata,
              reference,
              residency);
      Long previous = counts.get(bucket);
      if (previous != null) {
        counts.put(bucket, previous + 1);
      } else if (counts.size() < bucketLimit) {
        counts.put(bucket, 1L);
      } else {
        overflow++;
      }
      if (entry.getLifecycleState() != state) {
        changed++;
      }
    }
    int after = graph.valuesSize();
    long duration = System.nanoTime() - start;
    var buckets = new ArrayList<BucketCount>(counts.size());
    counts.forEach((bucket, nodes) -> buckets.add(new BucketCount(bucket, nodes)));
    buckets.sort(
        Comparator.comparing((BucketCount count) -> count.bucket().function())
            .thenComparing(count -> count.bucket().lifecycle())
            .thenComparing(count -> count.bucket().valueClass())
            .thenComparing(count -> count.bucket().valueRole())
            .thenComparing(count -> count.bucket().metadata())
            .thenComparing(count -> count.bucket().residency()));
    return new Snapshot(
        complete ? Status.COLLECTED : Status.PARTIAL_INTERRUPTED,
        bucketLimit,
        before,
        after,
        visited,
        overflow,
        oversized,
        changed,
        duration,
        complete,
        buckets);
  }

  private static String bounded(String value) {
    return value.length() > MAXIMUM_METADATA_CHARACTERS ? OVERSIZED : value;
  }

  private static void string(StringBuilder out, String value) {
    out.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '"' || c == '\\') {
        out.append('\\').append(c);
      } else if (c < 0x20 || Character.isSurrogate(c)) {
        out.append("\\u");
        for (int shift = 12; shift >= 0; shift -= 4) {
          out.append(Character.forDigit((c >>> shift) & 0xf, 16));
        }
      } else {
        out.append(c);
      }
    }
    out.append('"');
  }
}
