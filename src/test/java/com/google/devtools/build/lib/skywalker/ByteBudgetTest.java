// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class ByteBudgetTest {
  @Test
  public void releaseCannotBeMissedBetweenAcquisitionAndSubscription() throws Exception {
    var budget = new ByteBudget(10);
    var lease = budget.tryAcquire(10);
    assertThat(budget.tryAcquire(1)).isNull();
    lease.close();
    budget.whenAvailable(1).get(1, TimeUnit.SECONDS);
    lease.close();
    assertThat(budget.snapshot()).isEqualTo(new ByteBudget.Snapshot(10, 0, 10));
  }

  @Test
  public void cancellingOneWaiterDoesNotCancelOtherWaiters() throws Exception {
    var budget = new ByteBudget(10);
    var lease = budget.tryAcquire(10);
    var cancelled = budget.whenAvailable(2);
    var surviving = budget.whenAvailable(2);
    cancelled.cancel(true);
    assertThat(surviving.isDone()).isFalse();
    lease.close();
    surviving.get(1, TimeUnit.SECONDS);
    assertThat(budget.tryAcquire(2)).isNotNull();
  }

  @Test
  public void notificationDoesNotReserveCapacity() throws Exception {
    var budget = new ByteBudget(10);
    var lease = budget.tryAcquire(10);
    var ready = budget.whenAvailable(10);
    lease.close();
    ready.get(1, TimeUnit.SECONDS);
    var winner = budget.tryAcquire(10);
    assertThat(budget.tryAcquire(10)).isNull();
    assertThat(budget.whenAvailable(10).isDone()).isFalse();
    winner.close();
  }

  @Test
  public void concurrentReservationsNeverExceedLimit() throws Exception {
    var budget = new ByteBudget(17);
    try (var executor = Executors.newFixedThreadPool(8)) {
      var workers = new ArrayList<java.util.concurrent.Future<?>>();
      for (int thread = 0; thread < 8; thread++) {
        workers.add(
            executor.submit(
                () -> {
                  for (int i = 0; i < 500; i++) {
                    var lease = budget.tryAcquire(3);
                    if (lease != null) {
                      assertThat(budget.snapshot().usedBytes()).isAtMost(17);
                      lease.close();
                    }
                  }
                }));
      }
      for (var worker : workers) {
        worker.get(10, TimeUnit.SECONDS);
      }
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    assertThat(budget.snapshot().peakBytes()).isAtMost(17);
  }

  @Test
  public void impossibleReservationsFailInsteadOfWaitingForever() {
    var budget = new ByteBudget(Long.MAX_VALUE);
    assertThrows(IllegalArgumentException.class, () -> budget.tryAcquire(0));
    assertThrows(IllegalArgumentException.class, () -> budget.tryAcquire(-1));
    var lease = budget.tryAcquire(Long.MAX_VALUE);
    assertThat(budget.tryAcquire(1)).isNull();
    lease.close();
    assertThrows(IllegalArgumentException.class, () -> new ByteBudget(1).whenAvailable(2));
  }
}
