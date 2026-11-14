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
  public void downstreamBuffersKeepGlobalCreditAfterProducerCloses() throws Exception {
    var budget = new ByteBudget(100);
    var producer = budget.tryAcquire(100);
    var staging = producer.subBudget(40);
    var staged = staging.tryAcquire(30);
    var waiting = budget.whenAvailable(100);
    producer.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(100);
    assertThat(budget.tryAcquire(1)).isNull();
    assertThrows(IllegalStateException.class, () -> staging.tryAcquire(1));
    assertThrows(IllegalStateException.class, () -> staging.whenAvailable(1));
    staged.close();
    waiting.get(1, TimeUnit.SECONDS);
    assertThat(staging.snapshot().usedBytes()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    staged.close();
    producer.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void stagingPartitionsCannotOvercommitOwningReservation() {
    var budget = new ByteBudget(100);
    try (var producer = budget.tryAcquire(100)) {
      var first = producer.subBudget(40);
      var second = producer.subBudget(60);
      assertThrows(IllegalArgumentException.class, () -> producer.subBudget(1));
      try (var firstLease = first.tryAcquire(40);
          var secondLease = second.tryAcquire(60)) {
        assertThat(first.tryAcquire(1)).isNull();
        assertThat(second.tryAcquire(1)).isNull();
        assertThat(budget.snapshot().usedBytes()).isEqualTo(100);
      }
      assertThat(budget.snapshot().usedBytes()).isEqualTo(100);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void nestedBorrowersCannotOutrunClosedAncestor() {
    var budget = new ByteBudget(100);
    var producer = budget.tryAcquire(100);
    var child = producer.subBudget(80).tryAcquire(80);
    var grandchildBudget = child.subBudget(60);
    var grandchild = grandchildBudget.tryAcquire(60);
    producer.close();
    assertThrows(IllegalStateException.class, () -> grandchildBudget.tryAcquire(1));
    assertThrows(IllegalStateException.class, () -> child.subBudget(1));
    child.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(100);
    grandchild.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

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
