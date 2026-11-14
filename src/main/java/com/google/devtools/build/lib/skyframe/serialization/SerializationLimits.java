// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe.serialization;

/**
 * Opt-in limits for one local memoized operation with an explicitly audited codec registry.
 *
 * <p>The memo context admits codec invocations, nesting and memo entries. Codecs must separately
 * admit their internal objects, containers and byte allocations before constructing them. These are
 * structural and declared-allocation limits, not a measurement of all JVM heap ownership. Existing
 * unbounded serialization entry points do not install this policy.
 */
public record SerializationLimits(
    int maxObjects,
    int maxMemoEntries,
    int maxDepth,
    int maxCollectionLength,
    long maxCollectionEntries,
    long maxAllocationBytes) {
  public SerializationLimits {
    if (maxObjects < 1
        || maxMemoEntries < 1
        || maxMemoEntries > (Integer.MAX_VALUE >>> 3)
        || maxDepth < 1
        || maxDepth > 256
        || maxCollectionLength < 0
        || maxCollectionEntries < 0
        || maxAllocationBytes < 0) {
      throw new IllegalArgumentException("Invalid local serialization limits");
    }
  }

  public Admission newAdmission() {
    return new Admission(this);
  }

  /** Mutable, single-threaded operation admission, also a dependency of audited local codecs. */
  public static final class Admission {
    private final SerializationLimits limits;
    private boolean claimed;
    private boolean failed;
    private int objects;
    private int depth;
    private int peakDepth;
    private int memoReservations;
    private long collectionEntries;
    private long allocationBytes;

    private Admission(SerializationLimits limits) {
      this.limits = limits;
    }

    void claim() throws SerializationException {
      checkUsable();
      if (claimed) {
        throw failure("Admission already belongs to another serialization operation");
      }
      claimed = true;
    }

    /** Admits one new codec/internal value before entering its decoding or encoding body. */
    public void enterValue() throws SerializationException {
      checkUsable();
      if (depth == limits.maxDepth()) {
        throw failure("Serialization nesting depth exceeds its limit");
      }
      reserveObjects(1);
      depth++;
      peakDepth = Math.max(peakDepth, depth);
    }

    /** Balances a successful {@link #enterValue}, including when its body fails. */
    public void exitValue() {
      if (depth == 0) {
        throw new IllegalStateException("Unbalanced serialization admission exit");
      }
      depth--;
    }

    /** Admits fixed internal objects which do not have their own codec invocation. */
    public void reserveObjects(int count) throws SerializationException {
      checkUsable();
      if (count < 0 || count > limits.maxObjects() - objects) {
        throw failure("Serialization object count exceeds its limit");
      }
      objects += count;
    }

    /** Admits declared bytes before allocation; no refunds are returned within an operation. */
    public void reserveBytes(long bytes) throws SerializationException {
      checkUsable();
      if (bytes < 0 || bytes > limits.maxAllocationBytes() - allocationBytes) {
        throw failure("Serialization declared allocation bytes exceed their limit");
      }
      allocationBytes += bytes;
    }

    /**
     * Admits one container's entries and storage before allocation, using checked arithmetic. This
     * also reserves one internal object; codecs should include all backing storage in the declared
     * overhead/element bytes or separately admit additional allocations.
     */
    public void reserveCollection(int length, int bytesPerElement, long overheadBytes)
        throws SerializationException {
      checkUsable();
      if (length < 0
          || length > limits.maxCollectionLength()
          || length > limits.maxCollectionEntries() - collectionEntries
          || bytesPerElement < 0
          || overheadBytes < 0) {
        throw failure("Serialization collection length exceeds its limit");
      }
      long bytes;
      try {
        bytes = Math.addExact(overheadBytes, Math.multiplyExact((long) length, bytesPerElement));
      } catch (ArithmeticException e) {
        throw failure("Serialization collection allocation overflows");
      }
      if (objects == limits.maxObjects() || bytes > limits.maxAllocationBytes() - allocationBytes) {
        throw failure("Serialization collection allocation exceeds its limit");
      }
      objects++;
      collectionEntries += length;
      allocationBytes += bytes;
    }

    // Reserve before calling a codec, including AFTER codecs whose wire id arrives after their
    // payload. Cyclic AFTER decoding can construct a duplicate before joining an earlier object;
    // reservations conservatively count both attempts and are never refunded.
    void reserveMemoEntry() throws SerializationException {
      checkUsable();
      if (memoReservations == limits.maxMemoEntries()) {
        throw failure("Serialization memo reservations exceed their limit");
      }
      memoReservations++;
    }

    void checkMemoEntry(int sizeBeforeInsertion) throws SerializationException {
      checkUsable();
      if (sizeBeforeInsertion < 0 || sizeBeforeInsertion >= limits.maxMemoEntries()) {
        throw failure("Serialization memo entries exceed their limit");
      }
    }

    private void checkUsable() throws SerializationException {
      if (failed) {
        throw new SerializationException("Serialization admission previously failed");
      }
    }

    private SerializationException failure(String message) {
      failed = true;
      return new SerializationException(message);
    }

    public Snapshot snapshot() {
      return new Snapshot(objects, peakDepth, memoReservations, collectionEntries, allocationBytes);
    }
  }

  /** Cumulative structural reservations for diagnostics and deterministic acceptance tests. */
  public record Snapshot(
      int objects,
      int peakDepth,
      int memoReservations,
      long collectionEntries,
      long allocationBytes) {}
}
