// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import javax.annotation.Nullable;

/** One-operation identity table for finite raw option values; never a graph or process cache. */
final class RawOptionValueState {
  static final class Value {
    final RawOptionValueState owner;
    final Object raw;
    final int shape;
    @Nullable Value next;
    boolean writing;

    Value(RawOptionValueState owner, Object raw, int shape) {
      this.owner = owner;
      this.raw = raw;
      this.shape = shape;
    }
  }

  private final Admission admission;
  @Nullable private Value[] buckets;
  private int size;
  private boolean closed;
  @Nullable private NativeBuildOptionsCodec schema;

  RawOptionValueState(Admission admission) {
    this.admission = admission;
  }

  void bind(Admission current, NativeBuildOptionsCodec codec) throws SerializationException {
    checkOpen();
    if (current != admission || (schema != null && schema != codec)) {
      throw new SerializationException(
          "Raw option resource belongs to a different operation/schema");
    }
    schema = codec;
  }

  Value value(Object raw, int shape) throws SerializationException {
    checkOpen();
    if (schema == null) {
      throw new SerializationException("Raw option values require a bound operation/schema");
    }
    if (buckets != null) {
      for (Value value = buckets[index(raw, buckets.length)]; value != null; value = value.next) {
        if (value.raw == raw) {
          if (value.writing) {
            throw new SerializationException("Cyclic raw option value");
          }
          if (value.shape != shape) {
            throw new SerializationException(
                "Raw option occurrence has incompatible finite shapes");
          }
          return value;
        }
      }
    }
    if (buckets == null || size == buckets.length) {
      if (buckets != null && buckets.length > Integer.MAX_VALUE / 2) {
        throw new SerializationException("Raw option identity table exceeds array bounds");
      }
      int length = buckets == null ? 16 : buckets.length * 2;
      admission.reserveCollection(length, 8, 16);
      Value[] grown = new Value[length];
      if (buckets != null) {
        for (Value head : buckets) {
          while (head != null) {
            Value next = head.next;
            int index = index(head.raw, length);
            head.next = grown[index];
            grown[index] = head;
            head = next;
          }
        }
      }
      buckets = grown;
    }
    admission.reserveObjects(1);
    admission.reserveBytes(40);
    Value result = new Value(this, raw, shape);
    int index = index(raw, buckets.length);
    result.next = buckets[index];
    buckets[index] = result;
    size++;
    return result;
  }

  void checkOpen() throws SerializationException {
    if (closed) {
      throw new SerializationException("Raw option operation was already closed");
    }
  }

  void clear() {
    buckets = null;
    size = 0;
    schema = null;
    closed = true;
  }

  int size() {
    return size;
  }

  private static int index(Object value, int length) {
    return System.identityHashCode(value) & (length - 1);
  }
}
