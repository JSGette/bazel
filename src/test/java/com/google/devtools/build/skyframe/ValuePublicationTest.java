// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.concurrent.QuiescingExecutor;
import com.google.devtools.build.lib.events.ExtendedEventHandler.Postable;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.ParallelEvaluatorContext.PendingValuePublication;
import com.google.devtools.build.skyframe.ParallelEvaluatorContext.ValueLeaseOwner;
import com.google.devtools.build.skyframe.ParallelEvaluatorContext.ValueLeaseRetirement;
import com.google.devtools.build.skyframe.ProcessableGraph.ValuePublication;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;

/** Publication ownership, replay, and generation fences independent of supported disk codecs. */
@RunWith(JUnit4.class)
public final class ValuePublicationTest {
  private static final SkyKey KEY = GraphTester.skyKey("publication");

  @Test(timeout = 60000)
  public void automaticPublicationPreservesReplayableEventsAndDecoratorForwarding()
      throws Exception {
    var ready = SettableFuture.<ValuePublication>create();
    var preparing = new CountDownLatch(1);
    var calls = new AtomicInteger();
    var callbacks = new AtomicInteger();
    var acceptedResults = new AtomicInteger();
    var reference = new Reference();
    var publication = new Publication(reference);
    var post = new ReplayablePost("computed");
    var events = new StoredEventHandler();
    var emitted = new EmittedEventState();
    var backend =
        new InMemoryGraphImpl() {
          @Override
          public ListenableFuture<? extends ValuePublication> prepareValueForPublication(
              SkyKey key, SkyValueReference value) {
            assertThat(key).isEqualTo(KEY);
            assertThat(value).isSameInstanceAs(reference);
            preparing.countDown();
            return ready;
          }
        };
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(
                KEY.functionName(),
                (key, env) -> {
                  calls.incrementAndGet();
                  env.getListener().post(post);
                  return reference;
                }),
            new SequencedRecordingDifferencer(),
            new CompoundEvaluationProgressReceiver(
                ImmutableList.of(
                    new InflightOnlyTrackingProgressReceiver(
                        new EvaluationProgressReceiver() {
                          @Override
                          public void computedResult(SkyKey key) {
                            assertThat(key).isEqualTo(KEY);
                            acceptedResults.incrementAndGet();
                          }

                          @Override
                          public void evaluated(
                              SkyKey key,
                              EvaluationState state,
                              SkyValue value,
                              ErrorInfo error,
                              GroupedDeps dependencies) {
                            if (key.equals(KEY) && value != null) {
                              assertThat(value).isSameInstanceAs(reference.value);
                              assertThat(reference.readers.get()).isEqualTo(2);
                              callbacks.incrementAndGet();
                            }
                          }
                        }))),
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            emitted,
            true,
            false);
    var decorated = new NotifyingInMemoryGraph(backend, NotifyingHelper.Listener.NULL_LISTENER);
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph unused) {
            return decorated;
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph unused) {
            return decorated;
          }
        });
    var context = EvaluationContext.newBuilder().setParallelism(2).setEventHandler(events).build();
    try (var worker = Executors.newSingleThreadExecutor()) {
      var running = worker.submit(() -> evaluator.evaluate(List.of(KEY), context));
      assertThat(preparing.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(acceptedResults.get()).isEqualTo(1);
      assertThat(callbacks.get()).isEqualTo(0);
      assertThat(reference.readers.get()).isEqualTo(1);
      assertThat(events.getPosts()).isEmpty();
      ready.set(publication);
      assertThat(running.get(30, TimeUnit.SECONDS).get(KEY)).isSameInstanceAs(reference.value);
    }
    assertThat(calls.get()).isEqualTo(1);
    assertThat(acceptedResults.get()).isEqualTo(1);
    assertThat(callbacks.get()).isEqualTo(1);
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(publication.installed.get()).isTrue();
    assertThat(publication.closeCalls.get()).isEqualTo(1);
    assertThat(events.getPosts()).containsExactly(post);
    events.clear();
    emitted.clear();
    assertThat(evaluator.evaluate(List.of(KEY), context).get(KEY))
        .isSameInstanceAs(reference.value);
    assertThat(events.getPosts()).containsExactly(post);
    assertThat(calls.get()).isEqualTo(1);
    assertThat(acceptedResults.get()).isEqualTo(1);
    assertThat(callbacks.get()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void failedAsyncPublicationReportsAcceptedResultButNoSuccessfulCommit() throws Exception {
    var ready = SettableFuture.<ValuePublication>create();
    var preparing = new CountDownLatch(1);
    var reference = new Reference();
    var observer = new CompletionObserver();
    var calls = new AtomicInteger();
    var backend =
        new InMemoryGraphImpl() {
          @Override
          public ListenableFuture<? extends ValuePublication> prepareValueForPublication(
              SkyKey key, SkyValueReference value) {
            preparing.countDown();
            return ready;
          }
        };
    var evaluator =
        memoizingEvaluator(
            (key, env) -> {
              calls.incrementAndGet();
              return reference;
            },
            observer);
    replaceGraph(evaluator, backend);
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(2)
            .setEventHandler(new StoredEventHandler())
            .build();
    try (var worker = Executors.newSingleThreadExecutor()) {
      var running = worker.submit(() -> evaluator.evaluate(List.of(KEY), context));
      assertThat(preparing.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(observer.accepted.get()).isEqualTo(1);
      assertThat(observer.committed.get()).isEqualTo(0);
      ready.setException(new java.io.IOException("publication failed after result acceptance"));
      assertThat(running.get(30, TimeUnit.SECONDS).hasError()).isTrue();
    }
    assertThat(calls.get()).isEqualTo(1);
    assertThat(observer.accepted.get()).isEqualTo(1);
    assertThat(observer.committed.get()).isEqualTo(0);
    assertThat(reference.readers.get()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void abandonedPreparationDeliveredAfterCancellationIsClosedExactlyOnce() {
    var result = SettableFuture.<ValuePublication>create();
    // Models an already-running producer whose cancellation loses to completion.
    var uncancellable =
        new ForwardingListenableFuture.SimpleForwardingListenableFuture<ValuePublication>(result) {
          @Override
          public boolean cancel(boolean interrupt) {
            return false;
          }
        };
    var reference = new Reference();
    var publication = new Publication(reference);
    var pending =
        new PendingValuePublication(
            mock(SkyFunctionEnvironment.class), mock(NodeEntry.class), reference, uncancellable);
    pending.close();
    assertThat(publication.closeCalls.get()).isEqualTo(0);
    result.set(publication);
    pending.close();
    assertThat(publication.closeCalls.get()).isEqualTo(1);
    assertThat(publication.installed.get()).isFalse();
  }

  @Test
  public void missingPublicationResultDoesNotThrowAgainDuringCleanup() {
    var pending =
        new PendingValuePublication(
            mock(SkyFunctionEnvironment.class),
            mock(NodeEntry.class),
            new Reference(),
            Futures.immediateFuture(null));
    pending.close();
    pending.close();
  }

  @Test
  public void retirementAttemptsEveryOwnerAndLeaseAndRetainsOnlyFailedCloses() {
    var retirement = new ValueLeaseRetirement();
    var context = context(retirement);
    var failed = new Reference();
    failed.failClose.set(true);
    var secondFailure = new Reference();
    secondFailure.failClose.set(true);
    var sibling = new Reference();
    var otherOwner = new Reference();
    var owner = context.valueLeases(KEY);
    owner.put(failed, failed.acquireResident());
    owner.put(secondFailure, secondFailure.acquireResident());
    owner.put(sibling, sibling.acquireResident());
    context.valueLeases(GraphTester.skyKey("other")).put(otherOwner, otherOwner.acquireResident());

    var failure = assertThrows(IllegalStateException.class, context::releaseAllValueLeases);
    assertThat(failure).hasMessageThat().contains("retirement");
    assertThat(containsFailure(failure, failed.closeFailure)).isTrue();
    assertThat(containsFailure(failure, secondFailure.closeFailure)).isTrue();
    assertThat(failed.readers.get()).isEqualTo(1);
    assertThat(sibling.readers.get()).isEqualTo(0);
    assertThat(otherOwner.readers.get()).isEqualTo(0);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    assertThat(context.existingValueLeases(KEY)).isNull();

    for (int i = 0; i < 3; i++) {
      assertThrows(IllegalStateException.class, retirement::retryAll);
      assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    }
    assertThat(sibling.closeCalls.get()).isEqualTo(1);
    assertThat(otherOwner.closeCalls.get()).isEqualTo(1);
    failed.failClose.set(false);
    secondFailure.failClose.set(false);
    retirement.retryAll();
    assertThat(failed.readers.get()).isEqualTo(0);
    assertThat(secondFailure.readers.get()).isEqualTo(0);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
  }

  @Test
  public void failedPublicationCloseRemainsRetryableAndDoesNotSkipLeaseSiblings() {
    var retirement = new ValueLeaseRetirement();
    var context = context(retirement);
    var reference = new Reference();
    var publication = new Publication(reference);
    publication.failClose.set(true);
    var failed = new Reference();
    failed.failClose.set(true);
    var owner = context.valueLeases(KEY);
    owner.put(reference, reference.acquireResident());
    owner.put(failed, failed.acquireResident());
    var pending =
        new PendingValuePublication(
            mock(SkyFunctionEnvironment.class),
            mock(NodeEntry.class),
            reference,
            Futures.immediateFuture(publication));
    owner.setPublication(pending);
    var failure =
        assertThrows(IllegalStateException.class, () -> context.releaseValueLeases(KEY, owner));
    assertThat(containsFailure(failure, publication.closeFailure)).isTrue();
    assertThat(containsFailure(failure, failed.closeFailure)).isTrue();
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(pending.isTerminal()).isFalse();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    publication.failClose.set(false);
    failed.failClose.set(false);
    retirement.retryAll();
    assertThat(publication.closeCalls.get()).isEqualTo(2);
    assertThat(failed.readers.get()).isEqualTo(0);
    assertThat(pending.isTerminal()).isTrue();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
  }

  @Test
  public void latePublicationCloseFailureIsReportedAndRetainedUntilRetry() {
    var retirement = new ValueLeaseRetirement();
    var context = context(retirement);
    var reported = new AtomicInteger();
    retirement.setFailureReporter(unused -> reported.incrementAndGet());
    var future = SettableFuture.<ValuePublication>create();
    var uncancellable =
        new ForwardingListenableFuture.SimpleForwardingListenableFuture<ValuePublication>(future) {
          @Override
          public boolean cancel(boolean interrupt) {
            return false;
          }
        };
    var reference = new Reference();
    var publication = new Publication(reference);
    publication.failClose.set(true);
    ValueLeaseOwner owner = context.valueLeases(KEY);
    owner.put(reference, reference.acquireResident());
    owner.setPublication(
        new PendingValuePublication(
            mock(SkyFunctionEnvironment.class), mock(NodeEntry.class), reference, uncancellable));
    assertThrows(IllegalStateException.class, context::releaseAllValueLeases);
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    future.set(publication);
    assertThat(reported.get()).isEqualTo(1);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    publication.failClose.set(false);
    // Even a successful retry must surface the earlier listener failure once.
    assertThrows(IllegalStateException.class, retirement::retryAll);
    assertThat(publication.closeCalls.get()).isEqualTo(2);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
    retirement.retryAll();
  }

  @Test
  public void lateSuccessfulPublicationRetiresItsOwnerWithoutAnotherEvaluation() {
    var retirement = new ValueLeaseRetirement();
    var context = context(retirement);
    var future = SettableFuture.<ValuePublication>create();
    var uncancellable =
        new ForwardingListenableFuture.SimpleForwardingListenableFuture<ValuePublication>(future) {
          @Override
          public boolean cancel(boolean interrupt) {
            return false;
          }
        };
    var reference = new Reference();
    var publication = new Publication(reference);
    context
        .valueLeases(KEY)
        .setPublication(
            new PendingValuePublication(
                mock(SkyFunctionEnvironment.class),
                mock(NodeEntry.class),
                reference,
                uncancellable));
    assertThrows(IllegalStateException.class, context::releaseAllValueLeases);
    future.set(publication);
    assertThat(publication.closeCalls.get()).isEqualTo(1);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void permanentLeaseFailureBlocksNewEvaluationAndSuccessfulRetryAllowsAdmission()
      throws Exception {
    var failed = new Reference();
    failed.failClose.set(true);
    var sibling = new Reference();
    var child = GraphTester.skyKey("sibling");
    var next = GraphTester.skyKey("next");
    var nextCalls = new AtomicInteger();
    var evaluator =
        memoizingEvaluator(
            (key, env) -> {
              if (key.equals(child)) {
                return sibling;
              }
              if (key.equals(next)) {
                nextCalls.incrementAndGet();
                return new StringValue("next");
              }
              if (env.getValue(child) == null) {
                return null;
              }
              return failed;
            },
            new EvaluationProgressReceiver() {});
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(2)
            .setEventHandler(new StoredEventHandler())
            .build();
    assertThrows(RuntimeException.class, () -> evaluator.evaluate(List.of(KEY), context));
    assertThat(sibling.readers.get()).isEqualTo(0);
    assertThat(failed.readers.get()).isEqualTo(1);
    for (int i = 0; i < 3; i++) {
      var failure =
          assertThrows(
              IllegalStateException.class, () -> evaluator.evaluate(List.of(next), context));
      assertThat(failure).hasMessageThat().contains("retirement");
      assertThat(nextCalls.get()).isEqualTo(0);
      assertThat(failed.readers.get()).isEqualTo(1);
    }
    failed.failClose.set(false);
    assertThat(evaluator.evaluate(List.of(next), context).get(next))
        .isEqualTo(new StringValue("next"));
    assertThat(nextCalls.get()).isEqualTo(1);
    assertThat(failed.readers.get()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void observerFailureRemainsPrimaryWhenDetachedLeaseCleanupAlsoFails() throws Exception {
    var reference = new Reference();
    reference.failClose.set(true);
    var observer = new IllegalStateException("observer remains primary");
    var evaluator =
        memoizingEvaluator(
            (key, env) -> reference,
            new EvaluationProgressReceiver() {
              @Override
              public void evaluated(
                  SkyKey key,
                  EvaluationState state,
                  SkyValue value,
                  ErrorInfo error,
                  GroupedDeps dependencies) {
                if (key.equals(KEY) && value != null) {
                  throw observer;
                }
              }
            });
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(2)
            .setEventHandler(new StoredEventHandler())
            .build();
    RuntimeException thrown =
        assertThrows(RuntimeException.class, () -> evaluator.evaluate(List.of(KEY), context));
    assertThat(containsFailure(thrown, observer)).isTrue();
    // Commit cleanup fails first. After workers quiesce, evaluation teardown retries the same
    // retained pin and fails independently; both attempts must remain attached to the observer.
    assertThat(reference.closeCalls.get()).isEqualTo(2);
    assertThat(observer.getSuppressed()).hasLength(2);
    for (Throwable cleanup : observer.getSuppressed()) {
      assertThat(cleanup).hasMessageThat().contains("retirement");
      assertThat(containsFailure(cleanup, reference.closeFailure)).isTrue();
    }
    assertThat(reference.readers.get()).isEqualTo(1);
    reference.failClose.set(false);
    // Empty evaluation is still an admission boundary and drains the retained failed pin.
    assertThat(evaluator.evaluate(List.of(), context).hasError()).isFalse();
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(reference.closeCalls.get()).isEqualTo(3);
  }

  @Test(timeout = 60000)
  public void discardKeepsFailedOwnersAndPoolsUntilRetryThenPermanentlyFencesEvaluation()
      throws Exception {
    var reference = new Reference();
    reference.failClose.set(true);
    var poolCleanups = new AtomicInteger();
    var backend =
        new InMemoryGraphImpl() {
          @Override
          public void cleanupInterningPools() {
            poolCleanups.incrementAndGet();
            super.cleanupInterningPools();
          }
        };
    var evaluator =
        memoizingEvaluator((key, env) -> reference, new EvaluationProgressReceiver() {});
    replaceGraph(evaluator, backend);
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(2)
            .setEventHandler(new StoredEventHandler())
            .build();
    assertThrows(RuntimeException.class, () -> evaluator.evaluate(List.of(KEY), context));
    var retainedNode = backend.getIfPresent(KEY);
    for (int i = 0; i < 3; i++) {
      assertThrows(IllegalStateException.class, evaluator::prepareForDiscard);
      assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
      assertThat(backend.getIfPresent(KEY)).isSameInstanceAs(retainedNode);
      assertThat(reference.readers.get()).isEqualTo(1);
      assertThat(poolCleanups.get()).isEqualTo(0);
    }
    reference.failClose.set(false);
    evaluator.prepareForDiscard();
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(poolCleanups.get()).isEqualTo(0);
    assertThat(backend.getIfPresent(KEY)).isSameInstanceAs(retainedNode);
    assertThat(
            assertThrows(IllegalStateException.class, () -> evaluator.evaluate(List.of(), context)))
        .hasMessageThat()
        .contains("retiring for graph discard");
    evaluator.cleanupInterningPools();
    evaluator.cleanupInterningPools();
    assertThat(poolCleanups.get()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void discardDuringActiveEvaluationIsRejectedWithoutChangingAdmissionState()
      throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var evaluator =
        memoizingEvaluator(
            (key, env) -> {
              entered.countDown();
              assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
              return new StringValue("ready");
            },
            new EvaluationProgressReceiver() {});
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(2)
            .setEventHandler(new StoredEventHandler())
            .build();
    try (var worker = Executors.newSingleThreadExecutor()) {
      var running = worker.submit(() -> evaluator.evaluate(List.of(KEY), context));
      try {
        assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(assertThrows(IllegalStateException.class, evaluator::prepareForDiscard))
            .hasMessageThat()
            .contains("active evaluation");
        assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
      } finally {
        release.countDown();
      }
      assertThat(running.get(30, TimeUnit.SECONDS).get(KEY)).isEqualTo(new StringValue("ready"));
    }
    assertThat(evaluator.evaluate(List.of(KEY), context).get(KEY))
        .isEqualTo(new StringValue("ready"));
    evaluator.prepareForDiscard();
    assertThrows(IllegalStateException.class, () -> evaluator.evaluate(List.of(KEY), context));
    evaluator.cleanupInterningPools();
  }

  @Test(timeout = 60000)
  public void discardRetainsUnfinishedPublicationAfterEvaluationQuiescesUntilLateCleanupSucceeds()
      throws Exception {
    var ready = SettableFuture.<ValuePublication>create();
    var uncancellable =
        new ForwardingListenableFuture.SimpleForwardingListenableFuture<ValuePublication>(ready) {
          @Override
          public boolean cancel(boolean interrupt) {
            return false;
          }
        };
    var reference = new Reference();
    var publication = new Publication(reference);
    publication.failClose.set(true);
    var preparing = new CountDownLatch(1);
    var quiesced = new CountDownLatch(1);
    var poolCleanups = new AtomicInteger();
    var observer = new CompletionObserver();
    var backend =
        new InMemoryGraphImpl() {
          @Override
          public ListenableFuture<? extends ValuePublication> prepareValueForPublication(
              SkyKey key, SkyValueReference value) {
            preparing.countDown();
            return uncancellable;
          }

          @Override
          public void cleanupInterningPools() {
            poolCleanups.incrementAndGet();
            super.cleanupInterningPools();
          }
        };
    var evaluator = memoizingEvaluator((key, env) -> reference, observer);
    replaceGraph(evaluator, backend);
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(2)
            .setEventHandler(new StoredEventHandler())
            .build();
    try (var worker = Executors.newSingleThreadExecutor()) {
      var running =
          worker.submit(
              () -> {
                try {
                  return evaluator.evaluate(List.of(KEY), context);
                } finally {
                  quiesced.countDown();
                }
              });
      assertThat(preparing.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(observer.accepted.get()).isEqualTo(1);
      assertThat(observer.committed.get()).isEqualTo(0);
      running.cancel(true);
      assertThat(quiesced.await(30, TimeUnit.SECONDS)).isTrue();
    }
    assertThrows(IllegalStateException.class, evaluator::prepareForDiscard);
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(poolCleanups.get()).isEqualTo(0);
    ready.set(publication);
    assertThat(publication.closeCalls.get()).isAtLeast(1);
    assertThrows(IllegalStateException.class, evaluator::prepareForDiscard);
    assertThat(poolCleanups.get()).isEqualTo(0);
    publication.failClose.set(false);
    // The previous explicit attempt already delivered both the late failure and its failed retry.
    // Once cleanup succeeds there is no unreported failure to repeat at this admission fence.
    evaluator.prepareForDiscard();
    evaluator.cleanupInterningPools();
    assertThat(poolCleanups.get()).isEqualTo(1);
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(publication.installed.get()).isFalse();
    assertThat(observer.accepted.get()).isEqualTo(1);
    assertThat(observer.committed.get()).isEqualTo(0);
  }

  private static final class CompletionObserver implements EvaluationProgressReceiver {
    final AtomicInteger accepted = new AtomicInteger();
    final AtomicInteger committed = new AtomicInteger();

    @Override
    public void computedResult(SkyKey key) {
      if (key.equals(KEY)) {
        accepted.incrementAndGet();
      }
    }

    @Override
    public void evaluated(
        SkyKey key,
        EvaluationState state,
        SkyValue value,
        ErrorInfo error,
        GroupedDeps dependencies) {
      if (key.equals(KEY) && state.succeeded() && dependencies != null) {
        committed.incrementAndGet();
      }
    }
  }

  @Test
  public void resultLeaseCloseFailureIsRetainedForTheSameAdmissionFence() {
    var retirement = new ValueLeaseRetirement();
    var context = context(retirement);
    var reference = new Reference();
    reference.failClose.set(true);
    var lease = reference.acquireResident();
    assertThrows(IllegalStateException.class, () -> context.closeResultLease(lease));
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    assertThrows(IllegalStateException.class, retirement::retryAll);
    reference.failClose.set(false);
    retirement.retryAll();
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void differentOwnersCanCoordinateDuringLeaseAndPublicationClose() throws Exception {
    for (boolean publicationClose : new boolean[] {false, true}) {
      var retirement = new ValueLeaseRetirement();
      var context = context(retirement);
      var otherKey = GraphTester.skyKey("other owner");
      var first = context.valueLeases(KEY);
      var second = context.valueLeases(otherKey);
      var entered = new CountDownLatch(2);
      var firstLease = mock(SkyValueReference.Lease.class);
      var secondLease = mock(SkyValueReference.Lease.class);
      var publication = mock(ValuePublication.class);
      Runnable firstCallback =
          () -> {
            entered.countDown();
            await(entered);
            // Requires the other owner's monitor. Both callbacks must be allowed to proceed.
            second.publication();
          };
      if (publicationClose) {
        doAnswer(
                unused -> {
                  firstCallback.run();
                  return null;
                })
            .when(publication)
            .close();
        first.setPublication(
            new PendingValuePublication(
                mock(SkyFunctionEnvironment.class),
                mock(NodeEntry.class),
                new Reference(),
                Futures.immediateFuture(publication)));
      } else {
        doAnswer(
                unused -> {
                  firstCallback.run();
                  return null;
                })
            .when(firstLease)
            .close();
        first.put(new Reference(), firstLease);
      }
      doAnswer(
              unused -> {
                entered.countDown();
                await(entered);
                first.publication();
                return null;
              })
          .when(secondLease)
          .close();
      second.put(new Reference(), secondLease);
      try (var workers = Executors.newFixedThreadPool(2)) {
        var firstClose = workers.submit(() -> context.releaseValueLeases(KEY, first));
        var secondClose = workers.submit(() -> context.releaseValueLeases(otherKey, second));
        firstClose.get(30, TimeUnit.SECONDS);
        secondClose.get(30, TimeUnit.SECONDS);
      }
      verify(secondLease).close();
      if (publicationClose) {
        verify(publication).close();
      } else {
        verify(firstLease).close();
      }
      assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static boolean containsFailure(Throwable actual, Throwable expected) {
    if (actual == expected) {
      return true;
    }
    if (actual.getCause() != null && containsFailure(actual.getCause(), expected)) {
      return true;
    }
    for (Throwable suppressed : actual.getSuppressed()) {
      if (containsFailure(suppressed, expected)) {
        return true;
      }
    }
    return false;
  }

  private static InMemoryMemoizingEvaluator memoizingEvaluator(
      SkyFunction function, EvaluationProgressReceiver progress) {
    return new InMemoryMemoizingEvaluator(
        ImmutableMap.of(KEY.functionName(), function),
        new SequencedRecordingDifferencer(),
        progress,
        GraphInconsistencyReceiver.THROWING,
        EventFilter.FULL_STORAGE,
        new EmittedEventState(),
        true,
        false);
  }

  private static void replaceGraph(InMemoryMemoizingEvaluator evaluator, InMemoryGraph graph) {
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph unused) {
            return graph;
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph unused) {
            return graph;
          }
        });
  }

  @Test(timeout = 60000)
  public void resetCannotCrossValidatedWakeAndOldWakeCannotSignalReplacementGeneration()
      throws Exception {
    var context = context();
    var owner = context.valueLeases(KEY);
    var entry = mock(NodeEntry.class);
    var checked = new CountDownLatch(1);
    var finishSignal = new CountDownLatch(1);
    var resetting = new CountDownLatch(1);
    when(entry.getVersion())
        .thenAnswer(
            unused -> {
              checked.countDown();
              assertThat(finishSignal.await(30, TimeUnit.SECONDS)).isTrue();
              return IntVersion.of(1);
            });
    when(entry.signalDep(any(), isNull())).thenReturn(true);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var signal = workers.submit(() -> context.signalValuePublication(KEY, entry, owner));
      assertThat(checked.await(30, TimeUnit.SECONDS)).isTrue();
      var reset =
          workers.submit(
              () -> {
                resetting.countDown();
                context.releaseValueLeases(KEY, owner);
                return context.valueLeases(KEY);
              });
      try {
        assertThat(resetting.await(30, TimeUnit.SECONDS)).isTrue();
        assertThrows(TimeoutException.class, () -> reset.get(100, TimeUnit.MILLISECONDS));
      } finally {
        finishSignal.countDown();
      }
      signal.get(30, TimeUnit.SECONDS);
      assertThat(reset.get(30, TimeUnit.SECONDS)).isNotSameInstanceAs(owner);
      context.signalValuePublication(KEY, entry, owner);
      verify(entry, times(1)).signalDep(any(), isNull());
    }
  }

  @Test(timeout = 60000)
  public void rewindAndPublicationValidationCommitAreMutuallyExclusive() throws Exception {
    var context = context();
    long epoch = context.publicationRewindEpoch();
    assertThat(context.lockPublicationAfterRewinding(epoch)).isTrue();
    var writerStarted = new CountDownLatch(1);
    var mutationStarted = new CountDownLatch(1);
    var finishMutation = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var rewind =
          workers.submit(
              () -> {
                writerStarted.countDown();
                context.beginPublicationRewind();
                try {
                  mutationStarted.countDown();
                  assertThat(finishMutation.await(30, TimeUnit.SECONDS)).isTrue();
                } finally {
                  context.endPublicationRewind();
                }
                return null;
              });
      try {
        assertThat(writerStarted.await(30, TimeUnit.SECONDS)).isTrue();
        assertThrows(TimeoutException.class, () -> rewind.get(100, TimeUnit.MILLISECONDS));
        assertThat(mutationStarted.getCount()).isEqualTo(1);
      } finally {
        context.unlockPublication();
      }
      assertThat(mutationStarted.await(30, TimeUnit.SECONDS)).isTrue();
      var readerStarted = new CountDownLatch(1);
      var next =
          workers.submit(
              () -> {
                readerStarted.countDown();
                boolean accepted = context.lockPublicationAfterRewinding(epoch);
                if (accepted) {
                  context.unlockPublication();
                }
                return accepted;
              });
      try {
        assertThat(readerStarted.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(next.get(30, TimeUnit.SECONDS)).isFalse();
      } finally {
        finishMutation.countDown();
      }
      rewind.get(30, TimeUnit.SECONDS);
      assertThat(next.get(30, TimeUnit.SECONDS)).isFalse();
    } finally {
      finishMutation.countDown();
    }
  }

  @Test
  public void delayedWakeFailureIsDeliveredToExecutorInsteadOfHiddenInFuture() throws Exception {
    var executor = mock(QuiescingExecutor.class);
    var visitor =
        new NodeEntryVisitor(
            executor,
            mock(InflightTrackingProgressReceiver.class),
            (key, started) -> () -> {},
            Caffeine.newBuilder().build());
    var ready = SettableFuture.<Void>create();
    var failure = new IllegalStateException("injected graph signal failure");
    visitor.registerValuePublication(
        ready,
        () -> {
          throw failure;
        });
    ready.set(null);
    var task = ArgumentCaptor.forClass(Runnable.class);
    verify(executor).execute(task.capture());
    assertThat(assertThrows(IllegalStateException.class, () -> task.getValue().run()))
        .isSameInstanceAs(failure);
    assertThat(visitor.getCrashes()).containsExactly(failure);
    assertThat(visitor.shouldPreventNewEvaluations()).isTrue();
  }

  @Test(timeout = 60000)
  public void nativeRewindsCanCoordinateConcurrentlyWhilePublicationIsExcluded() throws Exception {
    var context = context();
    long epoch = context.publicationRewindEpoch();
    var bothMutating = new CountDownLatch(2);
    try (var workers = Executors.newFixedThreadPool(2)) {
      java.util.concurrent.Callable<Void> rewind =
          () -> {
            context.beginPublicationRewind();
            try {
              bothMutating.countDown();
              assertThat(bothMutating.await(30, TimeUnit.SECONDS)).isTrue();
            } finally {
              context.endPublicationRewind();
            }
            return null;
          };
      var first = workers.submit(rewind);
      var second = workers.submit(rewind);
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);
    }
    assertThat(context.publicationRewindEpoch()).isEqualTo(epoch + 4);
    assertThat(context.lockPublicationAfterRewinding(epoch)).isFalse();
  }

  @Test(timeout = 60000)
  public void waitingRewindDoesNotPreventSecondPublicationFromJoiningActivePublication()
      throws Exception {
    var context = context();
    long epoch = context.publicationRewindEpoch();
    assertThat(context.lockPublicationAfterRewinding(epoch)).isTrue();
    var waiting = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var rewind =
          workers.submit(
              () -> {
                waiting.countDown();
                context.beginPublicationRewind();
                context.endPublicationRewind();
                return null;
              });
      try {
        assertThat(waiting.await(30, TimeUnit.SECONDS)).isTrue();
        assertThrows(TimeoutException.class, () -> rewind.get(100, TimeUnit.MILLISECONDS));
        var second =
            workers.submit(
                () -> {
                  boolean acquired = context.lockPublicationAfterRewinding(epoch);
                  if (acquired) {
                    context.unlockPublication();
                  }
                  return acquired;
                });
        assertThat(second.get(30, TimeUnit.SECONDS)).isTrue();
        assertThat(rewind.isDone()).isFalse();
      } finally {
        context.unlockPublication();
      }
      rewind.get(30, TimeUnit.SECONDS);
    }
  }

  @Test(timeout = 60000)
  public void publicationAttemptBetweenTwoRewindsDoesNotQueueOrExcludeSecondRewind()
      throws Exception {
    var context = context();
    long epoch = context.publicationRewindEpoch();
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(3)) {
      var first =
          workers.submit(
              () -> {
                context.beginPublicationRewind();
                try {
                  started.countDown();
                  assertThat(finish.await(30, TimeUnit.SECONDS)).isTrue();
                } finally {
                  context.endPublicationRewind();
                }
                return null;
              });
      try {
        assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
        var publication = workers.submit(() -> context.lockPublicationAfterRewinding(epoch));
        assertThat(publication.get(30, TimeUnit.SECONDS)).isFalse();
        var second =
            workers.submit(
                () -> {
                  context.beginPublicationRewind();
                  context.endPublicationRewind();
                  return null;
                });
        second.get(30, TimeUnit.SECONDS);
        assertThat(first.isDone()).isFalse();
      } finally {
        finish.countDown();
      }
      first.get(30, TimeUnit.SECONDS);
    }
  }

  @Test(timeout = 60000)
  public void replayObserverCanWaitForNativeResetWithoutHoldingPublicationGate() throws Exception {
    assertObserverOutsideMutationGate(true);
  }

  @Test(timeout = 60000)
  public void progressObserverCanWaitForNativeResetWithoutHoldingPublicationGate()
      throws Exception {
    assertObserverOutsideMutationGate(false);
  }

  private static void assertObserverOutsideMutationGate(boolean eventObserver) throws Exception {
    SkyKey rewinder = GraphTester.skyKey("rewinder");
    var start = SettableFuture.<Void>create();
    var completed = new CountDownLatch(1);
    var resetCalls = new AtomicInteger();
    var producerCalls = new AtomicInteger();
    var observed = new AtomicInteger();
    Runnable observer =
        () -> {
          observed.incrementAndGet();
          start.set(null);
          try {
            assertThat(completed.await(30, TimeUnit.SECONDS)).isTrue();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
          }
        };
    var reference = new Reference();
    var publication = new Publication(reference);
    var post = new ReplayablePost("outside mutation gate");
    var events =
        new StoredEventHandler() {
          @Override
          public void post(Postable event) {
            super.post(event);
            if (eventObserver && event.equals(post)) {
              observer.run();
            }
          }
        };
    var backend =
        new InMemoryGraphImpl() {
          @Override
          public ListenableFuture<? extends ValuePublication> prepareValueForPublication(
              SkyKey key, SkyValueReference value) {
            return Futures.immediateFuture(publication);
          }
        };
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(
                KEY.functionName(),
                (key, env) -> {
                  if (key.equals(KEY)) {
                    producerCalls.incrementAndGet();
                    env.getListener().post(post);
                    return reference;
                  }
                  env.dependOnFuture(start);
                  if (env.valuesMissing()) {
                    return null;
                  }
                  if (resetCalls.incrementAndGet() == 1) {
                    return SkyFunction.Reset.selfOnly(rewinder);
                  }
                  completed.countDown();
                  return new StringValue("reset completed");
                }),
            new SequencedRecordingDifferencer(),
            new EvaluationProgressReceiver() {
              @Override
              public void evaluated(
                  SkyKey key,
                  EvaluationState state,
                  SkyValue value,
                  ErrorInfo error,
                  GroupedDeps deps) {
                if (!eventObserver && key.equals(KEY) && value != null) {
                  observer.run();
                }
              }
            },
            (key, others, inconsistency) -> {
              assertThat(key).isEqualTo(rewinder);
              assertThat(inconsistency.name()).isEqualTo("RESET_REQUESTED");
            },
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            true,
            false);
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph unused) {
            return backend;
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph unused) {
            return backend;
          }
        });
    var context = EvaluationContext.newBuilder().setParallelism(4).setEventHandler(events).build();
    var result = evaluator.evaluate(List.of(KEY, rewinder), context);
    assertThat(result.hasError()).isFalse();
    assertThat(result.get(KEY)).isSameInstanceAs(reference.value);
    assertThat(producerCalls.get()).isEqualTo(1);
    assertThat(resetCalls.get()).isEqualTo(2);
    assertThat(observed.get()).isEqualTo(1);
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(publication.closeCalls.get()).isEqualTo(1);
  }

  private static ParallelEvaluatorContext context() {
    return context(new ValueLeaseRetirement());
  }

  private static ParallelEvaluatorContext context(ValueLeaseRetirement retirement) {
    return new ParallelEvaluatorContext(
        new InMemoryGraphImpl(),
        IntVersion.of(1),
        Version.minimal(),
        ImmutableMap.of(),
        new StoredEventHandler(),
        new EmittedEventState(),
        mock(InflightTrackingProgressReceiver.class),
        EventFilter.FULL_STORAGE,
        ErrorInfoManager.UseChildErrorInfoIfNecessary.INSTANCE,
        GraphInconsistencyReceiver.THROWING,
        null,
        () -> mock(NodeEntryVisitor.class),
        Caffeine.newBuilder().build(),
        unused -> false,
        retirement);
  }

  private record ReplayablePost(String message) implements Postable {
    @Override
    public boolean storeForReplay() {
      return true;
    }
  }

  private static final class Reference implements SkyValueReference {
    final StringValue value = new StringValue("native payload");
    final AtomicInteger readers = new AtomicInteger();
    final AtomicInteger closeCalls = new AtomicInteger();
    final AtomicBoolean failClose = new AtomicBoolean();
    final IllegalStateException closeFailure =
        new IllegalStateException("injected nonterminal lease close failure");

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
          closeCalls.incrementAndGet();
          if (failClose.get()) {
            throw closeFailure;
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

  private static final class Publication implements ValuePublication, SkyValueReference {
    final Reference original;
    final AtomicBoolean installed = new AtomicBoolean();
    final AtomicInteger closeCalls = new AtomicInteger();
    final AtomicBoolean failClose = new AtomicBoolean();
    final IllegalStateException closeFailure =
        new IllegalStateException("injected nonterminal publication close failure");

    Publication(Reference original) {
      this.original = original;
    }

    @Override
    public SkyValueReference value() {
      return this;
    }

    @Override
    public Lease acquireResident() {
      return original.acquireResident();
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return original.requestResident();
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      installed.set(true);
    }

    @Override
    public void close() {
      closeCalls.incrementAndGet();
      if (failClose.get()) {
        throw closeFailure;
      }
    }
  }
}
