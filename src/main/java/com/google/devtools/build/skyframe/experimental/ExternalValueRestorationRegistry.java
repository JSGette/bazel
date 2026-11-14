// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.io.IOException;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import javax.annotation.Nullable;

/**
 * Bounded independent read-pin ownership; never a completed-key or decoded-value cache.
 *
 * <p>Owner records, encoded identities/descriptors, issued leases, and active readiness uses
 * reserve structural credits. These are not exact decoded Java heap measurements. At most 32
 * restoration owners may be live; admission fails explicitly rather than forcing GC or waiting for
 * a permit. Explicit release, weak reachability, and graph teardown request retirement. Untouched
 * issued leases remain valid; requested failed closes retain their exact retry objects and
 * reservations.
 *
 * <p>The single lazy dispatcher invokes resource callbacks outside monitors and never waits on
 * another worker. Its terminal signal means no further owned work can run; notification listeners
 * may still be returning on its Java thread. Normal I/O fences exclude retirement blocked only by
 * live consumers; graph teardown fences include all owners and dispatcher retirement.
 */
final class ExternalValueRestorationRegistry {
  interface Budget {
    /** Reserves structural/encoded ownership before admission; returned refunds are idempotent. */
    Runnable reserve(long bytes);
  }

  interface Releaser {
    ListenableFuture<Void> release(SkyValueReference value);
  }

  private static final int MAX_OWNERS = 32;
  private static final long USE_BYTES = 128;
  private final Budget budget;
  private final Releaser releaser;
  private final LinkedHashSet<Owner> owners = new LinkedHashSet<>();
  private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
  // This signals that the dispatcher can perform no further owned work; its last notification
  // listeners may still be returning on the Java thread after the signal is delivered.
  private SettableFuture<Void> terminated = SettableFuture.create();
  @Nullable private Thread dispatcher;
  @Nullable private IOException dispatcherFailure;
  // One bounded error certificate survives a successful retry until a graph fence delivers it.
  // A scope close future alone is not an acknowledgement: compatibility callers may drop it.
  @Nullable private IOException unreportedFailure;
  private boolean closing;
  private boolean dispatcherExited;

  ExternalValueRestorationRegistry(Budget budget, Releaser releaser) {
    this.budget = budget;
    this.releaser = releaser;
  }

  Owner admit(long encodedAndStructuralBytes) {
    Runnable refund = budget.reserve(encodedAndStructuralBytes);
    boolean admitted = false;
    try {
      synchronized (this) {
        collectLocked();
        if (closing || dispatcherFailure != null || owners.size() == MAX_OWNERS) {
          throw new DiskBackedProcessableGraph.CapacityException(
              "External restoration ownership capacity exhausted or retiring");
        }
        var owner = new Owner(refund);
        owners.add(owner);
        admitted = true;
        return owner;
      }
    } finally {
      if (!admitted) {
        refund.run();
      }
    }
  }

  void collect() {
    synchronized (this) {
      collectLocked();
    }
  }

  private void collectLocked() {
    Reachability reference;
    while ((reference = (Reachability) collected.poll()) != null) {
      reference.owner.retiring = true;
    }
    notifyAll();
  }

  void beginClose() {
    boolean noDispatcher;
    FailureNotification failure = null;
    SettableFuture<Void> terminalSignal;
    synchronized (this) {
      closing = true;
      owners.forEach(owner -> owner.retiring = true);
      noDispatcher = owners.isEmpty() && dispatcher == null && dispatcherFailure == null;
      if (noDispatcher) {
        dispatcherExited = true;
      } else if (dispatcher == null && dispatcherFailure == null) {
        failure = startDispatcherLocked();
      }
      terminalSignal = terminated;
      notifyAll();
    }
    if (noDispatcher) {
      terminalSignal.set(null);
    }
    if (failure != null) {
      failure.deliver();
    }
  }

  void retry() {
    FailureNotification failure = null;
    SettableFuture<Void> terminalSignal = null;
    synchronized (this) {
      boolean dispatcherFailed = dispatcherFailure != null;
      dispatcherFailure = null;
      if (dispatcherFailed || (terminated.isDone() && !dispatcherExited)) {
        terminated = SettableFuture.create();
      }
      for (Owner owner : owners) {
        if (dispatcherFailed || owner.failure() != null || owner.cleanupAttempt.isDone()) {
          owner.cleanupAttempt = SettableFuture.create();
        }
        owner.cleanupFailure = null;
        for (Owner.Lease lease : owner.leases) {
          if (lease.closeRequested && lease.failure != null) {
            lease.retryAllowed = true;
            lease.failure = null;
            lease.closeCompletion = SettableFuture.create();
          }
        }
      }
      if (dispatcher == null && !owners.isEmpty()) {
        failure = startDispatcherLocked();
      } else if (dispatcher == null && closing) {
        dispatcherExited = true;
        terminalSignal = terminated;
      }
      notifyAll();
    }
    if (failure != null) {
      failure.deliver();
    }
    if (terminalSignal != null) {
      terminalSignal.set(null);
    }
  }

  synchronized boolean isTerminal() {
    return closing && owners.isEmpty() && dispatcherExited && unreportedFailure == null;
  }

  synchronized int ownerCountForTesting() {
    return owners.size();
  }

  void interruptDispatcherForTesting() {
    Thread thread;
    synchronized (this) {
      thread = dispatcher;
    }
    Objects.requireNonNull(thread).interrupt();
  }

  @Nullable
  synchronized IOException failure() {
    if (unreportedFailure != null) {
      return unreportedFailure;
    }
    if (dispatcherFailure != null) {
      return dispatcherFailure;
    }
    for (Owner owner : owners) {
      if (owner.failure() != null) {
        return owner.failure();
      }
    }
    return null;
  }

  synchronized void acknowledgeFailure(IOException failure) {
    if (unreportedFailure == failure) {
      unreportedFailure = null;
    }
  }

  private void recordFailure(IOException failure) {
    if (unreportedFailure == null) {
      unreportedFailure = failure;
    }
  }

  ListenableFuture<Void> whenIdle() {
    List<ListenableFuture<?>> pending = new ArrayList<>();
    synchronized (this) {
      collectLocked();
      IOException failure = failure();
      if (failure != null) {
        acknowledgeFailure(failure);
        return Futures.immediateFailedFuture(failure);
      }
      for (Owner owner : owners) {
        for (Owner.Lease lease : owner.leases) {
          if (lease.retryAllowed || lease.retryClaimed || lease.closing) {
            pending.add(Objects.requireNonNull(lease.closeCompletion));
          }
        }
        if (owner.retiring
            && (closing
                || owner.cleanupStarted
                // Pending restore/readiness callbacks are owned backend work, even after the
                // caller abandons its future. Only live consumers or an in-flight lease handoff
                // can exclude retirement from an ordinary I/O fence.
                || (owner.leaseAcquisitions == 0 && owner.allLeasesClosing()))) {
          pending.add(owner.cleanupAttempt);
        }
      }
      if (closing) {
        pending.add(terminated);
      }
    }
    var result =
        Futures.whenAllSucceed(pending).call(() -> (Void) null, MoreExecutors.directExecutor());
    result.addListener(
        () -> {
          try {
            Futures.getDone(result);
          } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException failure) {
              acknowledgeFailure(failure);
            }
          }
        },
        MoreExecutors.directExecutor());
    return Futures.nonCancellationPropagating(result);
  }

  @Nullable
  private FailureNotification startDispatcherLocked() {
    dispatcherExited = false;
    try {
      dispatcher =
          Thread.ofPlatform()
              .daemon(true)
              .name("skywalker-restoration-retirement")
              .unstarted(this::run);
      dispatcher.start();
      return null;
    } catch (RuntimeException | Error e) {
      dispatcher = null;
      return failDispatcherLocked(new IOException("Cannot start graph restoration dispatcher", e));
    }
  }

  private void run() {
    boolean terminal = false;
    IOException stopped = null;
    try {
      while (true) {
        Owner selected = null;
        Owner.Lease selectedLease = null;
        int operation = 0;
        synchronized (this) {
          collectLocked();
          if (closing && owners.isEmpty()) {
            terminal = true;
            return;
          }
          for (Owner owner : owners) {
            if (!owner.acquisitionStarted && owner.restore != null) {
              owner.acquisitionStarted = true;
              selected = owner;
              operation = 1;
              break;
            }
            for (Owner.Lease lease : owner.leases) {
              if (lease.retryAllowed && !lease.closing && lease.valueCalls == 0) {
                lease.retryAllowed = false;
                lease.retryClaimed = true;
                selectedLease = lease;
                operation = 3;
                break;
              }
            }
            if (selectedLease != null) {
              break;
            }
            if (owner.retiring
                && owner.acquisitionSettled
                && owner.uses == 0
                && owner.leases.isEmpty()
                && !owner.cleanupStarted
                && owner.cleanupFailure == null) {
              owner.cleanupStarted = true;
              selected = owner;
              operation = 2;
              break;
            }
          }
          if (selected == null && selectedLease == null) {
            // Work admissions notify immediately; the timeout only observes ReferenceQueue events,
            // which do not notify this monitor. Never await a payload future, reader, or permit.
            wait(100);
            continue;
          }
        }
        if (operation == 1) {
          selected.acquire();
        } else if (operation == 2) {
          selected.release();
        } else {
          try {
            Objects.requireNonNull(selectedLease).close();
          } catch (RuntimeException | Error ignored) {
            // The exact wrapper retains and reports a failed retry; never spin or drop it.
          } finally {
            synchronized (this) {
              Objects.requireNonNull(selectedLease).retryClaimed = false;
              notifyAll();
            }
          }
        }
      }
    } catch (InterruptedException | RuntimeException | Error e) {
      stopped = new IOException("Graph restoration dispatcher stopped", e);
    } finally {
      FailureNotification failure = null;
      SettableFuture<Void> terminalSignal;
      synchronized (this) {
        dispatcher = null;
        dispatcherExited = terminal;
        terminalSignal = terminated;
        if (!terminal) {
          failure = failDispatcherLocked(Objects.requireNonNull(stopped));
        }
      }
      if (terminal) {
        // No state/resource work follows this terminal notification, and no callback holds a lock.
        terminalSignal.set(null);
      } else {
        Objects.requireNonNull(failure).deliver();
      }
    }
  }

  private FailureNotification failDispatcherLocked(IOException failure) {
    List<SettableFuture<Void>> failed = new ArrayList<>();
    dispatcherFailure = failure;
    recordFailure(failure);
    failed.add(terminated);
    for (Owner owner : owners) {
      failed.add(owner.cleanupAttempt);
      if (!owner.acquisitionStarted && !owner.acquisitionSettled) {
        owner.restore = null;
        owner.acquisitionFailure = failure;
        owner.acquisitionSettled = true;
        failed.add(owner.ready);
      }
    }
    return new FailureNotification(failure, failed);
  }

  private record FailureNotification(IOException failure, List<SettableFuture<Void>> futures) {
    void deliver() {
      // Fence listeners can enter the graph, so never complete them under the registry monitor.
      futures.forEach(future -> future.setException(failure));
    }
  }

  private final class Reachability extends WeakReference<Object> {
    final Owner owner;

    Reachability(Object reference, Owner owner) {
      super(reference, collected);
      this.owner = owner;
    }
  }

  final class Owner {
    private final Runnable refund;
    private final SettableFuture<Void> ready = SettableFuture.create();
    private SettableFuture<Void> cleanupAttempt = SettableFuture.create();
    @Nullable private Reachability reachability;
    @Nullable private Callable<ListenableFuture<SkyValueReference>> restore;
    @Nullable private SkyValueReference value;
    @Nullable private Throwable acquisitionFailure;
    @Nullable private IOException cleanupFailure;
    private boolean acquisitionStarted;
    private boolean acquisitionSettled;
    private boolean retiring;
    private boolean cleanupStarted;
    private boolean payloadReleased;
    private int uses;
    private int leaseAcquisitions;
    private final LinkedHashSet<Lease> leases = new LinkedHashSet<>();

    private Owner(Runnable refund) {
      this.refund = refund;
    }

    @Nullable
    private IOException failure() {
      if (cleanupFailure != null) {
        return cleanupFailure;
      }
      for (Lease lease : leases) {
        if (lease.failure != null) {
          return lease.failure;
        }
      }
      return null;
    }

    private boolean allLeasesClosing() {
      for (Lease lease : leases) {
        if (!lease.retryAllowed && !lease.retryClaimed && !lease.closing) {
          return false;
        }
      }
      return true;
    }

    void attach(Object reference) {
      synchronized (ExternalValueRestorationRegistry.this) {
        reachability = new Reachability(reference, this);
      }
    }

    /** Called by the graph's serialized external-operation chain, never bypassing its ordering. */
    ListenableFuture<Void> start(Callable<ListenableFuture<SkyValueReference>> restore) {
      FailureNotification failed = null;
      synchronized (ExternalValueRestorationRegistry.this) {
        if (acquisitionSettled || acquisitionStarted || this.restore != null) {
          return Futures.nonCancellationPropagating(ready);
        }
        // A queued graph-chain supplier can run after dispatcher failure already failed its
        // acquisition. It must never launch work behind that terminal readiness certificate.
        if (dispatcherFailure != null) {
          failed = failDispatcherLocked(dispatcherFailure);
        } else {
          this.restore = restore;
          if (dispatcher == null) {
            failed = startDispatcherLocked();
          }
        }
        ExternalValueRestorationRegistry.this.notifyAll();
      }
      if (failed != null) {
        failed.deliver();
      }
      return Futures.nonCancellationPropagating(ready);
    }

    void schedulingFailed(Throwable failure) {
      boolean report;
      FailureNotification startFailure = null;
      synchronized (ExternalValueRestorationRegistry.this) {
        report = restore == null && !acquisitionStarted && !acquisitionSettled;
        if (report) {
          acquisitionSettled = true;
          acquisitionFailure = failure;
          // A graph-chain capacity refusal can happen before start() ever creates the dispatcher.
          // This failed owner still needs an owned worker to retire its reservation on collection.
          if (dispatcher == null && dispatcherFailure == null) {
            startFailure = startDispatcherLocked();
          }
          ExternalValueRestorationRegistry.this.notifyAll();
        }
      }
      if (report) {
        ready.setException(failure);
      }
      if (startFailure != null) {
        startFailure.deliver();
      }
    }

    private void acquire() {
      Callable<ListenableFuture<SkyValueReference>> operation;
      synchronized (ExternalValueRestorationRegistry.this) {
        operation = Objects.requireNonNull(restore);
        restore = null;
      }
      ListenableFuture<SkyValueReference> pending;
      try {
        pending = Objects.requireNonNull(operation.call());
      } catch (Exception | Error e) {
        pending = Futures.immediateFailedFuture(e);
      }
      var result = pending;
      result.addListener(
          () -> {
            SkyValueReference acquired = null;
            Throwable failure = null;
            try {
              acquired = Objects.requireNonNull(Futures.getDone(result));
            } catch (ExecutionException | RuntimeException e) {
              failure = e;
            }
            synchronized (ExternalValueRestorationRegistry.this) {
              value = acquired;
              acquisitionFailure = failure;
              acquisitionSettled = true;
              ExternalValueRestorationRegistry.this.notifyAll();
            }
            if (failure == null) {
              ready.set(null);
            } else {
              ready.setException(failure);
            }
          },
          MoreExecutors.directExecutor());
    }

    private void release() {
      SkyValueReference released;
      SettableFuture<Void> attempt;
      synchronized (ExternalValueRestorationRegistry.this) {
        released = payloadReleased ? null : value;
        attempt = cleanupAttempt;
      }
      ListenableFuture<Void> pending;
      try {
        pending =
            Objects.requireNonNull(
                released == null ? Futures.immediateVoidFuture() : releaser.release(released));
      } catch (RuntimeException | Error e) {
        pending = Futures.immediateFailedFuture(e);
      }
      var result = pending;
      result.addListener(
          () -> {
            try {
              Futures.getDone(result);
              SettableFuture<Void> completion;
              synchronized (ExternalValueRestorationRegistry.this) {
                payloadReleased = true;
              }
              refund.run();
              synchronized (ExternalValueRestorationRegistry.this) {
                value = null;
                if (reachability != null) {
                  reachability.clear();
                  reachability = null;
                }
                owners.remove(this);
                completion = cleanupAttempt;
                ExternalValueRestorationRegistry.this.notifyAll();
              }
              attempt.set(null);
              completion.set(null);
            } catch (ExecutionException | RuntimeException | Error e) {
              IOException failure;
              SettableFuture<Void> completion;
              synchronized (ExternalValueRestorationRegistry.this) {
                cleanupStarted = false;
                cleanupFailure = new IOException("Cannot release restored graph read-pin owner", e);
                failure = cleanupFailure;
                recordFailure(failure);
                completion = cleanupAttempt;
                ExternalValueRestorationRegistry.this.notifyAll();
              }
              attempt.setException(failure);
              completion.setException(failure);
            }
          },
          MoreExecutors.directExecutor());
    }

    void close() {
      FailureNotification failure = null;
      synchronized (ExternalValueRestorationRegistry.this) {
        retiring = true;
        if (dispatcher == null && dispatcherFailure == null && owners.contains(this)) {
          failure = startDispatcherLocked();
        }
        ExternalValueRestorationRegistry.this.notifyAll();
      }
      if (failure != null) {
        failure.deliver();
      }
    }

    /** One reader's nonblocking retirement attempt; the registry retains any unfinished work. */
    ListenableFuture<Void> closeAsync() {
      boolean retry;
      synchronized (ExternalValueRestorationRegistry.this) {
        retry = retiring && (failure() != null || dispatcherFailure != null);
      }
      if (retry) {
        ExternalValueRestorationRegistry.this.retry();
      }
      close();
      synchronized (ExternalValueRestorationRegistry.this) {
        return Futures.nonCancellationPropagating(cleanupAttempt);
      }
    }

    @Nullable
    private SkyValueReference beginUse() {
      synchronized (ExternalValueRestorationRegistry.this) {
        if (retiring) {
          throw new SkyValueReference.UnavailableException(
              "External graph reference is closed", null);
        }
        if (!acquisitionSettled) {
          return null;
        }
        if (acquisitionFailure != null) {
          throw new SkyValueReference.UnavailableException(
              "Cannot restore graph payload", acquisitionFailure);
        }
        uses++;
        leaseAcquisitions++;
        return Objects.requireNonNull(value);
      }
    }

    private void endUse(boolean leaseAcquisition) {
      synchronized (ExternalValueRestorationRegistry.this) {
        uses--;
        if (leaseAcquisition) {
          leaseAcquisitions--;
        }
        ExternalValueRestorationRegistry.this.notifyAll();
      }
    }

    @Nullable
    SkyValueReference.Lease acquireResident() {
      SkyValueReference reference = beginUse();
      if (reference == null) {
        return null;
      }
      Runnable useRefund = null;
      try {
        useRefund = budget.reserve(USE_BYTES);
        SkyValueReference.Lease lease = reference.acquireResident();
        if (lease == null) {
          return null;
        }
        var result = new Lease(lease, useRefund);
        synchronized (ExternalValueRestorationRegistry.this) {
          leases.add(result);
        }
        useRefund = null;
        return result;
      } finally {
        if (useRefund != null) {
          useRefund.run();
        }
        endUse(true);
      }
    }

    ListenableFuture<Void> requestResident() {
      synchronized (ExternalValueRestorationRegistry.this) {
        if (retiring) {
          return Futures.immediateFailedFuture(
              new IOException("External graph reference is closed"));
        }
        // This use begins before acquisition, so collection/close cannot retire the independent
        // pin between completing restore and starting the already-admitted hydration request.
        uses++;
      }
      Runnable useRefund;
      ListenableFuture<Void> pending;
      try {
        useRefund = budget.reserve(USE_BYTES);
      } catch (RuntimeException | Error e) {
        endUse(false);
        throw e;
      }
      try {
        pending =
            Futures.transformAsync(
                ready,
                unused -> {
                  SkyValueReference reference;
                  synchronized (ExternalValueRestorationRegistry.this) {
                    reference = Objects.requireNonNull(value);
                  }
                  return Objects.requireNonNull(reference.requestResident());
                },
                MoreExecutors.directExecutor());
      } catch (RuntimeException | Error e) {
        useRefund.run();
        endUse(false);
        throw e;
      }
      pending.addListener(
          () -> {
            useRefund.run();
            endUse(false);
          },
          MoreExecutors.directExecutor());
      return Futures.nonCancellationPropagating(pending);
    }

    private final class Lease implements SkyValueReference.Lease {
      private final SkyValueReference.Lease delegate;
      private final Runnable refund;
      private int valueCalls;
      private boolean closeRequested;
      private boolean closing;
      private boolean closed;
      private boolean retryAllowed;
      private boolean retryClaimed;
      @Nullable private SettableFuture<Void> closeCompletion;
      @Nullable private IOException failure;

      Lease(SkyValueReference.Lease delegate, Runnable refund) {
        this.delegate = delegate;
        this.refund = refund;
      }

      @Override
      public SkyValue value() {
        synchronized (ExternalValueRestorationRegistry.this) {
          if (closeRequested) {
            throw new IllegalStateException("Restored value lease is retiring");
          }
          valueCalls++;
        }
        try {
          return delegate.value();
        } finally {
          synchronized (ExternalValueRestorationRegistry.this) {
            valueCalls--;
            ExternalValueRestorationRegistry.this.notifyAll();
          }
        }
      }

      @Override
      public void close() {
        RuntimeException busy = null;
        boolean recordBusy = false;
        SettableFuture<Void> attempt;
        synchronized (ExternalValueRestorationRegistry.this) {
          if (closed) {
            return;
          }
          closeRequested = true;
          if (!closing
              && (closeCompletion == null || closeCompletion.isDone() || failure != null)) {
            closeCompletion = SettableFuture.create();
          }
          attempt = Objects.requireNonNull(closeCompletion);
          if (closing || valueCalls != 0) {
            busy = new IllegalStateException("Restored value lease still has an active callback");
            recordBusy = !closing;
          } else {
            closing = true;
            failure = null;
            if (cleanupAttempt.isDone()) {
              cleanupAttempt = SettableFuture.create();
            }
          }
        }
        if (busy != null) {
          if (recordBusy) {
            failed(busy, attempt);
          }
          throw busy;
        }
        try {
          delegate.close();
          refund.run();
          synchronized (ExternalValueRestorationRegistry.this) {
            closed = true;
            failure = null;
            leases.remove(this);
            ExternalValueRestorationRegistry.this.notifyAll();
          }
          attempt.set(null);
        } catch (RuntimeException | Error e) {
          failed(e, attempt);
          throw e;
        } finally {
          synchronized (ExternalValueRestorationRegistry.this) {
            closing = false;
            ExternalValueRestorationRegistry.this.notifyAll();
          }
        }
      }

      private void failed(Throwable cause, SettableFuture<Void> leaseAttempt) {
        SettableFuture<Void> attempt;
        IOException reported;
        synchronized (ExternalValueRestorationRegistry.this) {
          if (closed) {
            return;
          }
          failure = new IOException("Cannot close restored decoded lease", cause);
          reported = failure;
          if (retryClaimed) {
            recordFailure(reported);
          }
          attempt = cleanupAttempt;
          ExternalValueRestorationRegistry.this.notifyAll();
        }
        leaseAttempt.setException(reported);
        attempt.setException(reported);
      }
    }
  }
}
