// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Logical alias ownership; the native integration test covers actual CT delegation and GC. */
@RunWith(JUnit4.class)
public final class ConfiguredTargetValueReferenceTest {
  private static final ConfiguredTargetKey CANONICAL = key("canonical");
  private static final ConfiguredTargetKey ALIAS = key("alias");

  @Test
  public void aliasForwardsTheExactIndependentScopeAndItsCapability() {
    var parent = mock(SkyValueReference.class);
    var scope = mock(SkyValueReference.ReadScope.class);
    var alias = new ConfiguredTargetValueReference(ALIAS, CANONICAL, parent);
    assertThat(alias.usesReadScopes()).isFalse();
    when(parent.usesReadScopes()).thenReturn(true);
    when(parent.openReadScope()).thenReturn(scope);
    assertThat(alias.usesReadScopes()).isTrue();
    assertThat(alias.openReadScope()).isSameInstanceAs(scope);
    verify(parent).openReadScope();
    verifyNoMoreInteractions(scope);
  }

  @Test
  public void publicationValidatesAliasWithoutAcknowledgingCanonicalPage() {
    var parent = new ParentReference();
    var alias = new ConfiguredTargetValueReference(ALIAS, CANONICAL, parent);
    alias.graphPublished(ALIAS, IntVersion.of(1));
    assertThat(parent.publications).isEqualTo(0);
    assertThrows(
        IllegalArgumentException.class, () -> alias.graphPublished(CANONICAL, IntVersion.of(1)));
    assertThrows(NullPointerException.class, () -> alias.graphPublished(ALIAS, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ConfiguredTargetValueReference(CANONICAL, CANONICAL, parent));
    assertThat(parent.publications).isEqualTo(0);
    assertThat(parent.readers).isEqualTo(0);
    assertThat(parent.requests).isEqualTo(0);
  }

  @Test
  public void aliasReturnsParentLeaseAndPreservesRetryAfterCloseFailure() {
    var parent = new ParentReference();
    var alias = new ConfiguredTargetValueReference(ALIAS, CANONICAL, parent);
    var lease = alias.acquireResident();
    assertThat(lease).isSameInstanceAs(parent.lastLease);
    assertThat(lease.value()).isSameInstanceAs(parent.value);
    assertThat(parent.readers).isEqualTo(1);
    parent.failClose = true;
    assertThrows(IllegalStateException.class, lease::close);
    assertThat(lease.value()).isSameInstanceAs(parent.value);
    assertThat(parent.readers).isEqualTo(1);
    parent.failClose = false;
    lease.close();
    lease.close();
    assertThat(parent.readers).isEqualTo(0);
    assertThat(parent.closes).isEqualTo(1);
    assertThrows(IllegalStateException.class, lease::value);
  }

  @Test
  public void aliasesShareHydrationAndCancellingOneReadinessViewDoesNotCancelAnother()
      throws Exception {
    var parent = new ParentReference();
    parent.resident = false;
    var first = new ConfiguredTargetValueReference(ALIAS, CANONICAL, parent);
    var second = new ConfiguredTargetValueReference(key("other"), CANONICAL, parent);
    assertThat(first.acquireResident()).isNull();
    var firstReady = first.requestResident();
    var secondReady = second.requestResident();
    assertThat(parent.hydrations).isEqualTo(1);
    firstReady.cancel(false);
    assertThat(parent.ready.isCancelled()).isFalse();
    parent.restore();
    secondReady.get(1, TimeUnit.SECONDS);
    try (var firstLease = first.acquireResident();
        var secondLease = second.acquireResident()) {
      assertThat(firstLease.value()).isSameInstanceAs(secondLease.value());
      assertThat(parent.readers).isEqualTo(2);
    }
    assertThat(parent.readers).isEqualTo(0);
  }

  @Test
  public void equalityIncludesLogicalKeysAndExactParentGeneration() {
    var parent = new ParentReference();
    var alias = new ConfiguredTargetValueReference(ALIAS, CANONICAL, parent);
    var same = new ConfiguredTargetValueReference(key("alias"), key("canonical"), parent);
    assertThat(alias).isEqualTo(same);
    assertThat(alias.hashCode()).isEqualTo(same.hashCode());
    assertThat(new ConfiguredTargetValueReference(key("other"), CANONICAL, parent))
        .isNotEqualTo(alias);
    assertThat(new ConfiguredTargetValueReference(ALIAS, key("other"), parent)).isNotEqualTo(alias);
    assertThat(new ConfiguredTargetValueReference(ALIAS, CANONICAL, new ParentReference()))
        .isNotEqualTo(alias);
    assertThat(parent.requests).isEqualTo(0);
    assertThat(parent.readers).isEqualTo(0);
  }

  @Test
  public void diagnosticsDoNotHydrateAndCompatibilityReadsRemainAttributedToParent() {
    var parent = new ParentReference();
    parent.resident = false;
    var alias = new ConfiguredTargetValueReference(ALIAS, CANONICAL, parent);
    assertThat(alias.residencyForDiagnostics()).isEqualTo(SkyValueReference.Residency.NONRESIDENT);
    assertThat(parent.requests).isEqualTo(0);
    assertThat(parent.readers).isEqualTo(0);
    assertThat(alias.readBlocking()).isSameInstanceAs(parent.value);
    assertThat(parent.compatibilityReads).isEqualTo(1);
    assertThat(parent.coldReads).isEqualTo(1);
    assertThat(alias.residencyForDiagnostics()).isEqualTo(SkyValueReference.Residency.RESIDENT);
    assertThat(alias.readBlocking()).isSameInstanceAs(parent.value);
    assertThat(parent.compatibilityReads).isEqualTo(2);
    assertThat(parent.coldReads).isEqualTo(1);
  }

  @Test
  public void aliasFanoutNeverRequiresAdditionalCanonicalPublicationOrPayloadGenerations()
      throws Exception {
    for (int size : new int[] {128, 512, 2048}) {
      var parent = new ParentReference();
      var aliases = new ArrayList<ConfiguredTargetValueReference>(size);
      parent.graphPublished(CANONICAL, IntVersion.of(1));
      for (int i = 0; i < size; i++) {
        var key = key("alias" + i);
        var alias = new ConfiguredTargetValueReference(key, CANONICAL, parent);
        aliases.add(alias);
        alias.graphPublished(key, IntVersion.of(1));
      }
      assertThat(parent.publications).isEqualTo(1);
      parent.resident = false;
      for (var alias : aliases) {
        assertThat(alias.acquireResident()).isNull();
        assertThat(alias.requestResident().isDone()).isFalse();
      }
      assertThat(parent.requests).isEqualTo(size);
      assertThat(parent.hydrations).isEqualTo(1);
      parent.restore();
      for (var alias : aliases) {
        try (var lease = alias.acquireResident()) {
          assertThat(lease.value()).isSameInstanceAs(parent.value);
        }
      }
      assertThat(parent.readers).isEqualTo(0);
      assertThat(parent.closes).isEqualTo(size);
    }
  }

  @Test
  public void stateInformingEnvironmentForwardsReferenceOwnershipWithoutBlockingFallback() {
    var delegate = mock(SkyFunction.Environment.class);
    var callbacks = new AtomicInteger();
    var environment =
        new StateInformingSkyFunctionEnvironment(
            delegate, callbacks::incrementAndGet, callbacks::incrementAndGet);
    var reference = new ParentReference();
    when(delegate.getDependencyValueReference(CANONICAL, reference.value)).thenReturn(reference);
    when(delegate.getValueFromReference(reference)).thenReturn(null);
    assertThat(environment.getDependencyValueReference(CANONICAL, reference.value))
        .isSameInstanceAs(reference);
    assertThat(environment.getValueFromReference(reference)).isNull();
    environment.releaseValue(reference.value);
    verify(delegate).getDependencyValueReference(CANONICAL, reference.value);
    verify(delegate).getValueFromReference(reference);
    verify(delegate).releaseValue(reference.value);
    verifyNoMoreInteractions(delegate);
    assertThat(callbacks.get()).isEqualTo(0);
    assertThat(reference.compatibilityReads).isEqualTo(0);
    assertThat(reference.readers).isEqualTo(0);
  }

  private static ConfiguredTargetKey key(String name) {
    return ConfiguredTargetKey.builder()
        .setLabel(Label.parseCanonicalUnchecked("//pkg:" + name))
        .build();
  }

  private record Value(int number) implements SkyValue {}

  private static final class ParentReference implements SkyValueReference {
    private final SkyValue value = new Value(1);
    private final SettableFuture<Void> ready = SettableFuture.create();
    private boolean resident = true;
    private boolean loading;
    private boolean failClose;
    private int publications;
    private int readers;
    private int closes;
    private int requests;
    private int hydrations;
    private int compatibilityReads;
    private int coldReads;
    @Nullable private Lease lastLease;

    @Override
    public Residency residencyForDiagnostics() {
      return resident ? Residency.RESIDENT : Residency.NONRESIDENT;
    }

    @Override
    @Nullable
    public Lease acquireResident() {
      if (!resident) {
        return null;
      }
      readers++;
      lastLease =
          new Lease() {
            private boolean closed;

            @Override
            public SkyValue value() {
              if (closed) {
                throw new IllegalStateException("Lease is closed");
              }
              return value;
            }

            @Override
            public void close() {
              if (closed) {
                return;
              }
              if (failClose) {
                throw new IllegalStateException("Injected lease close failure");
              }
              closed = true;
              readers--;
              closes++;
            }
          };
      return lastLease;
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      requests++;
      if (resident) {
        return Futures.immediateVoidFuture();
      }
      if (!loading) {
        loading = true;
        hydrations++;
      }
      return Futures.nonCancellationPropagating(ready);
    }

    void restore() {
      resident = true;
      ready.set(null);
    }

    @Override
    public SkyValue readBlocking() {
      compatibilityReads++;
      if (!resident) {
        coldReads++;
        restore();
      }
      return SkyValueReference.super.readBlocking();
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      assertThat(key).isEqualTo(CANONICAL);
      publications++;
    }
  }
}
