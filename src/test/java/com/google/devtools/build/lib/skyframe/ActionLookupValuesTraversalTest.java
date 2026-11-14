// Copyright 2026 The Bazel Authors.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionAnalysisMetadata;
import com.google.devtools.build.lib.actions.ActionLookupValue;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Ownership of decoded values during scalar metrics collection and legacy shard retention. */
@RunWith(JUnit4.class)
public final class ActionLookupValuesTraversalTest {
  private static final ConfiguredTargetKey KEY =
      ConfiguredTargetKey.builder()
          .setLabel(Label.parseCanonicalUnchecked("//traversal:root"))
          .build();

  private static final class ScopedReference implements SkyValueReference {
    final AtomicInteger scopes = new AtomicInteger();
    final AtomicInteger leases = new AtomicInteger();
    final AtomicInteger closed = new AtomicInteger();
    final CountDownLatch opened = new CountDownLatch(1);
    ListenableFuture<Void> ready = Futures.immediateVoidFuture();
    SkyValue value;
    RuntimeException valueFailure;

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    public ReadScope openReadScope() {
      scopes.incrementAndGet();
      opened.countDown();
      return new ReadScope() {
        boolean closing;

        @Override
        public Lease acquireResident() {
          if (!ready.isDone()) {
            return null;
          }
          assertThat(closing).isFalse();
          leases.incrementAndGet();
          return new Lease() {
            boolean released;

            @Override
            public SkyValue value() {
              assertThat(released).isFalse();
              if (valueFailure != null) {
                throw valueFailure;
              }
              return value;
            }

            @Override
            public void close() {
              if (!released) {
                released = true;
                leases.decrementAndGet();
              }
            }
          };
        }

        @Override
        public ListenableFuture<Void> requestResident() {
          return ready;
        }

        @Override
        public ListenableFuture<Void> closeAsync() {
          if (!closing) {
            closing = true;
            assertThat(leases.get()).isEqualTo(0);
            scopes.decrementAndGet();
            closed.incrementAndGet();
          }
          return Futures.immediateVoidFuture();
        }
      };
    }

    @Override
    public Lease acquireResident() {
      throw new AssertionError("scoped reference used borrowed acquisition");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("scoped reference used borrowed readiness");
    }

    @Override
    public SkyValue readBlocking() {
      throw new AssertionError("scoped reference used borrowed inspection");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}
  }

  private static SkyValueReference borrowed(SkyValue value, AtomicInteger reads) {
    return new SkyValueReference() {
      @Override
      public Lease acquireResident() {
        throw new AssertionError("legacy borrowed acquisition changed");
      }

      @Override
      public ListenableFuture<Void> requestResident() {
        throw new AssertionError("legacy borrowed readiness changed");
      }

      @Override
      public SkyValue readBlocking() {
        reads.incrementAndGet();
        return value;
      }

      @Override
      public void graphPublished(SkyKey key, Version version) {}
    };
  }

  private static void assertReleased(ScopedReference reference) {
    assertThat(reference.closed.get()).isEqualTo(1);
    assertThat(reference.scopes.get()).isEqualTo(0);
    assertThat(reference.leases.get()).isEqualTo(0);
  }

  @Test
  public void scopedEmptyActionValueIsReadUnderLeaseAndLeavesOnlyScalarMetrics() throws Exception {
    var traversal = new ActionLookupValuesTraversal();
    var reference = new ScopedReference();
    reference.value =
        (ActionLookupValue)
            () -> {
              assertThat(reference.leases.get()).isEqualTo(1);
              assertThat(reference.scopes.get()).isEqualTo(1);
              return ImmutableList.of();
            };

    traversal.accumulateWithOwnership(KEY, reference);

    assertReleased(reference);
    assertThat(traversal.getActionLookupValueShards()).isEmpty();
    var metrics = traversal.getMetrics().build();
    assertThat(metrics.getActionLookupValueCount()).isEqualTo(1);
    assertThat(metrics.getActionLookupValueCountNotIncludingAspects()).isEqualTo(0);
    assertThat(metrics.getActionCount()).isEqualTo(0);
    assertThat(metrics.getActionCountNotIncludingAspects()).isEqualTo(0);
    assertThat(traversal.getActionCount()).isEqualTo(0);
  }

  @Test
  public void scopedNonRuleTargetIsInspectedUnderLeaseWithoutRetainingItsValue() throws Exception {
    var traversal = new ActionLookupValuesTraversal();
    var reference = new ScopedReference();
    var target = mock(ConfiguredTarget.class);
    when(target.getConfigurationKey())
        .thenAnswer(
            unused -> {
              assertThat(reference.leases.get()).isEqualTo(1);
              return null;
            });
    reference.value = new NonRuleConfiguredTargetValue(target, /* transitivePackages= */ null);

    traversal.accumulateWithOwnership(KEY, reference);

    assertReleased(reference);
    assertThat(traversal.getActionLookupValueShards()).isEmpty();
    var metrics = traversal.getMetrics().build();
    assertThat(metrics.getActionLookupValueCount()).isEqualTo(1);
    assertThat(metrics.getActionLookupValueCountNotIncludingAspects()).isEqualTo(1);
    assertThat(metrics.getOtherConfiguredTargetCount()).isEqualTo(1);
    assertThat(metrics.getInputFileConfiguredTargetCount()).isEqualTo(0);
    assertThat(metrics.getOutputFileConfiguredTargetCount()).isEqualTo(0);
    assertThat(metrics.getActionCount()).isEqualTo(0);
  }

  @Test
  public void delegatedScopedTargetRetiresWithoutAnyMetricOrShard() throws Exception {
    var traversal = new ActionLookupValuesTraversal();
    var before = traversal.getMetrics().build();
    var reference = new ScopedReference();
    var target = mock(ConfiguredTarget.class);
    when(target.getConfigurationKey())
        .thenReturn(BuildConfigurationKey.create(BuildOptions.builder().build()));
    reference.value = new NonRuleConfiguredTargetValue(target, /* transitivePackages= */ null);

    traversal.accumulateWithOwnership(KEY, reference);

    assertReleased(reference);
    assertThat(traversal.getMetrics().build()).isEqualTo(before);
    assertThat(traversal.getActionLookupValueShards()).isEmpty();
  }

  @Test
  public void scopedActionBearingValueFailsBeforeAnyCounterOrShardChanges() throws Exception {
    var traversal = new ActionLookupValuesTraversal();
    ActionLookupValue previous = () -> ImmutableList.of(mock(ActionAnalysisMetadata.class));
    traversal.accumulateWithOwnership(KEY, previous);
    var before = traversal.getMetrics().build();
    var reference = new ScopedReference();
    reference.value =
        (ActionLookupValue)
            () -> {
              assertThat(reference.leases.get()).isEqualTo(1);
              return ImmutableList.of(mock(ActionAnalysisMetadata.class));
            };

    var failure =
        assertThrows(
            IllegalStateException.class, () -> traversal.accumulateWithOwnership(KEY, reference));

    assertThat(failure).hasMessageThat().contains("Scoped action-bearing values are unsupported");
    assertReleased(reference);
    assertThat(traversal.getMetrics().build()).isEqualTo(before);
    assertThat(Iterables.concat(traversal.getActionLookupValueShards())).containsExactly(previous);
  }

  @Test
  public void plainAndBorrowedValuesPreserveTheirActionLookupShards() throws Exception {
    for (boolean borrowed : ImmutableList.of(false, true)) {
      for (int actions : ImmutableList.of(0, 1)) {
        var traversal = new ActionLookupValuesTraversal();
        var reads = new AtomicInteger();
        ActionLookupValue value =
            () ->
                actions == 0
                    ? ImmutableList.of()
                    : ImmutableList.of(mock(ActionAnalysisMetadata.class));

        traversal.accumulateWithOwnership(KEY, borrowed ? borrowed(value, reads) : value);

        assertThat(reads.get()).isEqualTo(borrowed ? 1 : 0);
        assertThat(Iterables.concat(traversal.getActionLookupValueShards())).containsExactly(value);
        assertThat(traversal.getMetrics().getActionLookupValueCount()).isEqualTo(1);
        assertThat(traversal.getActionCount()).isEqualTo(actions);
        assertThat(traversal.getMetrics().getActionCountNotIncludingAspects()).isEqualTo(0);
      }
    }
  }

  @Test
  public void plainAndBorrowedNonRuleTargetsPreserveScalarClassification() throws Exception {
    for (boolean borrowed : ImmutableList.of(false, true)) {
      var traversal = new ActionLookupValuesTraversal();
      var reads = new AtomicInteger();
      var value =
          new NonRuleConfiguredTargetValue(
              mock(ConfiguredTarget.class), /* transitivePackages= */ null);

      traversal.accumulateWithOwnership(KEY, borrowed ? borrowed(value, reads) : value);

      assertThat(reads.get()).isEqualTo(borrowed ? 1 : 0);
      assertThat(traversal.getMetrics().getActionLookupValueCountNotIncludingAspects())
          .isEqualTo(1);
      assertThat(traversal.getMetrics().getOtherConfiguredTargetCount()).isEqualTo(1);
      assertThat(traversal.getActionLookupValueShards()).isEmpty();
    }
  }

  @Test
  public void nestedScopedAndBorrowedReferencesAreRejectedWithoutReadingTheInnerValue()
      throws Exception {
    for (boolean scopedOuter : ImmutableList.of(false, true)) {
      for (boolean scopedInner : ImmutableList.of(false, true)) {
        var traversal = new ActionLookupValuesTraversal();
        var before = traversal.getMetrics().build();
        var inner = new ScopedReference();
        inner.value = (ActionLookupValue) ImmutableList::of;
        var innerReads = new AtomicInteger();
        var outerReads = new AtomicInteger();
        SkyValue innerReference = scopedInner ? inner : borrowed(inner.value, innerReads);
        var outer = new ScopedReference();
        outer.value = innerReference;
        SkyValue reference = scopedOuter ? outer : borrowed(innerReference, outerReads);

        var failure =
            assertThrows(
                IllegalStateException.class,
                () -> traversal.accumulateWithOwnership(KEY, reference));

        assertThat(failure).hasMessageThat().contains("Nested value references are unsupported");
        if (scopedOuter) {
          assertReleased(outer);
        }
        assertThat(outerReads.get()).isEqualTo(scopedOuter ? 0 : 1);
        assertThat(innerReads.get()).isEqualTo(0);
        assertThat(inner.scopes.get()).isEqualTo(0);
        assertThat(inner.closed.get()).isEqualTo(0);
        assertThat(traversal.getMetrics().build()).isEqualTo(before);
        assertThat(traversal.getActionLookupValueShards()).isEmpty();
      }
    }
  }

  @Test
  public void failedDecodedReadClosesLeaseAndScopeWithoutPartialMetrics() {
    var traversal = new ActionLookupValuesTraversal();
    var before = traversal.getMetrics().build();
    var reference = new ScopedReference();
    reference.valueFailure = new IllegalStateException("decoded read failed");

    assertThat(
            assertThrows(
                IllegalStateException.class,
                () -> traversal.accumulateWithOwnership(KEY, reference)))
        .isSameInstanceAs(reference.valueFailure);

    assertReleased(reference);
    assertThat(traversal.getMetrics().build()).isEqualTo(before);
    assertThat(traversal.getActionLookupValueShards()).isEmpty();
  }

  @Test
  public void failedScopedActionInspectionClosesOwnershipBeforeAnyCounters() {
    var traversal = new ActionLookupValuesTraversal();
    var before = traversal.getMetrics().build();
    var reference = new ScopedReference();
    var expected = new IllegalStateException("action inspection failed");
    reference.value =
        (ActionLookupValue)
            () -> {
              assertThat(reference.leases.get()).isEqualTo(1);
              throw expected;
            };

    assertThat(
            assertThrows(
                IllegalStateException.class,
                () -> traversal.accumulateWithOwnership(KEY, reference)))
        .isSameInstanceAs(expected);

    assertReleased(reference);
    assertThat(traversal.getMetrics().build()).isEqualTo(before);
    assertThat(traversal.getActionLookupValueShards()).isEmpty();
  }

  @Test(timeout = 30000)
  public void interruptedColdReadRetiresScopeWithoutLeaseOrCancellingSharedHydration()
      throws Exception {
    var traversal = new ActionLookupValuesTraversal();
    var before = traversal.getMetrics().build();
    var reference = new ScopedReference();
    var ready = SettableFuture.<Void>create();
    reference.ready = ready;
    var failure = new AtomicReference<Throwable>();
    var interrupted = new AtomicInteger();
    var worker =
        new Thread(
            () -> {
              try {
                traversal.accumulateWithOwnership(KEY, reference);
                failure.set(new AssertionError("cold acquisition unexpectedly completed"));
              } catch (InterruptedException expected) {
                interrupted.incrementAndGet();
                Thread.currentThread().interrupt();
              } catch (Throwable unexpected) {
                failure.set(unexpected);
              }
            });
    try {
      worker.start();
      assertThat(reference.opened.await(10, TimeUnit.SECONDS)).isTrue();
      worker.interrupt();
      worker.join(10000);
      assertThat(worker.isAlive()).isFalse();
      assertThat(failure.get()).isNull();
      assertThat(interrupted.get()).isEqualTo(1);
      assertThat(ready.isCancelled()).isFalse();
      assertReleased(reference);
      assertThat(traversal.getMetrics().build()).isEqualTo(before);
      assertThat(traversal.getActionLookupValueShards()).isEmpty();
    } finally {
      worker.interrupt();
      worker.join(10000);
    }
  }
}
