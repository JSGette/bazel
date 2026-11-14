// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Independent read-pin ownership, bounded admission, and asynchronous retirement races. */
@RunWith(JUnit4.class)
public final class ExternalValueRestorationRegistryTest {
  private final AtomicLong reserved = new AtomicLong();
  private long maximum = 1L << 20;
  private final ExternalValueRestorationRegistry registry =
      new ExternalValueRestorationRegistry(
          this::reserve, reference -> ((Reference) reference).release());

  private Runnable reserve(long bytes) {
    long total = reserved.addAndGet(bytes);
    if (total > maximum) {
      reserved.addAndGet(-bytes);
      throw new DiskBackedProcessableGraph.CapacityException("injected reservation capacity");
    }
    var returned = new AtomicBoolean();
    return () -> {
      if (returned.compareAndSet(false, true)) {
        reserved.addAndGet(-bytes);
      }
    };
  }

  @After
  public void closeRegistry() throws Exception {
    registry.beginClose();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(registry.isTerminal()).isTrue();
    assertThat(reserved.get()).isEqualTo(0);
  }

  @Test(timeout = 30000)
  public void reusableReferenceRetiresOnlyAfterEveryAdmittedLeaseCloses() throws Exception {
    var reference = new Reference();
    var view = view(reference);
    var first = view.owner().acquireResident();
    var second = view.owner().acquireResident();
    first.close();
    assertThat(reference.releaseCalls.get()).isEqualTo(0);
    var third = view.owner().acquireResident();
    view.owner().close();
    assertThrows(SkyValueReference.UnavailableException.class, view.owner()::acquireResident);
    assertThat(second.value()).isEqualTo(new Value(1));
    assertThat(third.value()).isEqualTo(new Value(1));
    // Ordinary I/O fencing must not deadlock a caller that still owns an old decoded reader.
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    registry.beginClose();
    assertThat(registry.whenIdle().isDone()).isFalse();
    second.close();
    assertThat(reference.releaseCalls.get()).isEqualTo(0);
    third.close();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reference.releaseCalls.get()).isEqualTo(1);
    assertThat(reference.pin.get()).isFalse();
    assertThat(reserved.get()).isEqualTo(0);
  }

  @Test(timeout = 30000)
  public void blockedValueCallPreventsConcurrentLeaseAndIndependentPinRelease() throws Exception {
    var reference = new Reference();
    var entered = new CountDownLatch(1);
    var allow = new CountDownLatch(1);
    reference.valueCall =
        () -> {
          entered.countDown();
          await(allow);
        };
    var view = view(reference);
    var lease = view.owner().acquireResident();
    try (var worker = Executors.newSingleThreadExecutor()) {
      var value = worker.submit(lease::value);
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        view.owner().close();
        registry.beginClose();
        assertThrows(IllegalStateException.class, lease::close);
        assertThat(reference.releaseCalls.get()).isEqualTo(0);
        assertThat(reference.readers.get()).isEqualTo(1);
        assertThrows(ExecutionException.class, () -> registry.whenIdle().get(10, TimeUnit.SECONDS));
      } finally {
        allow.countDown();
      }
      assertThat(value.get(10, TimeUnit.SECONDS)).isEqualTo(new Value(1));
      lease.close();
    }
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reference.pin.get()).isFalse();
  }

  @Test(timeout = 30000)
  public void admittedHydrationSurvivesViewCancellationAndLateRestoreClose() throws Exception {
    var restored = SettableFuture.<SkyValueReference>create();
    var invoked = new CountDownLatch(1);
    var owner = registry.admit(100);
    Object identity = new Object();
    owner.attach(identity);
    var acquisition =
        owner.start(
            () -> {
              assertThat(Thread.holdsLock(registry)).isFalse();
              invoked.countDown();
              return restored;
            });
    assertThat(invoked.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(acquisition.isDone()).isFalse();
    var reference = new Reference();
    var hydration = SettableFuture.<Void>create();
    reference.hydration = hydration;
    var readiness = owner.requestResident();
    readiness.cancel(false);
    owner.close();
    // An ordinary fence must include abandoned backend work before and after acquisition.
    var retiring = registry.whenIdle();
    assertThat(retiring.isDone()).isFalse();
    restored.set(reference);
    acquisition.get(10, TimeUnit.SECONDS);
    assertThat(reference.hydrationInvoked.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(hydration.isCancelled()).isFalse();
    assertThat(retiring.isDone()).isFalse();
    assertThat(registry.whenIdle().isDone()).isFalse();
    assertThat(reference.releaseCalls.get()).isEqualTo(0);
    hydration.set(null);
    retiring.get(10, TimeUnit.SECONDS);
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reference.releaseCalls.get()).isEqualTo(1);
    java.lang.ref.Reference.reachabilityFence(identity);
  }

  @Test(timeout = 30000)
  public void alreadyWaitingFenceReportsFailureAndSuccessfulSiblingReleasesCredit()
      throws Exception {
    var failed = new Reference();
    var gate = SettableFuture.<Void>create();
    failed.releaseResult = gate;
    var first = view(failed);
    var sibling = new Reference();
    var second = view(sibling);
    first.owner().close();
    second.owner().close();
    registry.beginClose();
    var waiting = registry.whenIdle();
    assertThat(failed.releaseInvoked.await(10, TimeUnit.SECONDS)).isTrue();
    gate.setException(new IOException("injected read-pin release failure"));
    assertThat(assertThrows(ExecutionException.class, () -> waiting.get(10, TimeUnit.SECONDS)))
        .hasCauseThat()
        .hasMessageThat()
        .contains("read-pin owner");
    GcFinalization.awaitDone(() -> registry.ownerCountForTesting() == 1);
    assertThat(sibling.pin.get()).isFalse();
    assertThat(registry.ownerCountForTesting()).isEqualTo(1);
    assertThat(reserved.get()).isEqualTo(100);
    assertThat(failed.pin.get()).isTrue();
    failed.releaseResult = Futures.immediateVoidFuture();
    registry.retry();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(failed.releaseCalls.get()).isEqualTo(2);
    assertThat(reserved.get()).isEqualTo(0);
  }

  @Test(timeout = 30000)
  public void failedDecodedLeaseCloseRetainsOwnerAndCanBeRetriedWithoutDroppingPin()
      throws Exception {
    var reference = new Reference();
    var view = view(reference);
    var lease = view.owner().acquireResident();
    reference.failLease.set(true);
    view.owner().close();
    registry.beginClose();
    assertThrows(IllegalStateException.class, lease::close);
    assertThat(reference.readers.get()).isEqualTo(1);
    assertThat(reserved.get()).isEqualTo(228);
    assertThrows(ExecutionException.class, () -> registry.whenIdle().get(10, TimeUnit.SECONDS));
    assertThat(reference.releaseCalls.get()).isEqualTo(0);
    reference.failLease.set(false);
    lease.close();
    lease.close();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reference.releaseCalls.get()).isEqualTo(1);
  }

  @Test(timeout = 30000)
  public void droppedFailedLeaseWrapperRemainsOwnedAndDispatcherCanRetryIt() throws Exception {
    var reference = new Reference();
    var view = view(reference);
    reference.failLease.set(true);
    WeakReference<?> failed = failAndForget(view.owner());
    view.owner().close();
    assertThrows(ExecutionException.class, () -> registry.whenIdle().get(10, TimeUnit.SECONDS));
    assertThat(failed.get()).isNotNull();
    assertThat(reference.readers.get()).isEqualTo(1);
    assertThat(reference.releaseCalls.get()).isEqualTo(0);
    var retryEntered = new CountDownLatch(1);
    var allowRetry = new CountDownLatch(1);
    reference.leaseCloseCall =
        () -> {
          retryEntered.countDown();
          await(allowRetry);
        };
    reference.failLease.set(false);
    registry.retry();
    try {
      assertThat(retryEntered.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(registry.whenIdle().isDone()).isFalse();
    } finally {
      allowRetry.countDown();
    }
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    GcFinalization.awaitClear(failed);
    assertThat(reference.readers.get()).isEqualTo(0);
    assertThat(reference.pin.get()).isFalse();
    assertThat(reserved.get()).isEqualTo(0);
  }

  private static WeakReference<?> failAndForget(ExternalValueRestorationRegistry.Owner owner) {
    var lease = owner.acquireResident();
    assertThrows(IllegalStateException.class, lease::close);
    return new WeakReference<>(lease);
  }

  @Test(timeout = 30000)
  public void collectedViewCannotReleasePinStillUsedByEscapedLease() throws Exception {
    var reference = new Reference();
    var escaped = collectible(reference);
    GcFinalization.awaitClear(escaped.identity());
    registry.collect();
    assertThat(escaped.lease().value()).isEqualTo(new Value(1));
    assertThat(reference.releaseCalls.get()).isEqualTo(0);
    escaped.lease().close();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reference.pin.get()).isFalse();
    assertThat(registry.ownerCountForTesting()).isEqualTo(0);
  }

  @Test(timeout = 30000)
  public void schedulingFailureBeforeFirstDispatcherRetiresCollectedOwner() throws Exception {
    var identity = failSchedulingAndForget();
    GcFinalization.awaitClear(identity);
    GcFinalization.awaitDone(
        () -> {
          registry.collect();
          return registry.ownerCountForTesting() == 0;
        });
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reserved.get()).isEqualTo(0);
    assertThat(registry.isTerminal()).isFalse();
  }

  private WeakReference<?> failSchedulingAndForget() throws Exception {
    var owner = registry.admit(100);
    Object identity = new Object();
    owner.attach(identity);
    owner.schedulingFailed(new IOException("injected graph-chain capacity refusal"));
    assertThat(
            assertThrows(
                ExecutionException.class, () -> owner.requestResident().get(10, TimeUnit.SECONDS)))
        .hasCauseThat()
        .hasMessageThat()
        .contains("graph-chain capacity refusal");
    return new WeakReference<>(identity);
  }

  @Test(timeout = 30000)
  public void liveOwnershipAndReaderReservationsRejectBeforeAnotherNativeAcquisition()
      throws Exception {
    var live = new ArrayList<View>();
    for (int i = 0; i < 32; i++) {
      live.add(view(new Reference()));
    }
    assertThrows(DiskBackedProcessableGraph.CapacityException.class, () -> registry.admit(100));
    assertThat(registry.ownerCountForTesting()).isEqualTo(32);
    assertThat(reserved.get()).isEqualTo(3200);
    maximum = 3200;
    var first = live.getFirst();
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class, first.owner()::acquireResident);
    assertThat(first.reference().acquireCalls.get()).isEqualTo(0);
    assertThat(reserved.get()).isEqualTo(3200);
    live.forEach(view -> view.owner().close());
    registry.beginClose();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reserved.get()).isEqualTo(0);
    java.lang.ref.Reference.reachabilityFence(live);
  }

  @Test(timeout = 30000)
  public void unobservedScopeCloseFailureSurvivesSuccessfulRetryBeforeGraphFence()
      throws Exception {
    var reference = new Reference();
    var view = view(reference);
    var release = SettableFuture.<Void>create();
    reference.releaseResult = release;
    var failedClose = view.owner().closeAsync();
    assertThat(reference.releaseInvoked.await(10, TimeUnit.SECONDS)).isTrue();
    release.setException(new IOException("unobserved asynchronous read-pin release"));
    GcFinalization.awaitDone(failedClose::isDone);
    assertThat(registry.failure()).isNotNull();
    reference.releaseResult = Futures.immediateVoidFuture();
    view.owner().closeAsync().get(10, TimeUnit.SECONDS);
    assertThat(reference.pin.get()).isFalse();
    assertThat(registry.ownerCountForTesting()).isEqualTo(0);
    assertThat(assertThrows(ExecutionException.class, () -> registry.whenIdle().get()))
        .hasCauseThat()
        .hasMessageThat()
        .contains("Cannot release restored graph read-pin owner");
    registry.whenIdle().get(10, TimeUnit.SECONDS);
  }

  @Test(timeout = 30000)
  public void queuedStartAfterDispatcherFailureCannotAcquireBehindItsFailedReadiness()
      throws Exception {
    var acquired = new Reference();
    var first = view(acquired);
    var queued = registry.admit(100);
    Object identity = new Object();
    queued.attach(identity);
    var calls = new AtomicInteger();
    registry.interruptDispatcherForTesting();
    GcFinalization.awaitDone(() -> registry.failure() != null);
    var ready =
        queued.start(
            () -> {
              calls.incrementAndGet();
              return Futures.immediateFuture(new Reference());
            });
    assertThrows(ExecutionException.class, () -> ready.get(10, TimeUnit.SECONDS));
    assertThat(calls.get()).isEqualTo(0);
    assertThrows(ExecutionException.class, () -> registry.whenIdle().get(10, TimeUnit.SECONDS));
    first.owner().close();
    queued.close();
    registry.beginClose();
    registry.retry();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(calls.get()).isEqualTo(0);
    assertThat(acquired.releaseCalls.get()).isEqualTo(1);
    java.lang.ref.Reference.reachabilityFence(first);
    java.lang.ref.Reference.reachabilityFence(identity);
  }

  @Test(timeout = 30000)
  public void failedEmptyDispatcherCanFinishClosingThroughRetryWithoutAnotherClose()
      throws Exception {
    var view = view(new Reference());
    view.owner().close();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(registry.ownerCountForTesting()).isEqualTo(0);
    registry.interruptDispatcherForTesting();
    GcFinalization.awaitDone(() -> registry.failure() != null);
    registry.beginClose();
    assertThrows(ExecutionException.class, () -> registry.whenIdle().get(10, TimeUnit.SECONDS));
    registry.retry();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(registry.isTerminal()).isTrue();
  }

  @Test(timeout = 30000)
  public void stoppedDispatcherFailsExistingFenceAndRetryPreservesOutstandingLease()
      throws Exception {
    var reference = new Reference();
    var view = view(reference);
    var lease = view.owner().acquireResident();
    registry.beginClose();
    var waiting = registry.whenIdle();
    registry.interruptDispatcherForTesting();
    assertThat(assertThrows(ExecutionException.class, () -> waiting.get(10, TimeUnit.SECONDS)))
        .hasCauseThat()
        .hasMessageThat()
        .contains("dispatcher stopped");
    assertThat(reference.pin.get()).isTrue();
    assertThat(lease.value()).isEqualTo(new Value(1));
    assertThat(registry.ownerCountForTesting()).isEqualTo(1);
    lease.close();
    registry.retry();
    registry.whenIdle().get(10, TimeUnit.SECONDS);
    assertThat(reference.releaseCalls.get()).isEqualTo(1);
    assertThat(registry.isTerminal()).isTrue();
  }

  @Test(timeout = 30000)
  public void concurrentAndReentrantCloseSchedulesOneIndependentRelease() throws Exception {
    var reference = new Reference();
    var view = view(reference);
    var gate = SettableFuture.<Void>create();
    reference.releaseResult = gate;
    reference.releaseCall =
        () -> {
          view.owner().close();
          assertThat(Thread.holdsLock(registry)).isFalse();
        };
    try (var callers = Executors.newFixedThreadPool(2)) {
      callers.submit(view.owner()::close).get(10, TimeUnit.SECONDS);
      callers.submit(view.owner()::close).get(10, TimeUnit.SECONDS);
      assertThat(reference.releaseInvoked.await(10, TimeUnit.SECONDS)).isTrue();
      registry.beginClose();
      assertThat(reference.releaseCalls.get()).isEqualTo(1);
      assertThat(registry.whenIdle().isDone()).isFalse();
      gate.set(null);
      registry.whenIdle().get(10, TimeUnit.SECONDS);
    }
    assertThat(reference.releaseCalls.get()).isEqualTo(1);
  }

  private View view(Reference reference) throws Exception {
    var owner = registry.admit(100);
    Object identity = new Object();
    owner.attach(identity);
    owner
        .start(
            () -> {
              assertThat(Thread.holdsLock(registry)).isFalse();
              return Futures.immediateFuture(reference);
            })
        .get(10, TimeUnit.SECONDS);
    return new View(identity, owner, reference);
  }

  private Escaped collectible(Reference reference) throws Exception {
    var view = view(reference);
    return new Escaped(new WeakReference<>(view.identity()), view.owner().acquireResident());
  }

  private record View(
      Object identity, ExternalValueRestorationRegistry.Owner owner, Reference reference) {}

  private record Escaped(WeakReference<?> identity, SkyValueReference.Lease lease) {}

  private record Value(int number) implements SkyValue {}

  private final class Reference implements SkyValueReference {
    final AtomicBoolean pin = new AtomicBoolean(true);
    final AtomicInteger readers = new AtomicInteger();
    final AtomicInteger acquireCalls = new AtomicInteger();
    final AtomicInteger releaseCalls = new AtomicInteger();
    final AtomicBoolean failLease = new AtomicBoolean();
    final CountDownLatch hydrationInvoked = new CountDownLatch(1);
    final CountDownLatch releaseInvoked = new CountDownLatch(1);
    volatile ListenableFuture<Void> hydration = Futures.immediateVoidFuture();
    volatile ListenableFuture<Void> releaseResult = Futures.immediateVoidFuture();
    Runnable valueCall = () -> {};
    Runnable leaseCloseCall = () -> {};
    Runnable releaseCall = () -> {};

    @Override
    public Lease acquireResident() {
      assertThat(Thread.holdsLock(registry)).isFalse();
      assertThat(pin.get()).isTrue();
      acquireCalls.incrementAndGet();
      readers.incrementAndGet();
      return new Lease() {
        private final AtomicBoolean closed = new AtomicBoolean();

        @Override
        public SkyValue value() {
          assertThat(Thread.holdsLock(registry)).isFalse();
          assertThat(pin.get()).isTrue();
          valueCall.run();
          return new Value(1);
        }

        @Override
        public void close() {
          assertThat(Thread.holdsLock(registry)).isFalse();
          if (failLease.get()) {
            throw new IllegalStateException("injected decoded lease close failure");
          }
          leaseCloseCall.run();
          if (closed.compareAndSet(false, true)) {
            readers.decrementAndGet();
          }
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      assertThat(Thread.holdsLock(registry)).isFalse();
      hydrationInvoked.countDown();
      return hydration;
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}

    ListenableFuture<Void> release() {
      assertThat(Thread.holdsLock(registry)).isFalse();
      assertThat(readers.get()).isEqualTo(0);
      assertThat(hydration.isDone()).isTrue();
      releaseCalls.incrementAndGet();
      releaseCall.run();
      releaseInvoked.countDown();
      return Futures.transform(
          releaseResult,
          unused -> {
            pin.set(false);
            return null;
          },
          MoreExecutors.directExecutor());
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
