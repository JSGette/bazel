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
  private long used;
  private long peak;
  private SettableFuture<Void> changed = SettableFuture.create();

  public ByteBudget(long limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("byte limit must be positive");
    }
    this.limit = limit;
  }

  /** Returns null when capacity is temporarily unavailable. Never blocks a Skyframe worker. */
  @Nullable
  public synchronized Lease tryAcquire(long bytes) {
    checkRequest(bytes);
    if (bytes > limit - used) {
      return null;
    }
    used += bytes;
    peak = Math.max(peak, used);
    return new Lease(bytes);
  }

  /**
   * Returns a notification, not a reservation: retry {@link #tryAcquire} when it completes.
   *
   * <p>The capacity check and subscription are atomic, so calling this after a failed acquisition
   * cannot miss a release. Cancelling one waiter's future cannot cancel another waiter's wakeup.
   * There is no FIFO guarantee; the evaluator owns scheduling fairness and admission priorities.
   */
  public synchronized ListenableFuture<Void> whenAvailable(long bytes) {
    checkRequest(bytes);
    return bytes <= limit - used
        ? Futures.immediateVoidFuture()
        : Futures.nonCancellationPropagating(changed);
  }

  public synchronized Snapshot snapshot() {
    return new Snapshot(limit, used, peak);
  }

  private void checkRequest(long bytes) {
    if (bytes <= 0 || bytes > limit) {
      throw new IllegalArgumentException("request must be positive and no larger than byte limit");
    }
  }

  public record Snapshot(long limitBytes, long usedBytes, long peakBytes) {}

  /** A single reservation; closing it repeatedly is harmless. */
  public final class Lease implements AutoCloseable {
    private final long bytes;
    private boolean closed;

    private Lease(long bytes) {
      this.bytes = bytes;
    }

    public long bytes() {
      return bytes;
    }

    @Override
    public void close() {
      SettableFuture<Void> notify;
      synchronized (ByteBudget.this) {
        if (closed) {
          return;
        }
        closed = true;
        used -= bytes;
        notify = changed;
        changed = SettableFuture.create();
      }
      // Listeners may reenter admission; never run them under the budget monitor.
      notify.set(null);
    }
  }
}
