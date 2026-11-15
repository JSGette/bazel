// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import javax.annotation.Nullable;

/**
 * Nonblocking admission for an explicitly accounted byte domain.
 *
 * <p>This does not measure Java retained heap. Callers must include their owned buffers and release
 * reservations only after those buffers become reclaimable. Graph nodes, compiler memory, SQLite
 * caches, and caller-owned futures are not magically included in this accounting.
 */
public final class ByteBudget {
  private final long limit;
  private final ByteBudget root;
  @Nullable private final Lease backing;
  private long used;
  private long peak;
  private SettableFuture<Void> changed = SettableFuture.create();

  public ByteBudget(long limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("byte limit must be positive");
    }
    this.limit = limit;
    root = this;
    backing = null;
  }

  private ByteBudget(long limit, Lease backing) {
    this.limit = limit;
    this.backing = backing;
    root = backing.owner().root;
  }

  /** Returns null when capacity is temporarily unavailable. Never blocks a Skyframe worker. */
  @Nullable
  public Lease tryAcquire(long bytes) {
    synchronized (root) {
      checkRequest(bytes);
      if (bytes > limit - used) {
        return null;
      }
      used += bytes;
      peak = Math.max(peak, used);
      if (backing != null) {
        backing.borrowedBytes += bytes;
      }
      return new Lease(bytes);
    }
  }

  /**
   * Returns a notification, not a reservation: retry {@link #tryAcquire} when it completes.
   *
   * <p>The capacity check and subscription are atomic, so calling this after a failed acquisition
   * cannot miss a release. Cancelling one waiter's future cannot cancel another waiter's wakeup.
   * There is no FIFO guarantee; the evaluator owns scheduling fairness and admission priorities.
   */
  public ListenableFuture<Void> whenAvailable(long bytes) {
    synchronized (root) {
      checkRequest(bytes);
      return bytes <= limit - used
          ? Futures.immediateVoidFuture()
          : Futures.nonCancellationPropagating(root.changed);
    }
  }

  public Snapshot snapshot() {
    synchronized (root) {
      return new Snapshot(limit, used, peak);
    }
  }

  /** Package-local proof that a borrowed workspace is charged to the same authority. */
  boolean sharesRoot(ByteBudget other) {
    return root == other.root;
  }

  private void checkRequest(long bytes) {
    if (backing != null && backing.admissionClosed()) {
      throw new IllegalStateException("owning reservation is closed");
    }
    if (bytes <= 0 || bytes > limit) {
      throw new IllegalArgumentException("request must be positive and no larger than byte limit");
    }
  }

  public record Snapshot(long limitBytes, long usedBytes, long peakBytes) {}

  /** A single reservation; closing it repeatedly is harmless. */
  public final class Lease implements AutoCloseable {
    private final long bytes;
    private boolean closed;
    private boolean released;
    private long borrowedCapacity;
    private long borrowedBytes;

    private Lease(long bytes) {
      this.bytes = bytes;
    }

    public long bytes() {
      return bytes;
    }

    private ByteBudget owner() {
      return ByteBudget.this;
    }

    private boolean admissionClosed() {
      return closed || (backing != null && backing.admissionClosed());
    }

    /**
     * Assigns part of this already admitted reservation to downstream buffers. The capacities of
     * all sub-budgets cannot exceed this lease. Closing this lease prevents new downstream
     * admissions and returns its credit only after all existing downstream leases close.
     *
     * <p>This lets a producer reserve its complete publication working set before starting work,
     * including the store's staged copy, without acquiring more global credit while holding input
     * buffers. Callers must include both their own buffers and assigned capacities in {@link
     * #bytes}.
     */
    public ByteBudget subBudget(long capacity) {
      synchronized (root) {
        if (admissionClosed()) {
          throw new IllegalStateException("owning reservation is closed");
        }
        if (capacity <= 0 || capacity > bytes - borrowedCapacity) {
          throw new IllegalArgumentException("sub-budgets exceed owning reservation");
        }
        borrowedCapacity += capacity;
        return new ByteBudget(capacity, this);
      }
    }

    private void releaseIfUnborrowed() {
      if (!closed || released || borrowedBytes != 0) {
        return;
      }
      released = true;
      used -= bytes;
      if (backing != null) {
        backing.borrowedBytes -= bytes;
        backing.releaseIfUnborrowed();
      }
    }

    @Override
    public void close() {
      SettableFuture<Void> notify;
      synchronized (root) {
        if (closed) {
          return;
        }
        closed = true;
        releaseIfUnborrowed();
        notify = root.changed;
        root.changed = SettableFuture.create();
      }
      // Listeners may reenter admission; never run them under the budget monitor.
      notify.set(null);
    }
  }
}
