// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.skyframe.ConfiguredTargetValueMutation;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skywalker.MutableGenerationRegistry.MutationAccess;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Pin;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Finite filegroup envelope adapter with private materialized publication and native clear hooks.
 *
 * <p>Reads and the decode input copy have explicit byte admission; codec structural allocations
 * retain their own limits. Caller-declared resident bytes must cover the complete retained value
 * and its escaped graph. This is not measured whole-heap accounting or a production pager.
 * Materialized validation streams an exact comparison with the authenticated pinned record and
 * invokes no semantic evaluation. The producer must keep the original private and quiescent;
 * preexisting escapes and native graph publication still require a separate ownership handoff.
 */
public final class NativeConfiguredTargetGenerationAdapter
    implements MutableGenerationRegistry.Adapter<RuleConfiguredTargetValue> {
  private final NativeConfiguredTargetValueCodec codec;
  private final ByteBudget reads;

  public NativeConfiguredTargetGenerationAdapter(
      NativeConfiguredTargetValueCodec codec, ByteBudget reads) {
    this.codec = Objects.requireNonNull(codec);
    this.reads = Objects.requireNonNull(reads);
  }

  @Override
  public String formatId() {
    return codec.formatId();
  }

  @Override
  public RuleConfiguredTargetValue decode(SqliteCompletionStore store, Pin pin) throws Exception {
    try (var chunk = store.read(pin.candidate().value(), reads)) {
      ByteBuffer buffer = chunk.bytes();
      try (var copy = reads.tryAcquire(16L + buffer.remaining())) {
        if (copy == null) {
          throw new IOException(
              "native configured-target decode input exceeds available admission");
        }
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return codec.read(bytes);
      }
    }
  }

  @Override
  public void validateMaterialized(
      RuleConfiguredTargetValue value, SqliteCompletionStore store, Pin pin) throws Exception {
    try (var chunk = store.read(pin.candidate().value(), reads);
        var temporary = reads.tryAcquire(64)) {
      if (temporary == null) {
        throw new IOException("native materialized comparison exceeds available admission");
      }
      var comparison = new ExactRecord(chunk.bytes());
      codec.write(value, comparison);
      comparison.finish();
    }
  }

  @Override
  public void bind(RuleConfiguredTargetValue value, MutationAccess access) {
    ConfiguredTargetValueMutation.bind(value, access);
  }

  @Override
  public void clear(RuleConfiguredTargetValue value, ClearState state) {
    throw new IllegalStateException("native clear requires the exact bound generation capability");
  }

  @Override
  public void clear(RuleConfiguredTargetValue value, ClearState state, MutationAccess access) {
    ConfiguredTargetValueMutation.apply(value, access, state);
  }

  private static final class ExactRecord extends OutputStream {
    private final ByteBuffer expected;

    ExactRecord(ByteBuffer expected) {
      this.expected = expected;
    }

    @Override
    public void write(int value) throws IOException {
      if (!expected.hasRemaining() || expected.get() != (byte) value) {
        throw new IOException("materialized native value differs from its durable record");
      }
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, bytes.length);
      if (length > expected.remaining()) {
        throw new IOException("materialized native value exceeds its durable record");
      }
      for (int i = offset; i < offset + length; i++) {
        write(bytes[i]);
      }
    }

    void finish() throws IOException {
      if (expected.hasRemaining()) {
        throw new IOException("materialized native value truncates its durable record");
      }
    }
  }
}
