// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class BoundedOpaqueGraphCodecTest {
  private static final BoundedOpaqueGraphCodec.Limits TWO =
      new BoundedOpaqueGraphCodec.Limits(2, 2, 2, 2);

  private static final class Key implements SkyKey {
    private final int equality;
    private final String diagnostic;

    Key(int equality, String diagnostic) {
      this.equality = equality;
      this.diagnostic = diagnostic;
    }

    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Key key && equality == key.equality;
    }

    @Override
    public int hashCode() {
      return equality;
    }

    @Override
    public String toString() {
      return diagnostic;
    }
  }

  private record Payload(String text) implements SkyValue {}

  @Test
  public void equalKeysShareLookupIdentityButKeepExactRepresentativesAndValues() throws Exception {
    var budget = new ByteBudget(1 << 20);
    try (var codec = new BoundedOpaqueGraphCodec(budget, TWO)) {
      var first = new Key(1, "original");
      var second = new Key(1, "equal but different diagnostic");
      assertThat(codec.encodeKeyIdentity(first, 64)).isEqualTo(codec.encodeKeyIdentity(second, 64));
      var firstBytes = codec.encodeKey(first, 64);
      var secondBytes = codec.encodeKey(second, 64);
      assertThat(firstBytes).isNotEqualTo(secondBytes);
      assertThat(codec.decodeKey(firstBytes)).isSameInstanceAs(first);
      assertThat(codec.decodeKey(secondBytes)).isSameInstanceAs(second);
      var one = new Payload("same");
      var two = new Payload("same");
      var oneBytes = codec.encodeValue(one, 64);
      var twoBytes = codec.encodeValue(two, 64);
      assertThat(oneBytes).isNotEqualTo(twoBytes);
      assertThat(codec.decodeValue(oneBytes)).isSameInstanceAs(one);
      assertThat(codec.decodeValue(twoBytes)).isSameInstanceAs(two);
      var version = IntVersion.of(3);
      assertThat(codec.decodeVersion(codec.encodeVersion(version, 64))).isSameInstanceAs(version);
      assertThat(codec.snapshot().keyRepresentatives()).isEqualTo(2);
      assertThat(codec.snapshot().keyIdentities()).isEqualTo(1);
      assertThat(codec.snapshot().values()).isEqualTo(2);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void finiteCountRejectsBeforeRetainingNewObjectAndKeepsOldHandlesValid() throws Exception {
    var budget = new ByteBudget(1 << 20);
    try (var codec = new BoundedOpaqueGraphCodec(budget, TWO)) {
      var original = new Payload("one");
      byte[] handle = codec.encodeValue(original, 64);
      codec.encodeValue(new Payload("two"), 64);
      long before = budget.snapshot().usedBytes();
      assertThrows(IOException.class, () -> codec.encodeValue(new Payload("three"), 64));
      assertThat(budget.snapshot().usedBytes()).isEqualTo(before);
      assertThat(codec.snapshot().values()).isEqualTo(2);
      assertThat(codec.snapshot().capacityRejections()).isEqualTo(1);
      assertThat(codec.decodeValue(handle)).isSameInstanceAs(original);
      assertThat(codec.encodeValue(original, 64)).isEqualTo(handle);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void declaredPinBudgetFailureDoesNotAdmitOrRefundAnExistingIdentity() throws Exception {
    // Fixed control4096 + eight table slots*256 + exactly one declared value pin2048.
    var budget = new ByteBudget(8192);
    try (var codec = new BoundedOpaqueGraphCodec(budget, TWO)) {
      codec.encodeValue(new Payload("fits"), 64);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(8192);
      assertThrows(IOException.class, () -> codec.encodeValue(new Payload("does not fit"), 64));
      assertThat(codec.snapshot().values()).isEqualTo(1);
      assertThat(codec.snapshot().declaredPinBytes()).isEqualTo(2048);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(8192);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void wrongSessionKindNonceLengthAndOversizedEncodingFailClosed() throws Exception {
    try (var first = new BoundedOpaqueGraphCodec(new ByteBudget(1 << 20), TWO);
        var second = new BoundedOpaqueGraphCodec(new ByteBudget(1 << 20), TWO)) {
      var key = new Key(1, "key");
      byte[] handle = first.encodeKey(key, 64);
      second.encodeKey(key, 64);
      assertThrows(IOException.class, () -> second.decodeKey(handle));
      assertThrows(IOException.class, () -> first.decodeValue(handle));
      assertThrows(
          IOException.class, () -> first.decodeKey(Arrays.copyOf(handle, handle.length - 1)));
      byte[] changed = handle.clone();
      changed[changed.length - 1] ^= 1;
      assertThrows(IOException.class, () -> first.decodeKey(changed));
      assertThat(first.encodeKey(key, 64)).isEqualTo(handle);
      var before = first.snapshot();
      assertThrows(IOException.class, () -> first.encodeKey(new Key(2, "oversized"), 43));
      assertThat(first.snapshot()).isEqualTo(before);
    }
  }

  @Test
  public void referencePayloadIsRejectedWithoutHydrationOrOwnershipCallbacks() throws Exception {
    try (var codec = new BoundedOpaqueGraphCodec(new ByteBudget(1 << 20), TWO)) {
      var reference =
          new SkyValueReference() {
            @Override
            public Lease acquireResident() {
              throw new AssertionError("Must not acquire");
            }

            @Override
            public ListenableFuture<Void> requestResident() {
              throw new AssertionError("Must not request");
            }

            @Override
            public void graphPublished(SkyKey key, Version version) {
              throw new AssertionError("Must not publish");
            }
          };
      assertThrows(IOException.class, () -> codec.encodeValue(reference, 64));
      assertThat(codec.snapshot().values()).isEqualTo(0);
      assertThat(codec.snapshot().declaredPinBytes()).isEqualTo(0);
    }
  }

  @Test
  public void closeDropsOpaquePinsAndBackingTablesAndRejectsStaleHandles() throws Exception {
    var budget = new ByteBudget(1 << 20);
    var codec = new BoundedOpaqueGraphCodec(budget, TWO);
    var original = pinCollectible(codec);
    GcFinalization.awaitFullGc();
    assertPinned(original);
    codec.close();
    codec.close();
    GcFinalization.awaitClear(original.value());
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    assertThat(codec.snapshot().closed()).isTrue();
    assertThrows(IOException.class, () -> codec.decodeValue(original.handle()));
    assertThrows(IOException.class, () -> codec.encodeValue(new Payload("new"), 64));
  }

  private record Pinned(byte[] handle, WeakReference<Payload> value) {}

  private static Pinned pinCollectible(BoundedOpaqueGraphCodec codec) throws IOException {
    var payload = new Payload("native object");
    return new Pinned(codec.encodeValue(payload, 64), new WeakReference<>(payload));
  }

  private static void assertPinned(Pinned pinned) {
    assertThat(pinned.value().get()).isNotNull();
  }
}
