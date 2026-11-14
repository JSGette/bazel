// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.skyframe.ParallelEvaluatorContext.ValueLeaseOwner;
import com.google.devtools.build.skyframe.ParallelEvaluatorContext.ValueLeaseRetirement;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Consumer read scopes survive restarts and asynchronous, interrupted or failed retirement. */
@RunWith(JUnit4.class)
public final class ValueReadScopeTest {
  private record Value(int number) implements SkyValue {}

  @Test
  public void directOwnedHandoffKeepsItsExactScopeAndRetriesFailedLeaseRetirement()
      throws Exception {
    var reference = new Reference();
    reference.newScopesResident = true;
    reference.newScopesAutoRetire = true;
    var lease = reference.acquireBlocking();
    Scope scope = reference.scopes.getFirst();
    assertThat(lease.value()).isSameInstanceAs(scope.payload);
    assertThat(scope.readers.get()).isEqualTo(1);
    assertThat(scope.closeRequested).isFalse();
    scope.failLease = true;
    assertThrows(IllegalStateException.class, lease::close);
    assertThat(scope.readers.get()).isEqualTo(1);
    assertThat(scope.retired.isDone()).isFalse();
    scope.failLease = false;
    lease.close();
    assertThat(scope.readers.get()).isEqualTo(0);
    assertThat(scope.retired.isDone()).isTrue();
    assertThrows(AssertionError.class, lease::value);
  }

  @Test
  public void directOwnedHandoffInterruptionRetiresOnlyItsOwnScope() throws Exception {
    var reference = new Reference();
    reference.newScopesResident = true;
    reference.newScopesAutoRetire = true;
    try {
      Thread.currentThread().interrupt();
      assertThrows(InterruptedException.class, reference::acquireBlocking);
      assertThat(Thread.currentThread().isInterrupted()).isFalse();
      var interrupted = reference.scopes.getFirst();
      assertThat(interrupted.closeRequested).isTrue();
      assertThat(interrupted.readers.get()).isEqualTo(0);
      try (var next = reference.acquireBlocking()) {
        assertThat(next.value()).isSameInstanceAs(reference.scopes.getLast().payload);
        assertThat(reference.scopes.getLast()).isNotSameInstanceAs(interrupted);
        assertThat(reference.scopes.getLast().closeRequested).isFalse();
      }
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void compatibilityReadWaitsForItsOwnScopeAndPreservesInterrupt() throws Exception {
    var reference = new Reference();
    var worker = Executors.newSingleThreadExecutor();
    try {
      var result =
          worker.submit(
              () -> {
                Thread.currentThread().interrupt();
                try {
                  SkyValue value = reference.readBlocking();
                  assertThat(Thread.currentThread().isInterrupted()).isTrue();
                  return value;
                } finally {
                  Thread.interrupted();
                }
              });
      assertThat(reference.opened.await(5, TimeUnit.SECONDS)).isTrue();
      Scope scope = reference.scopes.getFirst();
      scope.resident = true;
      scope.ready.set(null);
      assertThat(scope.closing.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(result.isDone()).isFalse();
      assertThat(scope.readers.get()).isEqualTo(0);
      scope.retired.set(null);
      assertThat(result.get(5, TimeUnit.SECONDS)).isSameInstanceAs(scope.payload);
      assertThat(reference.scopes).hasSize(1);
      assertThat(scope.closeCalls.get()).isEqualTo(1);
    } finally {
      for (Scope scope : reference.scopes) {
        scope.ready.set(null);
        scope.retired.set(null);
      }
      worker.shutdownNow();
      assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  public void compatibilityFailureStartsCleanupWithoutWaitingBehindFailedLease() throws Exception {
    var reference =
        new Reference() {
          @Override
          public ReadScope openReadScope() {
            Scope scope = (Scope) super.openReadScope();
            scope.resident = true;
            scope.failLease = true;
            return scope;
          }
        };
    var worker = Executors.newSingleThreadExecutor();
    try {
      var result =
          worker.submit(() -> assertThrows(IllegalStateException.class, reference::readBlocking));
      assertThat(result.get(5, TimeUnit.SECONDS)).hasMessageThat().contains("decoded lease close");
      Scope scope = reference.scopes.getFirst();
      assertThat(scope.closeRequested).isTrue();
      assertThat(scope.readers.get()).isEqualTo(1);
      assertThat(scope.retired.isDone()).isFalse();
      assertThat(scope.ready.isCancelled()).isFalse();
    } finally {
      worker.shutdownNow();
      assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  public void compatibilityReadKeepsPrimaryAndTerminalCleanupFailure() {
    var reference =
        new Reference() {
          @Override
          public ReadScope openReadScope() {
            Scope scope = (Scope) super.openReadScope();
            scope.ready.setException(new IOException("Missing retained page"));
            scope.failClose = true;
            return scope;
          }
        };
    var failure =
        assertThrows(SkyValueReference.UnavailableException.class, reference::readBlocking);
    assertThat(failure).hasCauseThat().hasMessageThat().contains("Missing retained page");
    assertThat(failure.getSuppressed()).hasLength(1);
    assertThat(failure.getSuppressed()[0]).hasCauseThat().hasMessageThat().contains("scope close");
    assertThat(reference.scopes.getFirst().closeCalls.get()).isEqualTo(1);
  }

  @Test
  public void walkableConsumersOwnIndependentScopesAndCloseWithoutWaiting() throws Exception {
    var reference = new Reference();
    reference.newScopesResident = true;
    WalkableGraph walkable = walkable(reference);
    SkyValueReference.Lease first =
        walkable.acquireValue(GraphTester.skyKey("compatibility-scope"));
    SkyValueReference.Lease second =
        walkable.acquireValue(GraphTester.skyKey("compatibility-scope"));
    Scope firstScope = reference.scopes.getFirst();
    Scope secondScope = reference.scopes.getLast();
    first.close();
    assertThat(firstScope.closeRequested).isTrue();
    assertThat(firstScope.readers.get()).isEqualTo(0);
    assertThat(firstScope.retired.isDone()).isFalse();
    assertThat(secondScope.closeRequested).isFalse();
    assertThat(second.value()).isSameInstanceAs(secondScope.payload);
    second.close();
    assertThat(secondScope.readers.get()).isEqualTo(0);
    firstScope.retired.set(null);
    secondScope.retired.set(null);
    first.close();
    second.close();
    assertThat(reference.scopes).hasSize(2);
  }

  @Test
  public void walkableFailedLeaseAndScopeClosePreserveBothFailuresAndRetryExactLease()
      throws Exception {
    var reference = new Reference();
    reference.newScopesResident = true;
    reference.newScopesAutoRetire = true;
    var lease = walkable(reference).acquireValue(GraphTester.skyKey("compatibility-scope"));
    Scope scope = reference.scopes.getFirst();
    scope.failLease = true;
    scope.failClose = true;
    var failure = assertThrows(IllegalStateException.class, lease::close);
    assertThat(failure.getSuppressed()).hasLength(1);
    assertThat(scope.readers.get()).isEqualTo(1);
    scope.failLease = false;
    scope.failClose = false;
    lease.close();
    assertThat(scope.readers.get()).isEqualTo(0);
    assertThat(scope.retired.isDone()).isTrue();
    assertThat(reference.scopes).hasSize(1);
  }

  @Test
  public void walkableInterruptedHydrationRetiresScopeWithoutCancellingProducer() throws Exception {
    var reference = new Reference();
    WalkableGraph walkable = walkable(reference);
    var finished = SettableFuture.<Throwable>create();
    Thread worker =
        new Thread(
            () -> {
              try {
                walkable.acquireValue(GraphTester.skyKey("compatibility-scope"));
                finished.set(new AssertionError("Cold lookup unexpectedly completed"));
              } catch (Throwable failure) {
                finished.set(failure);
              }
            });
    worker.start();
    try {
      assertThat(reference.opened.await(5, TimeUnit.SECONDS)).isTrue();
      worker.interrupt();
      assertThat(finished.get(5, TimeUnit.SECONDS)).isInstanceOf(InterruptedException.class);
      Scope scope = reference.scopes.getFirst();
      assertThat(scope.closeRequested).isTrue();
      assertThat(scope.ready.isCancelled()).isFalse();
      assertThat(scope.retired.isCancelled()).isFalse();
      assertThat(scope.readers.get()).isEqualTo(0);
      scope.ready.set(null);
      scope.retired.set(null);
    } finally {
      worker.interrupt();
      worker.join(TimeUnit.SECONDS.toMillis(5));
      assertThat(worker.isAlive()).isFalse();
    }
  }

  @Test
  public void walkableInterruptedAfterAcquireKeepsInterruptionPrimaryIfLeaseCloseFails()
      throws Exception {
    var reference =
        new Reference() {
          @Override
          public ReadScope openReadScope() {
            Scope scope = (Scope) super.openReadScope();
            scope.resident = true;
            scope.failLease = true;
            scope.interruptOnAcquire = true;
            return scope;
          }
        };
    WalkableGraph walkable = walkable(reference);
    try {
      var failure =
          assertThrows(
              InterruptedException.class,
              () -> walkable.acquireValue(GraphTester.skyKey("compatibility-scope")));
      assertThat(failure.getSuppressed()).hasLength(1);
      assertThat(failure.getSuppressed()[0]).hasMessageThat().contains("decoded lease close");
      assertThat(reference.scopes.getFirst().closeRequested).isTrue();
      assertThat(reference.scopes.getFirst().closeCalls.get()).isEqualTo(1);
    } finally {
      Thread.interrupted();
    }
  }

  private static WalkableGraph walkable(SkyValueReference reference) throws Exception {
    var graph = new InMemoryGraphImpl();
    SkyKey key = GraphTester.skyKey("compatibility-scope");
    var entry = graph.createIfAbsentBatch(null, QueryableGraph.Reason.OTHER, List.of(key)).get(key);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(reference, IntVersion.of(0), null);
    return new DelegatingWalkableGraph(graph);
  }

  @Test
  public void scopeIsOwnedBeforeAnyDecodedLeaseAndSurvivesRepeatedLookup() throws Exception {
    var retirement = new ValueLeaseRetirement();
    var owner = new ValueLeaseOwner(retirement);
    var reference = new Reference();
    var scope = (Scope) owner.readScope(reference);
    assertThat(owner.readScope(reference)).isSameInstanceAs(scope);
    assertThat(reference.scopes).hasSize(1);
    assertThat(scope.acquireResident()).isNull();
    retirement.closeOwner(owner);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    assertThat(scope.closeCalls.get()).isEqualTo(1);
    assertThat(scope.ready.isCancelled()).isFalse();
    scope.retired.set(null);
    retirement.awaitReadScopes(1, TimeUnit.SECONDS);
    retirement.retryAll();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
  }

  @Test
  public void lateOpenedScopeIsAdoptedAfterOwnerAlreadyRetires() throws Exception {
    var retirement = new ValueLeaseRetirement();
    var owner = new ValueLeaseOwner(retirement);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var reference =
        new Reference() {
          @Override
          public ReadScope openReadScope() {
            entered.countDown();
            try {
              assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException error) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(error);
            }
            return super.openReadScope();
          }
        };
    var worker = Executors.newSingleThreadExecutor();
    try {
      var opening =
          worker.submit(
              () ->
                  assertThrows(
                      SkyValueReference.UnavailableException.class,
                      () -> owner.readScope(reference)));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      retirement.closeOwner(owner);
      assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
      release.countDown();
      opening.get(5, TimeUnit.SECONDS);
      var scope = reference.scopes.getFirst();
      assertThat(scope.closeCalls.get()).isEqualTo(1);
      scope.retired.set(null);
      retirement.retryAll();
      assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
    } finally {
      release.countDown();
      worker.shutdownNow();
      assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  public void failedScopeCloseRetainsExactOwnerAndRetriesWithoutReopening() {
    var retirement = new ValueLeaseRetirement();
    var owner = new ValueLeaseOwner(retirement);
    var reference = new Reference();
    var scope = (Scope) owner.readScope(reference);
    scope.failClose = true;
    assertThrows(IllegalStateException.class, () -> retirement.closeOwner(owner));
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    scope.failClose = false;
    scope.retired.set(null);
    retirement.retryAll();
    assertThat(scope.closeCalls.get()).isEqualTo(2);
    assertThat(reference.scopes).hasSize(1);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
  }

  @Test
  public void priorAsyncFailureIsReportedEvenWhenTheNextCloseAttemptSucceeds() {
    var retirement = new ValueLeaseRetirement();
    var owner = new ValueLeaseOwner(retirement);
    var scope = (Scope) owner.readScope(new Reference());
    retirement.closeOwner(owner);
    scope.retired.setException(new IOException("Late cleanup failure"));
    scope.retired = SettableFuture.create();
    scope.retired.set(null);
    assertThrows(IllegalStateException.class, retirement::requestCleanup);
    assertThat(scope.closeCalls.get()).isEqualTo(2);
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
    retirement.retryAll();
  }

  @Test
  public void failedDecodedLeaseRetainsBothOwnersUntilTheSameLeaseCloses() {
    var retirement = new ValueLeaseRetirement();
    var owner = new ValueLeaseOwner(retirement);
    var reference = new Reference();
    var scope = (Scope) owner.readScope(reference);
    scope.resident = true;
    scope.autoRetire = true;
    scope.failLease = true;
    var lease = scope.acquireResident();
    owner.put(reference, lease);
    assertThrows(IllegalStateException.class, () -> retirement.closeOwner(owner));
    assertThat(scope.readers.get()).isEqualTo(1);
    assertThat(scope.retired.isDone()).isFalse();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    scope.failLease = false;
    retirement.retryAll();
    assertThat(scope.readers.get()).isEqualTo(0);
    assertThat(scope.retired.isDone()).isTrue();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
  }

  @Test
  public void coordinatorDeadlineDoesNotCancelOrLoseOutstandingCleanup() throws Exception {
    var retirement = new ValueLeaseRetirement();
    var owner = new ValueLeaseOwner(retirement);
    var scope = (Scope) owner.readScope(new Reference());
    retirement.closeOwner(owner);
    assertThrows(
        IllegalStateException.class, () -> retirement.awaitReadScopes(0, TimeUnit.NANOSECONDS));
    assertThat(scope.retired.isCancelled()).isFalse();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    scope.retired.set(null);
    retirement.awaitReadScopes(1, TimeUnit.SECONDS);
    retirement.retryAll();
  }

  @Test
  public void interruptedCoordinatorWaitPreservesTheBackendFuture() throws Exception {
    var retirement = new ValueLeaseRetirement();
    var owner = new ValueLeaseOwner(retirement);
    var scope = (Scope) owner.readScope(new Reference());
    retirement.closeOwner(owner);
    Thread.currentThread().interrupt();
    try {
      assertThrows(
          InterruptedException.class, () -> retirement.awaitReadScopes(1, TimeUnit.SECONDS));
    } finally {
      Thread.interrupted();
    }
    assertThat(scope.retired.isCancelled()).isFalse();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(1);
    scope.retired.set(null);
    retirement.retryAll();
  }

  @Test(timeout = 30000)
  public void nativeDependencyRestartsKeepOneScopeAndRootWaitsForItsCleanup() throws Exception {
    SkyKey leaf = GraphTester.skyKey("scoped-leaf");
    SkyKey parent = GraphTester.skyKey("scoped-parent");
    SkyKey helper = GraphTester.skyKey("scoped-helper");
    var graph = new InMemoryGraphImpl();
    var reference = new Reference();
    var entry =
        graph.createIfAbsentBatch(null, QueryableGraph.Reason.OTHER, List.of(leaf)).get(leaf);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(reference, IntVersion.of(0), null);
    var calls = new AtomicInteger();
    var evaluator =
        new InMemoryMemoizingEvaluator(
            Map.of(
                parent.functionName(),
                (SkyFunction)
                    (key, env) -> {
                      if (key.equals(helper)) {
                        var scope = reference.scopes.getFirst();
                        scope.resident = true;
                        scope.autoRetire = true;
                        scope.ready.set(null);
                        return new Value(2);
                      }
                      assertThat(key).isEqualTo(parent);
                      calls.incrementAndGet();
                      SkyValue value = env.getValue(leaf);
                      SkyValue other = env.getValue(helper);
                      if (value == null || other == null) {
                        return null;
                      }
                      assertThat(env.getDependencyValueReference(leaf, value))
                          .isSameInstanceAs(reference);
                      assertThat(reference.scopes).hasSize(1);
                      return new Value(3);
                    }),
            new SequencedRecordingDifferencer(),
            EvaluationProgressReceiver.NULL,
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            graph);
    var context =
        EvaluationContext.newBuilder()
            .setParallelism(1)
            .setEventHandler(new StoredEventHandler())
            .build();
    var caller = Executors.newSingleThreadExecutor();
    try {
      assertThat(evaluator.evaluate(List.of(parent), context).get(parent)).isEqualTo(new Value(3));
      assertThat(calls.get()).isAtLeast(2);
      assertThat(reference.scopes).hasSize(1);
      assertThat(reference.scopes.getFirst().retired.isDone()).isTrue();
      assertThat(entry.isDone()).isTrue();
      assertThat(entry.getVersion()).isEqualTo(IntVersion.of(0));

      // The already-DONE root opens its own scope and the coordinator drains async retirement.
      reference.opened = new CountDownLatch(1);
      var result = caller.submit(() -> evaluator.evaluate(List.of(leaf), context));
      assertThat(reference.opened.await(5, TimeUnit.SECONDS)).isTrue();
      var rootScope = reference.scopes.getLast();
      // Native DONE-root handling reads once for progress and once for the returned result.
      // Each read has its own scope. Let the latter retire immediately, while the first remains
      // pending so this test observes the coordinator's aggregate cleanup fence.
      reference.newScopesResident = true;
      reference.newScopesAutoRetire = true;
      rootScope.resident = true;
      rootScope.ready.set(null);
      assertThat(rootScope.closing.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(result.isDone()).isFalse();
      assertThat(rootScope.readers.get()).isEqualTo(0);
      rootScope.retired.set(null);
      assertThat(result.get(5, TimeUnit.SECONDS).get(leaf)).isEqualTo(new Value(1));
      assertThat(reference.scopes).hasSize(3);
    } finally {
      for (var scope : reference.scopes) {
        scope.ready.set(null);
        scope.retired.set(null);
      }
      caller.shutdownNow();
      assertThat(caller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      evaluator.cleanupInterningPools();
    }
  }

  private static class Reference implements SkyValueReference {
    final CopyOnWriteArrayList<Scope> scopes = new CopyOnWriteArrayList<>();
    volatile CountDownLatch opened = new CountDownLatch(1);
    volatile boolean newScopesResident;
    volatile boolean newScopesAutoRetire;

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    public ReadScope openReadScope() {
      var scope = new Scope();
      scope.resident = newScopesResident;
      scope.autoRetire = newScopesAutoRetire;
      scopes.add(scope);
      opened.countDown();
      return scope;
    }

    @Override
    public Lease acquireResident() {
      throw new AssertionError("Scoped read used the descriptor's borrowed path");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("Scoped hydration used the descriptor's borrowed path");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}
  }

  private static final class Scope implements SkyValueReference.ReadScope {
    final SettableFuture<Void> ready = SettableFuture.create();
    volatile SettableFuture<Void> retired = SettableFuture.create();
    final SkyValue payload = new Value(1);
    final AtomicInteger readers = new AtomicInteger();
    final AtomicInteger closeCalls = new AtomicInteger();
    final CountDownLatch closing = new CountDownLatch(1);
    volatile boolean resident;
    volatile boolean autoRetire;
    volatile boolean failClose;
    volatile boolean failLease;
    volatile boolean interruptOnAcquire;
    volatile boolean closeRequested;

    @Override
    @Nullable
    public SkyValueReference.Lease acquireResident() {
      assertThat(closeRequested).isFalse();
      if (!resident) {
        return null;
      }
      readers.incrementAndGet();
      if (interruptOnAcquire) {
        Thread.currentThread().interrupt();
      }
      return new SkyValueReference.Lease() {
        boolean closed;

        @Override
        public SkyValue value() {
          assertThat(closed).isFalse();
          return payload;
        }

        @Override
        public void close() {
          if (closed) {
            return;
          }
          if (failLease) {
            throw new IllegalStateException("Injected decoded lease close failure");
          }
          closed = true;
          if (readers.decrementAndGet() == 0 && closeRequested && autoRetire) {
            retired.set(null);
          }
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      assertThat(closeRequested).isFalse();
      return Futures.nonCancellationPropagating(ready);
    }

    @Override
    public ListenableFuture<Void> closeAsync() {
      closeCalls.incrementAndGet();
      closeRequested = true;
      closing.countDown();
      if (failClose) {
        return Futures.immediateFailedFuture(new IOException("Injected scope close failure"));
      }
      if (autoRetire && readers.get() == 0) {
        retired.set(null);
      }
      return Futures.nonCancellationPropagating(retired);
    }
  }
}
