// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphSequence;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.MutableGeneration;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact generation authority, bounded explicit ownership and deterministic failure/race gates. */
@RunWith(JUnit4.class)
public final class MutableGenerationRegistryTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private static final String FORMAT = "mutable-value-test-v1";
  private static final long RESIDENT_BYTES = 512;

  private static final class Value {
    private String target = "target";
    private String packages = "packages";
  }

  private static final class Adapter implements MutableGenerationRegistry.Adapter<Value> {
    private volatile boolean failClear;
    private boolean failBind;
    private int binds;
    private MutableGenerationRegistry.MutationAccess access;
    private CountDownLatch decodeEntered;
    private CountDownLatch decodeRelease;

    @Override
    public String formatId() {
      return FORMAT;
    }

    @Override
    public Value decode(SqliteCompletionStore store, SqliteCompletionStore.Pin pin)
        throws Exception {
      if (decodeEntered != null) {
        decodeEntered.countDown();
        assertThat(decodeRelease.await(10, TimeUnit.SECONDS)).isTrue();
      }
      return new Value();
    }

    @Override
    public void bind(Value value, MutableGenerationRegistry.MutationAccess access) {
      this.access = access;
      binds++;
      if (failBind) {
        throw new IllegalStateException("injected binding failure");
      }
    }

    @Override
    public void clear(Value value, ClearState state) {
      if (state != ClearState.NONE) {
        value.packages = null;
      }
      if (state == ClearState.ALL) {
        value.target = null;
      }
      if (failClear) {
        throw new IllegalStateException("injected physical clear failure");
      }
    }
  }

  private static final class ManualExecutor implements Executor {
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private boolean reject;
    private int peak;

    @Override
    public synchronized void execute(Runnable command) {
      if (reject) {
        throw new RejectedExecutionException("injected dispatcher rejection");
      }
      tasks.add(command);
      peak = Math.max(peak, tasks.size());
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
        synchronized (this) {
          if (tasks.isEmpty()) {
            return;
          }
        }
        next();
      }
    }
  }

  private final class Fixture implements AutoCloseable {
    private final Path database;
    private final SqliteCompletionStore store;
    private final ManualExecutor executor = new ManualExecutor();
    private final Adapter adapter = new Adapter();
    private final ByteBudget budget;
    private final MutableGenerationRegistry<Value> registry;
    private final GraphNamespace namespace =
        new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());

    private Fixture(int cells, long bytes) throws Exception {
      database = temporary.newFolder().toPath().resolve("values.db");
      store = SqliteCompletionStore.open(database, 1 << 20, 128);
      store.registerGraphNamespace(namespace);
      budget = new ByteBudget(bytes);
      registry = new MutableGenerationRegistry<>(store, adapter, executor, budget, cells);
    }

    MutableGeneration publish(String key) throws Exception {
      long generation =
          store
              .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
              .firstInclusive();
      try (var batch = store.newBatch()) {
        Digest payload =
            batch.put("immutable original".getBytes(StandardCharsets.UTF_8), List.of());
        Candidate candidate =
            new Candidate(new CandidateKey(key, "snapshot", FORMAT), payload, payload);
        var identity =
            new MutableGeneration(namespace, generation, new Digest("ac".repeat(32)), candidate);
        try (var ready = batch.completeMutable(identity, ClearState.NONE)) {
          batch.commit();
          assertThat(await(ready.durableReady())).isEqualTo(candidate);
        }
        return identity;
      }
    }

    @Override
    public void close() throws Exception {
      adapter.failClear = false;
      adapter.failBind = false;
      executor.reject = false;
      store.setClearStateCommitHookForTesting(unused -> {});
      registry.retry();
      executor.all();
      // A failed operation must be delivered by a fence, even if retry already repaired it.
      try {
        await(registry.whenIdle());
      } catch (ExecutionException expected) {
        assertThat(expected.getCause()).isInstanceOf(IOException.class);
      }
      MutableGenerationRegistryTest.close(registry, executor);
      assertThat(registry.snapshot().closed()).isTrue();
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
      store.close();
    }
  }

  @Test
  public void unsupportedMaterializedPublicationFailsClosedAndReleasesItsPrivateValue()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("unsupported-original");
      try (var scope = fixture.registry.admitMaterialized(identity, RESIDENT_BYTES, new Value())) {
        fixture.executor.all();
        assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
        assertThrows(IllegalStateException.class, scope::value);
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(0);
        assertThat(fixture.adapter.binds).isEqualTo(0);
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      }
      fixture.executor.all();
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        await(scope.whenReady());
        assertThat(scope.value().target).isEqualTo("target");
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
      }
    }
  }

  @Test
  public void failedBindingIsNeverReadableAndRetriesTheSamePrivateWrapperAndCapability()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      fixture.adapter.failBind = true;
      try (var scope = fixture.registry.admit(fixture.publish("bind-retry"), RESIDENT_BYTES)) {
        fixture.executor.all();
        var access = fixture.adapter.access;
        assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
        assertThrows(IllegalStateException.class, scope::value);
        assertThrows(IllegalStateException.class, access::checkReadable);
        assertThrows(IllegalStateException.class, () -> access.clear(ClearState.ALL));
        fixture.adapter.failBind = false;
        fixture.registry.retry();
        fixture.executor.all();
        await(scope.whenReady());
        access.checkReadable();
        assertThat(fixture.adapter.access).isSameInstanceAs(access);
        assertThat(fixture.adapter.binds).isEqualTo(2);
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
        assertThat(scope.value().target).isEqualTo("target");
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
        await(fixture.registry.whenIdle());
      }
    }
  }

  @Test
  public void sameGenerationHasOneCanonicalValueAndOneStoreAuthority() throws Exception {
    try (var fixture = new Fixture(2, 1 << 20)) {
      var identity = fixture.publish("same");
      assertThrows(
          IOException.class,
          () ->
              new MutableGenerationRegistry<>(
                  fixture.store, new Adapter(), fixture.executor, fixture.budget, 2));
      assertThrows(IOException.class, fixture.store::close);
      assertThrows(
          IOException.class, () -> fixture.store.advanceClearState(identity, ClearState.ALL));
      try (var first = fixture.registry.admit(identity, RESIDENT_BYTES);
          var second = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        assertThrows(IOException.class, () -> fixture.registry.admit(identity, RESIDENT_BYTES + 1));
        var bad =
            new MutableGeneration(
                identity.namespace(),
                identity.generation(),
                identity.nativeKey(),
                new Candidate(
                    new CandidateKey("same", "snapshot", "another-adapter"),
                    identity.candidate().value(),
                    identity.candidate().certificate()));
        assertThrows(IOException.class, () -> fixture.registry.admit(bad, RESIDENT_BYTES));
        fixture.executor.all();
        await(first.whenReady());
        await(second.whenReady());
        assertThat(first.value()).isSameInstanceAs(second.value());
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
      }
      fixture.executor.all();
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
      close(fixture.registry, fixture.executor);
      var replacement =
          new MutableGenerationRegistry<>(
              fixture.store, new Adapter(), fixture.executor, fixture.budget, 1);
      close(replacement, fixture.executor);
    }
  }

  @Test
  public void scopedTurnoverNeedsNoGcOrCompletedGenerationMapAtGrowingSizes() throws Exception {
    for (int size : new int[] {128, 512, 2048}) {
      try (var fixture = new Fixture(2, 8192)) {
        var identity = fixture.publish("turnover");
        for (int i = 0; i < size; i++) {
          try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
            fixture.executor.all();
            await(scope.whenReady());
            assertThat(scope.value().target).isEqualTo("target");
          }
          fixture.executor.all();
          assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
          assertThat(fixture.budget.snapshot().usedBytes())
              .isEqualTo(fixture.registry.snapshot().controlBytes());
        }
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(size);
        assertThat(fixture.registry.snapshot().peakCells()).isEqualTo(1);
        assertThat(fixture.executor.peak).isEqualTo(1);
      }
    }
  }

  @Test
  public void escapedWrapperRetainsChargedCapacityAndBlocksTeardownUntilExplicitRelease()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("escaped");
      var other = fixture.publish("other");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      Value raw = scope.value();
      try (var escaped = scope.escape()) {
        scope.close();
        assertThat(escaped.value()).isSameInstanceAs(raw);
        assertThat(fixture.registry.snapshot().escapes()).isEqualTo(1);
        assertThat(fixture.budget.snapshot().usedBytes()).isGreaterThan(RESIDENT_BYTES);
        assertThrows(IOException.class, () -> fixture.registry.admit(other, RESIDENT_BYTES));
        var clear = escaped.clear(ClearState.ALL);
        assertThat(raw.packages).isNull();
        assertThat(raw.target).isNull();
        assertThat(clear.isDone()).isFalse();
        fixture.executor.all();
        await(clear);
        var closing = fixture.registry.closeAsync();
        assertThat(closing.isDone()).isFalse();
        assertThrows(IOException.class, () -> fixture.registry.admit(identity, RESIDENT_BYTES));
      }
      close(fixture.registry, fixture.executor);
      assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.ALL);
    }
  }

  @Test
  public void everyScopeAndEscapeConsumesAdmissionBeforeAllocation() throws Exception {
    try (var fixture = new Fixture(2, 6500)) {
      var identity = fixture.publish("tokens");
      try (var first = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        long initial = fixture.budget.snapshot().usedBytes();
        var additional = new ArrayList<MutableGenerationRegistry<Value>.Scope>();
        try {
          for (int i = 0; i < 32; i++) {
            try {
              additional.add(fixture.registry.admit(identity, RESIDENT_BYTES));
            } catch (IOException full) {
              break;
            }
          }
          assertThat(additional).isNotEmpty();
          assertThat(additional.size()).isLessThan(32);
          assertThrows(IOException.class, first::escape);
          assertThat(fixture.budget.snapshot().usedBytes())
              .isEqualTo(initial + 128L * additional.size());
        } finally {
          additional.forEach(scope -> scope.close());
        }
        assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(initial);
        try (var escaped = first.escape()) {
          assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(initial + 128);
          assertThat(escaped.value()).isSameInstanceAs(first.value());
        }
      }
    }
  }

  @Test
  public void pausedDecodeAppliesConcurrentClearBeforeAnyValueIsExposed() throws Exception {
    try (var fixture = new Fixture(2, 8192)) {
      var identity = fixture.publish("paused");
      fixture.adapter.decodeEntered = new CountDownLatch(1);
      fixture.adapter.decodeRelease = new CountDownLatch(1);
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        var failure = new AtomicReference<Throwable>();
        Thread worker = worker(fixture.executor, failure);
        assertThat(fixture.adapter.decodeEntered.await(10, TimeUnit.SECONDS)).isTrue();
        try {
          var clear = scope.clear(ClearState.ALL);
          assertThat(scope.whenReady().isDone()).isFalse();
          assertThrows(IllegalStateException.class, scope::value);
          assertThat(clear.isDone()).isFalse();
          assertThat(fixture.registry.snapshot().tasks()).isEqualTo(1);
        } finally {
          fixture.adapter.decodeRelease.countDown();
        }
        join(worker, failure);
        fixture.executor.all();
        await(scope.whenReady());
        assertThat(scope.value().target).isNull();
        assertThat(scope.value().packages).isNull();
        assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.ALL);
      }
    }
  }

  @Test
  public void failedDurableClearKeepsExactDebtAndItsFailureUntilAReportingFence() throws Exception {
    for (var point : SqliteCompletionStore.GraphOwnerCommitPoint.values()) {
      try (var fixture = new Fixture(1, 8192)) {
        var identity = fixture.publish("durable-" + point);
        var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
        fixture.executor.all();
        Value raw = scope.value();
        fixture.store.setClearStateCommitHookForTesting(
            reached -> {
              if (reached == point) {
                throw new IllegalStateException("injected durable clear " + point);
              }
            });
        var clear = scope.clear(ClearState.ALL);
        assertThat(raw.target).isNull();
        fixture.executor.all();
        assertThrows(ExecutionException.class, () -> await(clear));
        assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
        assertThrows(IllegalStateException.class, scope::value);
        scope.close();
        assertThat(fixture.registry.snapshot().cells()).isEqualTo(1);
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
        fixture.store.setClearStateCommitHookForTesting(unused -> {});
        fixture.registry.retry();
        fixture.executor.all();
        assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.ALL);
        // Success of retry cannot erase the failure that no drain has reported yet.
        assertThat(fixture.registry.snapshot().cells()).isEqualTo(1);
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
        fixture.executor.all();
        await(fixture.registry.whenIdle());
        assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
        assertThat(fixture.budget.snapshot().usedBytes())
            .isEqualTo(fixture.registry.snapshot().controlBytes());
      }
    }
  }

  @Test
  public void physicalClearFailureFencesReadinessAndRepairsTheSameCanonicalWrapper()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("physical");
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        Value original = scope.value();
        fixture.adapter.failClear = true;
        assertThrows(ExecutionException.class, () -> await(scope.clear(ClearState.PACKAGES)));
        assertThat(original.packages).isNull();
        assertThrows(IllegalStateException.class, scope::value);
        assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
        assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.NONE);
        fixture.adapter.failClear = false;
        fixture.registry.retry();
        fixture.executor.all();
        await(scope.whenReady());
        assertThat(scope.value()).isSameInstanceAs(original);
        assertThat(scope.value().target).isEqualTo("target");
        assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.PACKAGES);
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      }
    }
  }

  @Test
  public void executorRejectionRetainsTheOriginalOwnerForRetry() throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("rejected");
      fixture.executor.reject = true;
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
        assertThat(fixture.registry.snapshot().cells()).isEqualTo(1);
        assertThat(fixture.registry.snapshot().tasks()).isEqualTo(0);
        assertThat(fixture.budget.snapshot().usedBytes()).isGreaterThan(0);
        fixture.executor.reject = false;
        fixture.registry.retry();
        fixture.executor.all();
        await(scope.whenReady());
        assertThat(scope.value().target).isEqualTo("target");
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      }
    }
  }

  @Test
  public void retiredIdentityCannotReadOrClearAnIdenticalReplacement() throws Exception {
    try (var fixture = new Fixture(2, 16384)) {
      var original = fixture.publish("replace");
      try (var scope = fixture.registry.admit(original, RESIDENT_BYTES)) {
        fixture.executor.all();
        var clear = scope.clear(ClearState.ALL);
        fixture.executor.all();
        await(clear);
      }
      fixture.executor.all();
      assertThat(fixture.store.removeMutableGeneration(original)).isTrue();
      var replacement = fixture.publish("replace");
      assertThat(replacement.candidate()).isEqualTo(original.candidate());
      try (var stale = fixture.registry.admit(original, RESIDENT_BYTES);
          var current = fixture.registry.admit(replacement, RESIDENT_BYTES)) {
        var unvalidatedClear = stale.clear(ClearState.ALL);
        fixture.executor.all();
        assertThrows(ExecutionException.class, () -> await(unvalidatedClear));
        assertThrows(ExecutionException.class, () -> await(stale.whenReady()));
        assertThrows(ExecutionException.class, () -> await(stale.clear(ClearState.ALL)));
        assertThrows(IllegalStateException.class, stale::value);
        await(current.whenReady());
        assertThat(current.value().target).isEqualTo("target");
        assertThat(current.value().packages).isEqualTo("packages");
        assertThat(fixture.store.readClearState(replacement)).isEqualTo(ClearState.NONE);
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(2);
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      }
    }
  }

  @Test
  public void durableMaskIsAppliedToFreshWrappersAfterStoreAndAuthorityReopen() throws Exception {
    Path database;
    MutableGeneration identity;
    try (var fixture = new Fixture(1, 8192)) {
      database = fixture.database;
      identity = fixture.publish("reopen");
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        var clear = scope.clear(ClearState.PACKAGES);
        fixture.executor.all();
        await(clear);
      }
    }
    try (var store = SqliteCompletionStore.open(database, 1 << 20, 128)) {
      var executor = new ManualExecutor();
      var budget = new ByteBudget(8192);
      var registry = new MutableGenerationRegistry<>(store, new Adapter(), executor, budget, 1);
      try (var scope = registry.admit(identity, RESIDENT_BYTES)) {
        executor.all();
        await(scope.whenReady());
        assertThat(scope.value().packages).isNull();
        assertThat(scope.value().target).isEqualTo("target");
        assertThat(registry.snapshot().decodes()).isEqualTo(1);
      }
      close(registry, executor);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void closeDuringDecodeWaitsForPinAndCanonicalHandoffWithoutGc() throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("closing");
      fixture.adapter.decodeEntered = new CountDownLatch(1);
      fixture.adapter.decodeRelease = new CountDownLatch(1);
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      var failure = new AtomicReference<Throwable>();
      Thread worker = worker(fixture.executor, failure);
      assertThat(fixture.adapter.decodeEntered.await(10, TimeUnit.SECONDS)).isTrue();
      ListenableFuture<Void> closing;
      try {
        scope.close();
        closing = fixture.registry.closeAsync();
        assertThat(closing.isDone()).isFalse();
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
        assertThrows(IOException.class, fixture.store::close);
      } finally {
        fixture.adapter.decodeRelease.countDown();
      }
      join(worker, failure);
      fixture.executor.all();
      await(closing);
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void cancellationDoesNotCancelSharedWorkOrAcknowledgeADroppedFailure() throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("cancelled");
      try (var first = fixture.registry.admit(identity, RESIDENT_BYTES);
          var second = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        assertThat(first.whenReady().cancel(false)).isTrue();
        fixture.executor.all();
        await(second.whenReady());
        assertThat(first.value()).isSameInstanceAs(second.value());
        fixture.store.setClearStateCommitHookForTesting(
            unused -> {
              throw new IllegalStateException("unreported cancelled-fence failure");
            });
        var clear = first.clear(ClearState.ALL);
        var cancelledFence = fixture.registry.whenIdle();
        assertThat(cancelledFence.cancel(false)).isTrue();
        fixture.executor.all();
        assertThrows(ExecutionException.class, () -> await(clear));
        fixture.store.setClearStateCommitHookForTesting(unused -> {});
        fixture.registry.retry();
        fixture.executor.all();
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
        await(fixture.registry.whenIdle());
      }
    }
  }

  @Test
  public void fullThirtyTwoCellFailureSetRetriesWithoutNewAdmissionOrCleanupQueue()
      throws Exception {
    try (var fixture = new Fixture(32, 1 << 20)) {
      var scopes = new ArrayList<MutableGenerationRegistry<Value>.Scope>();
      var failures = new ArrayList<ListenableFuture<Void>>();
      try {
        for (int i = 0; i < 32; i++) {
          scopes.add(fixture.registry.admit(fixture.publish("full-" + i), RESIDENT_BYTES));
        }
        fixture.executor.all();
        fixture.store.setClearStateCommitHookForTesting(
            unused -> {
              throw new IllegalStateException("all owned slots failed");
            });
        for (var scope : scopes) {
          failures.add(scope.clear(ClearState.ALL));
        }
        fixture.executor.all();
        for (var failure : failures) {
          assertThrows(ExecutionException.class, () -> await(failure));
        }
      } finally {
        scopes.forEach(scope -> scope.close());
      }
      var extra = fixture.publish("extra");
      assertThrows(IOException.class, () -> fixture.registry.admit(extra, RESIDENT_BYTES));
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(32);
      fixture.store.setClearStateCommitHookForTesting(unused -> {});
      fixture.registry.retry();
      fixture.executor.all();
      assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      fixture.executor.all();
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
      assertThat(fixture.executor.peak).isAtMost(32);
      try (var scope = fixture.registry.admit(extra, RESIDENT_BYTES)) {
        fixture.executor.all();
        await(scope.whenReady());
        assertThat(scope.value().target).isEqualTo("target");
      }
    }
  }

  @Test
  public void strongerClearDuringDurableWriteSharesOneTaskAndWaitsForTheStrongerMask()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("coalesced");
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        fixture.store.setClearStateCommitHookForTesting(
            point -> {
              if (point == SqliteCompletionStore.GraphOwnerCommitPoint.BEFORE_COMMIT) {
                entered.countDown();
                try {
                  assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException(e);
                }
              }
            });
        var first = scope.clear(ClearState.PACKAGES);
        var failure = new AtomicReference<Throwable>();
        Thread worker = worker(fixture.executor, failure);
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        ListenableFuture<Void> second;
        try {
          second = scope.clear(ClearState.ALL);
          assertThat(scope.value().target).isNull();
          assertThat(first.isDone()).isFalse();
          assertThat(second.isDone()).isFalse();
          assertThat(fixture.registry.snapshot().tasks()).isEqualTo(1);
        } finally {
          release.countDown();
        }
        join(worker, failure);
        fixture.executor.all();
        await(first);
        await(second);
        assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.ALL);
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
      }
    }
  }

  @Test
  public void retryCannotReplaceTheTerminalSignalWhileAuthorityReleaseIsInProgress()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("terminal-signal");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      fixture.adapter.failClear = true;
      assertThrows(ExecutionException.class, () -> await(scope.clear(ClearState.ALL)));
      fixture.adapter.failClear = false;
      fixture.registry.retry();
      fixture.executor.all();
      // Repair has succeeded, but the first close must still report the retained failure.
      scope.close();
      assertThrows(ExecutionException.class, () -> await(fixture.registry.closeAsync()));
      fixture.executor.next(); // Retire the cell and queue authority release.
      assertThat(fixture.registry.snapshot().finishingClose()).isTrue();
      var failure = new AtomicReference<Throwable>();
      Thread closer;
      synchronized (fixture.store) {
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
        closer = worker(fixture.executor, failure);
        fixture.registry.retry();
        var concurrentClose = fixture.registry.closeAsync();
        assertThat(concurrentClose.isDone()).isTrue();
        assertThrows(ExecutionException.class, () -> await(concurrentClose));
      }
      join(closer, failure);
      close(fixture.registry, fixture.executor);
      assertThat(fixture.registry.snapshot().closed()).isTrue();
    }
  }

  @Test
  public void failureListenerCanRetryBeforeTheFailingWorkerHasRetired() throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("reentrant-retry");
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        fixture.store.setClearStateCommitHookForTesting(
            unused -> {
              fixture.store.setClearStateCommitHookForTesting(ignored -> {});
              throw new IllegalStateException("one-shot durable clear failure");
            });
        var clear = scope.clear(ClearState.ALL);
        clear.addListener(fixture.registry::retry, MoreExecutors.directExecutor());
        fixture.executor.all();
        assertThrows(ExecutionException.class, () -> await(clear));
        await(scope.whenReady());
        assertThat(scope.value().target).isNull();
        assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.ALL);
        assertThat(fixture.registry.snapshot().tasks()).isEqualTo(0);
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      }
    }
  }

  @Test
  public void pausedSourceBoundsAllObserversAndCancellationCannotReturnCreditsEarly()
      throws Exception {
    try (var fixture = new Fixture(1, 1 << 20)) {
      var identity = fixture.publish("observer-cap");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      long baseline = fixture.budget.snapshot().usedBytes();
      var pending = new ArrayList<ListenableFuture<Void>>();
      for (int i = 0; i < 32; i++) {
        pending.add(scope.whenReady());
      }
      long admitted = fixture.budget.snapshot().usedBytes();
      assertThat(admitted).isEqualTo(baseline + 32 * 256);
      for (var observer : pending) {
        assertThat(observer.cancel(false)).isTrue();
      }
      for (int i = 0; i < 128; i++) {
        assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
        // Clear remains monotone even if capacity is unavailable to observe its completion.
        assertThrows(ExecutionException.class, () -> await(scope.clear(ClearState.PACKAGES)));
      }
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(32);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(admitted);
      var drain = fixture.registry.whenIdle();
      assertThat(drain.isDone()).isFalse();
      assertThat(drain.cancel(false)).isTrue();
      var closing = fixture.registry.closeAsync();
      assertThat(closing.isDone()).isFalse();
      for (int i = 0; i < 128; i++) {
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
        assertThrows(ExecutionException.class, () -> await(fixture.registry.closeAsync()));
      }
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(34);
      assertThat(fixture.registry.snapshot().tasks()).isEqualTo(1);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(admitted);
      scope.close();
      fixture.executor.all();
      await(closing);
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(0);
      assertThat(fixture.registry.snapshot().peakObservers()).isEqualTo(34);
      assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.PACKAGES);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void blockedClearObserversAreBoundedAndCompletedReadinessNeedsNoRetainedSlot()
      throws Exception {
    try (var fixture = new Fixture(1, 1 << 20)) {
      var identity = fixture.publish("clear-observers");
      try (var scope = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        long baseline = fixture.budget.snapshot().usedBytes();
        var pending = new ArrayList<ListenableFuture<Void>>();
        for (int i = 0; i < 32; i++) {
          pending.add(scope.clear(ClearState.PACKAGES));
        }
        assertThat(fixture.registry.snapshot().observers()).isEqualTo(32);
        assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(baseline + 32 * 256);
        for (int i = 0; i < 128; i++) {
          await(scope.whenReady());
          assertThrows(ExecutionException.class, () -> await(scope.clear(ClearState.ALL)));
        }
        for (var observer : pending) {
          assertThat(observer.cancel(false)).isTrue();
        }
        assertThat(fixture.registry.snapshot().observers()).isEqualTo(32);
        assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(baseline + 32 * 256);
        var drain = fixture.registry.whenIdle();
        fixture.executor.all();
        await(drain);
        assertThat(fixture.registry.snapshot().observers()).isEqualTo(0);
        assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(baseline);
        assertThat(scope.value().target).isNull();
        assertThat(fixture.store.readClearState(identity)).isEqualTo(ClearState.ALL);
        assertThat(fixture.executor.peak).isEqualTo(1);
      }
    }
  }

  @Test
  public void observerByteExhaustionStillLeavesReservedDrainAndCloseProgress() throws Exception {
    try (var fixture = new Fixture(1, 6500)) {
      var scope = fixture.registry.admit(fixture.publish("observer-bytes"), RESIDENT_BYTES);
      var pending = new ArrayList<ListenableFuture<Void>>();
      for (int i = 0; i < 32; i++) {
        var observer = scope.whenReady();
        if (observer.isDone()) {
          assertThrows(ExecutionException.class, () -> await(observer));
          break;
        }
        pending.add(observer);
      }
      assertThat(pending).isNotEmpty();
      assertThat(pending.size()).isLessThan(32);
      for (var observer : pending) {
        assertThat(observer.cancel(false)).isTrue();
      }
      var drain = fixture.registry.whenIdle();
      var closing = fixture.registry.closeAsync();
      assertThat(drain.isDone()).isFalse();
      assertThat(closing.isDone()).isFalse();
      scope.close();
      fixture.executor.all();
      await(drain);
      await(closing);
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(0);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void controlReservationFailureDoesNotClaimTheStoreAuthority() throws Exception {
    try (var store =
        SqliteCompletionStore.open(
            temporary.newFolder().toPath().resolve("control-admission.db"), 1 << 20, 128)) {
      var executor = new ManualExecutor();
      assertThrows(
          IOException.class,
          () ->
              new MutableGenerationRegistry<>(
                  store, new Adapter(), executor, new ByteBudget(1), 1));
      var budget = new ByteBudget(8192);
      var registry = new MutableGenerationRegistry<>(store, new Adapter(), executor, budget, 1);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(registry.snapshot().controlBytes());
      assertThat(registry.snapshot().controlBytes()).isGreaterThan(0);
      close(registry, executor);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void scopeAndEscapeCloseReturnWhileStoreMonitorIsPaused() throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("async-pin-close");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      var escape = scope.escape();
      var callerReturned = new CountDownLatch(1);
      var failure = new AtomicReference<Throwable>();
      Thread caller;
      Thread retirement;
      ListenableFuture<Void> closing;
      synchronized (fixture.store) {
        caller =
            worker(
                () -> {
                  scope.close();
                  escape.close();
                  callerReturned.countDown();
                },
                failure);
        assertThat(callerReturned.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(fixture.registry.snapshot().retirements()).isEqualTo(1);
        assertThat(fixture.registry.snapshot().cells()).isEqualTo(1);
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
        assertThat(
                assertThrows(
                    IOException.class, () -> fixture.registry.admit(identity, RESIDENT_BYTES)))
            .hasMessageThat()
            .contains("retiring");
        retirement = worker(fixture.executor, failure);
        closing = fixture.registry.closeAsync();
        assertThat(closing.isDone()).isFalse();
        assertThat(fixture.registry.snapshot().closed()).isFalse();
        assertThrows(IOException.class, fixture.store::close);
      }
      join(caller, failure);
      join(retirement, failure);
      fixture.executor.all();
      await(closing);
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void rejectedPinRetirementRetainsItsExactCellPinAndCreditsForRetry() throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("rejected-pin-close");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      fixture.executor.reject = true;
      scope.close();
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(1);
      assertThat(fixture.registry.snapshot().retirements()).isEqualTo(1);
      assertThat(fixture.registry.snapshot().tasks()).isEqualTo(0);
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
      assertThat(fixture.budget.snapshot().usedBytes())
          .isGreaterThan(fixture.registry.snapshot().controlBytes());
      assertThrows(IOException.class, () -> fixture.registry.admit(identity, RESIDENT_BYTES));
      assertThrows(
          ExecutionException.class,
          () -> await(fixture.registry.whenRetirementAllowsAdmission(identity)));
      assertThat(fixture.store.removeMutableGeneration(identity)).isFalse();
      fixture.executor.reject = false;
      fixture.registry.retry();
      fixture.executor.all();
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(1);
      // Successful physical retry cannot hide the still-unreported retirement failure.
      assertThrows(
          ExecutionException.class,
          () -> await(fixture.registry.whenRetirementAllowsAdmission(identity)));
      assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      fixture.executor.all();
      await(fixture.registry.whenIdle());
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
      assertThat(fixture.registry.snapshot().retirements()).isEqualTo(0);
      await(fixture.registry.whenRetirementAllowsAdmission(identity));
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
      try (var replacement = fixture.registry.admit(identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        await(replacement.whenReady());
        assertThat(replacement.value().target).isEqualTo("target");
      }
    }
  }

  @Test
  public void exactRetirementObserversAreBoundedAndCancellationKeepsCreditUntilDetachment()
      throws Exception {
    try (var fixture = new Fixture(1, 1 << 20)) {
      var identity = fixture.publish("retirement-observers");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      scope.close();
      long baseline = fixture.budget.snapshot().usedBytes();
      var waits = new ArrayList<ListenableFuture<Void>>();
      for (int i = 0; i < 32; i++) {
        waits.add(fixture.registry.whenRetirementAllowsAdmission(identity));
      }
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(32);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(baseline + 32 * 256);
      for (var wait : waits) {
        assertThat(wait.cancel(false)).isTrue();
      }
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(32);
      assertThrows(
          ExecutionException.class,
          () -> await(fixture.registry.whenRetirementAllowsAdmission(identity)));
      assertThrows(
          MutableGenerationRegistry.RetirementPendingException.class,
          () -> fixture.registry.admit(identity, RESIDENT_BYTES));
      fixture.executor.all();
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(0);
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
      assertThat(fixture.budget.snapshot().usedBytes())
          .isEqualTo(fixture.registry.snapshot().controlBytes());
      await(fixture.registry.whenRetirementAllowsAdmission(identity));
    }
  }

  @Test
  public void exactRetirementNotificationDoesNotWaitForUnrelatedPayloadWork() throws Exception {
    try (var fixture = new Fixture(2, 1 << 20)) {
      var identity = fixture.publish("retiring");
      var other = fixture.publish("unrelated-hydration");
      var first = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      first.close();
      var retired = fixture.registry.whenRetirementAllowsAdmission(identity);
      try (var second = fixture.registry.admit(other, RESIDENT_BYTES)) {
        var ready = second.whenReady();
        fixture.executor.next(); // Only the exact first generation's pin retirement.
        await(retired);
        assertThat(ready.isDone()).isFalse();
        assertThat(fixture.registry.snapshot().tasks()).isEqualTo(1);
        fixture.executor.all();
        await(ready);
      }
    }
  }

  @Test
  public void cancelledCloseCannotHideRejectedAuthorityRetirementAfterSuccessfulRetry()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("rejected-authority-close");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      scope.close(); // Pin retirement has an admitted queued task.
      var firstClose = fixture.registry.closeAsync();
      assertThat(firstClose.cancel(false)).isTrue();
      fixture.executor.reject = true;
      fixture.executor.next(); // Pin closes; the subsequent authority task is rejected.
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
      assertThat(fixture.registry.snapshot().closed()).isFalse();
      assertThat(fixture.registry.snapshot().tasks()).isEqualTo(0);
      assertThat(fixture.budget.snapshot().usedBytes())
          .isEqualTo(fixture.registry.snapshot().controlBytes());
      assertThrows(IOException.class, fixture.store::close);
      fixture.executor.reject = false;
      fixture.registry.retry();
      fixture.executor.all();
      assertThat(fixture.registry.snapshot().closed()).isTrue();
      assertThat(fixture.budget.snapshot().usedBytes()).isGreaterThan(0);
      assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
      await(fixture.registry.closeAsync());
    }
  }

  @Test
  public void publicCloseSuccessAlreadyHasZeroCreditsWhileItsCallbackKeepsExecutorBusy()
      throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var closing = fixture.registry.closeAsync();
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      closing.addListener(
          () -> {
            entered.countDown();
            try {
              assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(e);
            }
          },
          MoreExecutors.directExecutor());
      var failure = new AtomicReference<Throwable>();
      Thread executor = worker(fixture.executor, failure);
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        await(closing);
        assertThat(executor.isAlive()).isTrue();
        assertThat(fixture.registry.snapshot().closed()).isTrue();
        assertThat(fixture.registry.snapshot().observers()).isEqualTo(0);
        assertThat(fixture.registry.snapshot().controlBytes()).isEqualTo(0);
        assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
        await(fixture.registry.closeAsync());
      } finally {
        release.countDown();
      }
      join(executor, failure);
    }
  }

  @Test
  public void scopeAndEscapeCountsStayOwnedUntilTheirRefundCallbacksReturn() throws Exception {
    for (boolean useEscape : new boolean[] {false, true}) {
      try (var fixture = new Fixture(1, 8192)) {
        var identity = fixture.publish("token-refund-" + useEscape);
        var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
        fixture.executor.all();
        var escape = useEscape ? scope.escape() : null;
        if (useEscape) {
          scope.close();
        }
        var refundEntered = new CountDownLatch(1);
        var refundRelease = new CountDownLatch(1);
        fixture
            .budget
            .whenAvailable(fixture.budget.snapshot().limitBytes())
            .addListener(
                () -> pauseRefund(refundEntered, refundRelease), MoreExecutors.directExecutor());
        var failure = new AtomicReference<Throwable>();
        Thread caller =
            worker(
                () -> {
                  if (escape == null) {
                    scope.close();
                  } else {
                    escape.close();
                  }
                },
                failure);
        ListenableFuture<Void> closing;
        try {
          assertThat(refundEntered.await(10, TimeUnit.SECONDS)).isTrue();
          closing = fixture.registry.closeAsync();
          fixture.executor.all();
          assertThat(fixture.registry.snapshot().owners()).isEqualTo(1);
          assertThat(fixture.registry.snapshot().escapes()).isEqualTo(useEscape ? 1 : 0);
          assertThat(fixture.registry.snapshot().closed()).isFalse();
          assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
          assertThat(closing.isDone()).isFalse();
        } finally {
          refundRelease.countDown();
        }
        join(caller, failure);
        fixture.executor.all();
        await(closing);
        assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
      }
    }
  }

  @Test
  public void observerCountStaysOwnedUntilItsRefundCallbackReturns() throws Exception {
    try (var fixture = new Fixture(1, 8192)) {
      var identity = fixture.publish("observer-refund");
      var scope = fixture.registry.admit(identity, RESIDENT_BYTES);
      fixture.executor.all();
      var firstClear = scope.clear(ClearState.PACKAGES);
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(1);
      var refundEntered = new CountDownLatch(1);
      var refundRelease = new CountDownLatch(1);
      fixture
          .budget
          .whenAvailable(fixture.budget.snapshot().limitBytes())
          .addListener(
              () -> pauseRefund(refundEntered, refundRelease), MoreExecutors.directExecutor());
      fixture.adapter.failClear = true;
      var failure = new AtomicReference<Throwable>();
      Thread caller =
          worker(
              () -> {
                assertThrows(ExecutionException.class, () -> await(scope.clear(ClearState.ALL)));
              },
              failure);
      ListenableFuture<Void> closing;
      try {
        assertThat(refundEntered.await(10, TimeUnit.SECONDS)).isTrue();
        assertThrows(ExecutionException.class, () -> await(firstClear));
        scope.close();
        assertThrows(ExecutionException.class, () -> await(fixture.registry.closeAsync()));
        fixture.adapter.failClear = false;
        fixture.registry.retry();
        fixture.executor.all();
        assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
        assertThat(fixture.registry.snapshot().observers()).isEqualTo(1);
        assertThat(fixture.registry.snapshot().closed()).isFalse();
        closing = fixture.registry.closeAsync();
        assertThat(closing.isDone()).isFalse();
      } finally {
        refundRelease.countDown();
      }
      join(caller, failure);
      fixture.executor.all();
      await(closing);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  private static void pauseRefund(CountDownLatch entered, CountDownLatch release) {
    entered.countDown();
    try {
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static Thread worker(ManualExecutor executor, AtomicReference<Throwable> failure) {
    return worker(executor::next, failure);
  }

  private static Thread worker(Runnable action, AtomicReference<Throwable> failure) {
    Thread result =
        new Thread(
            () -> {
              try {
                action.run();
              } catch (Throwable caught) {
                failure.set(caught);
              }
            },
            "mutable-generation-test-worker");
    result.start();
    return result;
  }

  private static void join(Thread worker, AtomicReference<Throwable> failure) throws Exception {
    worker.join(TimeUnit.SECONDS.toMillis(10));
    assertThat(worker.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
  }

  private static <T> T await(ListenableFuture<T> future) throws Exception {
    return future.get(10, TimeUnit.SECONDS);
  }

  private static void close(MutableGenerationRegistry<?> registry, ManualExecutor executor)
      throws Exception {
    executor.all();
    var closing = registry.closeAsync();
    executor.all();
    await(closing);
  }
}
