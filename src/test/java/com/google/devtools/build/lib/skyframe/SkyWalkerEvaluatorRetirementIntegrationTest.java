// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.skyframe.EvaluationContext;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Real executor reset and pager admission preserve an evaluator with unfinished lease cleanup. */
@RunWith(JUnit4.class)
public final class SkyWalkerEvaluatorRetirementIntegrationTest extends BuildIntegrationTestCase {
  private static final SkyFunctionName FUNCTION =
      SkyFunctionName.createHermetic("SKYWALKER_RETIREMENT_TEST");

  private enum Key implements SkyKey {
    INSTANCE;

    @Override
    public SkyFunctionName functionName() {
      return FUNCTION;
    }
  }

  private record Payload(String text) implements SkyValue {}

  @Test(timeout = 180000)
  public void failedResetPreservesEvaluatorStateAndBothPagerStoresUntilAdmissionRetries()
      throws Exception {
    write("retirement/BUILD", "filegroup(name='ok')");
    assertThat(buildTarget("//retirement:ok").getSuccess()).isTrue();
    SkyframeExecutor executor = getSkyframeExecutor();
    executor.configureSkyWalkerActionValuePaging(true, "retirement-test", 0);
    executor.configureSkyWalkerPackageValuePaging(true, "retirement-test", 0);
    var actionPager = executor.getSkyWalkerActionValuePagerForTesting();
    var packagePager = executor.getSkyWalkerPackageValuePagerForTesting();
    assertThat(actionPager).isNotNull();
    assertThat(packagePager).isNotNull();
    var actionStore = getOutputBase().getRelative("skywalker/action-values.sqlite");
    var packageStore = getOutputBase().getRelative("skywalker/package-values.sqlite");
    assertThat(actionStore.exists()).isTrue();
    assertThat(packageStore.exists()).isTrue();

    // Replace only the evaluator's test function corpus, retaining the real executor, reset
    // lifecycle, output base, and both native pager/store owners.
    executor.getEvaluator().cleanupInterningPools();
    var reference = new FailingReference();
    var original =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(FUNCTION, (key, env) -> reference),
            new SequencedRecordingDifferencer());
    executor.memoizingEvaluator = original;
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(2)
            .setEventHandler(new StoredEventHandler())
            .build();
    try {
      assertThrows(RuntimeException.class, () -> original.evaluate(List.of(Key.INSTANCE), context));
      var graph = original.getInMemoryGraph();
      var retainedNode = graph.getIfPresent(Key.INSTANCE);
      int analyses = executor.getAndIncrementAnalysisCount();
      assertThrows(IllegalStateException.class, executor::resetEvaluator);
      assertThat(executor.getEvaluator()).isSameInstanceAs(original);
      assertThat(graph.getIfPresent(Key.INSTANCE)).isSameInstanceAs(retainedNode);
      assertThat(executor.getAndIncrementAnalysisCount()).isEqualTo(analyses + 1);
      for (int attempt = 0; attempt < 3; attempt++) {
        assertThrows(
            IllegalStateException.class,
            () -> executor.configureSkyWalkerActionValuePaging(true, "must-not-open", 0));
        assertThrows(
            IllegalStateException.class,
            () -> executor.configureSkyWalkerPackageValuePaging(true, "must-not-open", 0));
        assertThat(executor.getEvaluator()).isSameInstanceAs(original);
        assertThat(graph.getIfPresent(Key.INSTANCE)).isSameInstanceAs(retainedNode);
        assertThat(reference.readers.get()).isEqualTo(1);
        assertThat(executor.getSkyWalkerActionValuePagerForTesting()).isSameInstanceAs(actionPager);
        assertThat(executor.getSkyWalkerPackageValuePagerForTesting())
            .isSameInstanceAs(packagePager);
        assertThat(actionStore.exists()).isTrue();
        assertThat(packageStore.exists()).isTrue();
      }
      reference.failClose.set(false);
      // Disabled paging still crosses the pending-discard admission fence and finishes reset.
      executor.configureSkyWalkerPackageValuePaging(false, "retry", 0);
      assertThat(reference.readers.get()).isEqualTo(0);
      assertThat(executor.getEvaluator()).isNotSameInstanceAs(original);
      assertThat(executor.getAndIncrementAnalysisCount()).isEqualTo(0);
      assertThat(executor.getSkyWalkerActionValuePagerForTesting()).isNull();
      assertThat(executor.getSkyWalkerPackageValuePagerForTesting()).isNull();
      assertThat(
              assertThrows(
                  IllegalStateException.class, () -> original.evaluate(List.of(), context)))
          .hasMessageThat()
          .contains("retiring for graph discard");
      assertThat(buildTarget("//retirement:ok").getSuccess()).isTrue();
    } finally {
      reference.failClose.set(false);
      executor.resetEvaluator();
    }
  }

  private static final class FailingReference implements SkyValueReference {
    final AtomicBoolean failClose = new AtomicBoolean(true);
    final AtomicInteger readers = new AtomicInteger();
    final Payload value = new Payload("retained payload");

    @Override
    public Lease acquireResident() {
      readers.incrementAndGet();
      return new Lease() {
        private final AtomicBoolean closed = new AtomicBoolean();

        @Override
        public SkyValue value() {
          return value;
        }

        @Override
        public void close() {
          if (failClose.get()) {
            throw new IllegalStateException("injected evaluator lease cleanup failure");
          }
          if (closed.compareAndSet(false, true)) {
            readers.decrementAndGet();
          }
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return Futures.immediateVoidFuture();
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}
  }
}
