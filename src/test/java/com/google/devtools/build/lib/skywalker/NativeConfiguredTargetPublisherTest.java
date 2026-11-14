// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skywalker.NativeConfiguredTargetPublisher.Limits;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Publisher ownership, durable readiness, and native mutation; CLI hook coverage is separate. */
@RunWith(JUnit4.class)
public final class NativeConfiguredTargetPublisherTest extends BuildViewTestCase {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Override
  protected boolean allowExternalRepositories() {
    return true;
  }

  private RuleConfiguredTargetValue value(String name) throws Exception {
    scratch.file("publication/source", "source");
    scratch.file(
        "publication/BUILD",
        "filegroup(name='files', srcs=['source'])",
        "genrule(name='unsupported', outs=['out'], cmd='echo unsupported >$@')");
    var target = getConfiguredTarget("//publication:" + name);
    var value =
        (RuleConfiguredTargetValue)
            skyframeExecutor
                .getEvaluator()
                .getExistingValue(ConfiguredTargetKey.fromConfiguredTarget(target));
    skyframeExecutor.resetEvaluator();
    return value;
  }

  private static final class ManualExecutor implements Executor {
    final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

    @Override
    public synchronized void execute(Runnable task) {
      tasks.add(task);
      notifyAll();
    }

    void next() {
      Runnable task;
      synchronized (this) {
        task = tasks.remove();
      }
      task.run();
    }

    void all() {
      while (true) {
        Runnable task;
        synchronized (this) {
          task = tasks.poll();
        }
        if (task == null) {
          return;
        }
        task.run();
      }
    }

    void nextOrWait(long deadline) throws InterruptedException {
      Runnable task;
      synchronized (this) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new AssertionError("Timed out retiring publisher ownership");
        }
        if (tasks.isEmpty()) {
          TimeUnit.NANOSECONDS.timedWait(
              this, Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(20)));
        }
        task = tasks.poll();
      }
      if (task != null) {
        task.run();
      }
    }

    void until(ListenableFuture<?> future) throws InterruptedException {
      future.addListener(
          () -> {
            synchronized (this) {
              notifyAll();
            }
          },
          Runnable::run);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!future.isDone()) {
        Runnable task;
        synchronized (this) {
          while (tasks.isEmpty() && !future.isDone()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
              throw new AssertionError("Timed out driving publisher I/O");
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
          }
          task = tasks.poll();
        }
        if (task != null) {
          task.run();
        }
      }
      all();
    }
  }

  private final class Fixture implements AutoCloseable {
    final ManualExecutor io = new ManualExecutor();
    final SqliteCompletionStore store;
    final NativeConfiguredTargetPublisher publisher;

    Fixture(Limits limits) throws Exception {
      store =
          SqliteCompletionStore.open(
              temporary.newFolder().toPath().resolve("values.db"), 4L << 20, 128);
      publisher =
          new NativeConfiguredTargetPublisher(
              store,
              io,
              fileSystem,
              ruleClassProvider.getFragmentRegistry().getOptionsClasses(),
              "ac".repeat(32),
              limits);
    }

    Fixture() throws Exception {
      this(NativeConfiguredTargetPublisher.defaultLimits());
    }

    <T> T await(ListenableFuture<T> future) throws Exception {
      io.until(future);
      return NativeConfiguredTargetPublisherTest.await(future);
    }

    @Override
    public void close() throws Exception {
      store.setCommitHookForTesting(null);
      // Failure reporting is sticky but physical cleanup is independently retryable.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (true) {
        var closed = publisher.closeAsync();
        io.all();
        try {
          await(closed);
          assertThat(publisher.snapshot().storeClosed()).isTrue();
          assertThat(publisher.snapshot().publicationBytes()).isEqualTo(0);
          assertThat(publisher.snapshot().residentBytes()).isEqualTo(0);
          assertThat(publisher.snapshot().readOwnerBytes()).isEqualTo(0);
          return;
        } catch (ExecutionException expectedFailure) {
          assertThat(expectedFailure.getCause()).isInstanceOf(IOException.class);
          if (!publisher.snapshot().storeClosed()) {
            io.nextOrWait(deadline);
          }
        }
      }
    }
  }

  private static <T> T await(ListenableFuture<T> future) throws Exception {
    return future.get(10, TimeUnit.SECONDS);
  }

  private record Released(
      SkyValueReference reference, WeakReference<RuleConfiguredTargetValue> original) {}

  private Released publishAndRelease(Fixture f) throws Exception {
    var value = value("files");
    var key = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
    var reference = f.publisher.begin(key).publish(value);
    var scope = reference.openReadScope();
    var ready = scope.requestResident();
    f.io.all();
    f.await(ready);
    try (var lease = scope.acquireResident()) {
      assertThat(lease.value()).isSameInstanceAs(value);
      reference.graphPublished(key, IntVersion.of(1));
    }
    var closed = scope.closeAsync();
    f.io.all();
    f.await(closed);
    return new Released(reference, new WeakReference<>(value));
  }

  @Test
  public void graphDescriptorDoesNotRetainOriginalAfterProducerAndReadOwnershipRetire()
      throws Exception {
    try (var f = new Fixture()) {
      Released released = publishAndRelease(f);
      assertThat(f.publisher.snapshot().pendingTickets()).isEqualTo(0);
      GcFinalization.awaitClear(released.original());
      assertThat(released.reference().usesReadScopes()).isTrue();
    }
  }

  @Test
  public void originalWaitsForDurabilityAndBindingThenSurvivesUntilGraphPublication()
      throws Exception {
    var value = value("files");
    var key = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
    try (var f = new Fixture()) {
      long controlBytes = f.publisher.snapshot().residentBytes();
      var ticket = f.publisher.begin(key);
      assertThat(f.publisher.snapshot().publicationBytes()).isGreaterThan(0);
      var reference = ticket.publish(value);
      var scope = reference.openReadScope();
      var requested = scope.requestResident();
      assertThat(requested.isDone()).isFalse();
      assertThat(f.store.pinCountForTesting()).isEqualTo(0);
      f.io.next(); // Writer commits, but registry validation/binding has not run.
      assertThat(requested.isDone()).isFalse();
      assertThat(f.publisher.snapshot().published()).isEqualTo(0);
      f.io.all();
      f.await(requested);
      assertThat(f.publisher.snapshot().decodes()).isEqualTo(0);
      try (var lease = scope.acquireResident()) {
        assertThat(lease.value()).isSameInstanceAs(value);
        assertThat(value.getConfiguredTarget().getLabel().toString())
            .isEqualTo("//publication:files");
        assertThrows(
            IllegalArgumentException.class,
            () ->
                reference.graphPublished(
                    ConfiguredTargetKey.builder()
                        .setLabel(
                            com.google.devtools.build.lib.cmdline.Label.parseCanonicalUnchecked(
                                "//other:x"))
                        .build(),
                    IntVersion.of(1)));
        reference.graphPublished(key, IntVersion.of(1));
        f.io.all();
        reference.graphPublished(key, IntVersion.of(1)); // Idempotent after producer retirement.
        assertThat(f.publisher.snapshot().pendingTickets()).isEqualTo(0);
        assertThat(f.publisher.snapshot().publicationBytes()).isEqualTo(0);
        assertThat(value.getConfiguredTarget()).isNotNull();
      }
      var closed = scope.closeAsync();
      f.io.all();
      f.await(closed);
      assertThat(f.publisher.snapshot().residentBytes()).isEqualTo(controlBytes);
      assertThrows(IllegalStateException.class, value::getConfiguredTarget);

      var restoredScope = reference.openReadScope();
      var restoredReady = restoredScope.requestResident();
      f.io.all();
      f.await(restoredReady);
      try (var lease = restoredScope.acquireResident()) {
        var restored = (RuleConfiguredTargetValue) lease.value();
        assertThat(restored).isNotSameInstanceAs(value);
        assertThat(restored.getConfiguredTarget().getLabel().toString())
            .isEqualTo("//publication:files");
        assertThat(f.publisher.snapshot().decodes()).isEqualTo(1);
      }
      var restoredClosed = restoredScope.closeAsync();
      f.io.all();
      f.await(restoredClosed);
    }
  }

  @Test
  public void abortedQueuedWriterKeepsItsOriginalAndReservationUntilTheWriterRetires()
      throws Exception {
    var value = value("files");
    var key = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
    try (var f = new Fixture()) {
      var ticket = f.publisher.begin(key);
      var reference = ticket.publish(value);
      var scope = reference.openReadScope();
      var requested = scope.requestResident();
      var closed = f.publisher.closeAsync();
      assertThat(f.publisher.snapshot().pendingTickets()).isEqualTo(1);
      assertThat(f.publisher.snapshot().publicationBytes()).isGreaterThan(0);
      assertThat(closed.isDone()).isFalse();
      assertThrows(ExecutionException.class, () -> f.await(requested));
      f.io.all();
      f.await(closed);
      assertThat(f.publisher.snapshot().published()).isEqualTo(0);
      assertThat(f.publisher.snapshot().pendingTickets()).isEqualTo(0);
      f.await(scope.closeAsync());
    }
  }

  @Test
  public void preFactoryTicketCapacityRejectsAndAbortedTicketRefundsOnlyAfterCleanup()
      throws Exception {
    var value = value("files");
    var key = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
    var defaults = NativeConfiguredTargetPublisher.defaultLimits();
    var limits =
        new Limits(
            1,
            defaults.maximumRecordBytes(),
            defaults.declaredResidentBytes(),
            defaults.serialization(),
            defaults.publicationBytes(),
            defaults.residentBytes(),
            defaults.readBytes(),
            defaults.readOwnerBytes());
    try (var f = new Fixture(limits)) {
      var ticket = f.publisher.begin(key);
      assertThrows(IOException.class, () -> f.publisher.begin(key));
      ticket.close();
      assertThrows(IOException.class, () -> f.publisher.begin(key));
      f.io.all();
      var second = f.publisher.begin(key);
      assertThat(f.publisher.snapshot().admitted()).isEqualTo(2);
      second.close();
      f.io.all();
    }
  }

  @Test
  public void unsupportedNativeValueFailsReadinessAndNeverPublishes() throws Exception {
    var value = value("unsupported");
    assertRejectedPublication(value, NativeConfiguredTargetPublisher.defaultLimits());
  }

  @Test
  public void oversizedRecordFailsReadinessAndNeverPublishes() throws Exception {
    var value = value("files");
    var defaults = NativeConfiguredTargetPublisher.defaultLimits();
    assertRejectedPublication(
        value,
        new Limits(
            1,
            256,
            defaults.declaredResidentBytes(),
            defaults.serialization(),
            defaults.publicationBytes(),
            defaults.residentBytes(),
            defaults.readBytes(),
            defaults.readOwnerBytes()));
  }

  private void assertRejectedPublication(RuleConfiguredTargetValue value, Limits limits)
      throws Exception {
    var key = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
    try (var f = new Fixture(limits)) {
      var reference = f.publisher.begin(key).publish(value);
      var scope = reference.openReadScope();
      var ready = scope.requestResident();
      f.io.all();
      assertThrows(ExecutionException.class, () -> f.await(ready));
      assertThrows(
          IllegalStateException.class, () -> reference.graphPublished(key, IntVersion.of(1)));
      f.await(scope.closeAsync());
      assertThat(f.publisher.snapshot().published()).isEqualTo(0);
      assertThat(f.publisher.snapshot().publicationBytes()).isEqualTo(0);
    }
  }

  @Test
  public void failedWriterAndRetryDuringPendingCloseNeverReplaceTheClosingFuture()
      throws Exception {
    var value = value("files");
    var key = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
    try (var f = new Fixture()) {
      var closing = new java.util.concurrent.atomic.AtomicReference<ListenableFuture<Void>>();
      f.store.setCommitHookForTesting(
          point -> {
            if (point == SqliteCompletionStore.CommitPoint.BEFORE_COMMIT) {
              closing.set(f.publisher.closeAsync());
              throw new IllegalStateException("injected durable write failure");
            }
          });
      var reference = f.publisher.begin(key).publish(value);
      var scope = reference.openReadScope();
      var ready = scope.requestResident();
      f.io.next(); // Fails the writer, queues ticket retirement.
      assertThrows(ExecutionException.class, () -> await(ready));
      // The failed deferred read owns no registry scope. Retire its dispatcher before manually
      // advancing ticket cleanup, so the physical close is queued at a deterministic boundary.
      await(scope.closeAsync());
      f.io.next(); // Retires ticket and queues the physical close; it has not run yet.
      var retried = f.publisher.closeAsync();
      f.io.all();
      assertThrows(ExecutionException.class, () -> f.await(closing.get()));
      assertThrows(ExecutionException.class, () -> f.await(retried));
      f.await(f.publisher.closeAsync());
      assertThat(f.publisher.snapshot().storeClosed()).isTrue();
      f.await(scope.closeAsync());
    }
  }
}
