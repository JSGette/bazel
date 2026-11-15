// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static org.junit.Assert.assertThrows;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.lib.skywalker.MutableGenerationRegistry;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphSequence;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.MutableGeneration;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact shared mutable values behind independent read pins, with bounded retirement ownership. */
@RunWith(JUnit4.class)
public final class MutableValueReadBridgeTest {
  private static final String FORMAT = "mutable-read-bridge-test-v1";
  private static final long RESIDENT_BYTES = 512;
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  private static final class Value implements SkyValue {
    private MutableGenerationRegistry.MutationAccess access;
    private String target = "target";
    private String packages = "packages";

    String target() {
      access.checkReadable();
      return target;
    }

    void clear(ClearState state) {
      access.clear(state);
    }
  }

  private static final class Adapter implements MutableGenerationRegistry.Adapter<Value> {
    volatile boolean failClear;
    volatile CountDownLatch entered;
    volatile CountDownLatch release;

    @Override
    public String formatId() {
      return FORMAT;
    }

    @Override
    public Value decode(SqliteCompletionStore store, SqliteCompletionStore.Pin pin)
        throws Exception {
      if (entered != null) {
        entered.countDown();
        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      }
      return new Value();
    }

    @Override
    public void validateMaterialized(
        Value value, SqliteCompletionStore store, SqliteCompletionStore.Pin pin)
        throws IOException {
      if (!"target".equals(value.target)) {
        throw new IOException("wrong private fixture value");
      }
    }

    @Override
    public void bind(Value value, MutableGenerationRegistry.MutationAccess access) {
      value.access = access;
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
        throw new IllegalStateException("injected physical mutation failure");
      }
    }
  }

  private final class Fixture implements AutoCloseable {
    final SqliteCompletionStore store;
    final ExecutorService io = Executors.newSingleThreadExecutor();
    final Adapter adapter = new Adapter();
    final ByteBudget resident = new ByteBudget(1 << 20);
    final ByteBudget readers = new ByteBudget(1 << 20);
    final MutableGenerationRegistry<Value> generations;
    final MutableValueReadBridge<Value> bridge;
    final MutableGeneration identity;
    final SkyValueReference reference;
    final List<SkyValueReference.ReadScope> scopes = new ArrayList<>();

    Fixture() throws Exception {
      store =
          SqliteCompletionStore.open(
              temporary.newFolder().toPath().resolve("mutable.db"), 1 << 20, 128);
      var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      store.registerGraphNamespace(namespace);
      long generation =
          store
              .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
              .firstInclusive();
      try (var batch = store.newBatch()) {
        Digest payload = batch.put(new byte[] {1, 2, 3}, List.of());
        var candidate =
            new Candidate(new CandidateKey("target", "source", FORMAT), payload, payload);
        identity =
            new MutableGeneration(namespace, generation, new Digest("ab".repeat(32)), candidate);
        try (var prepared = batch.completeMutable(identity, ClearState.NONE)) {
          batch.commit();
          await(prepared.durableReady());
        }
      }
      generations = new MutableGenerationRegistry<>(store, adapter, io, resident, 1);
      bridge = new MutableValueReadBridge<>(generations, readers);
      reference = bridge.reference(identity, RESIDENT_BYTES);
    }

    SkyValueReference.ReadScope open() {
      var scope = reference.openReadScope();
      scopes.add(scope);
      return scope;
    }

    @Override
    public void close() throws Exception {
      adapter.failClear = false;
      if (adapter.release != null) {
        adapter.release.countDown();
      }
      generations.retry();
      for (var scope : scopes) {
        await(scope.closeAsync());
      }
      await(bridge.closeAsync());
      try {
        await(generations.whenIdle());
      } catch (ExecutionException failure) {
        assertThat(failure.getCause()).isInstanceOf(IOException.class);
      }
      await(generations.whenIdle());
      await(generations.closeAsync());
      io.shutdown();
      assertThat(io.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
      assertThat(generations.snapshot().cells()).isEqualTo(0);
      assertThat(readers.snapshot().usedBytes()).isEqualTo(0);
      assertThat(resident.snapshot().usedBytes()).isEqualTo(0);
      store.close();
    }
  }

  private static <T> T await(ListenableFuture<T> future) throws Exception {
    return future.get(10, TimeUnit.SECONDS);
  }

  @Test(timeout = 30000)
  public void deferredPublicationAdmitsReaderBeforeWaitingAndCannotBorrow() throws Exception {
    try (var f = new Fixture()) {
      var ready = SettableFuture.<MutableGeneration>create();
      var reference = f.bridge.referenceWhenPublished(ready, RESIDENT_BYTES, 256);
      assertThrows(IllegalStateException.class, reference::acquireResident);
      assertThrows(IllegalStateException.class, reference::requestResident);
      assertThrows(IllegalStateException.class, reference::readBlocking);
      var scope = reference.openReadScope();
      f.scopes.add(scope);
      assertThat(f.readers.snapshot().usedBytes()).isGreaterThan(0);
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
      assertThat(scope.acquireResident()).isNull();
      var requested = scope.requestResident();
      assertThat(requested.isDone()).isFalse();
      ready.set(f.identity);
      await(requested);
      try (var lease = scope.acquireResident()) {
        assertThat(((Value) lease.value()).target()).isEqualTo("target");
      }
    }
  }

  @Test(timeout = 30000)
  public void closingDeferredReaderOwnsLateAcquisitionWithoutCancelingProducer() throws Exception {
    try (var f = new Fixture()) {
      var ready = SettableFuture.<MutableGeneration>create();
      var scope = f.bridge.referenceWhenPublished(ready, RESIDENT_BYTES, 256).openReadScope();
      var retired = scope.closeAsync();
      assertThat(ready.isCancelled()).isFalse();
      ready.set(f.identity);
      await(retired);
      assertThat(f.readers.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test(timeout = 30000)
  public void failedAndCanceledPublicationCannotProduceAValue() throws Exception {
    try (var f = new Fixture()) {
      for (boolean cancel : List.of(false, true)) {
        var ready = SettableFuture.<MutableGeneration>create();
        var scope = f.bridge.referenceWhenPublished(ready, RESIDENT_BYTES, 256).openReadScope();
        var requested = scope.requestResident();
        if (cancel) {
          ready.cancel(false);
        } else {
          ready.setException(new IOException("durable publication failed"));
        }
        assertThrows(ExecutionException.class, () -> await(requested));
        await(scope.closeAsync());
        assertThat(f.generations.snapshot().cells()).isEqualTo(0);
        assertThat(f.readers.snapshot().usedBytes()).isEqualTo(0);
      }
    }
  }

  @Test(timeout = 30000)
  public void descriptorsAndDiagnosticsOwnNoCellsAndTwoReadsShareOneCanonicalGeneration()
      throws Exception {
    try (var f = new Fixture()) {
      long bytes = f.resident.snapshot().usedBytes();
      for (int i = 0; i < 10000; i++) {
        assertThat(f.reference.residencyForDiagnostics())
            .isEqualTo(SkyValueReference.Residency.NONRESIDENT);
      }
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
      assertThat(f.generations.snapshot().tasks()).isEqualTo(0);
      assertThat(f.resident.snapshot().usedBytes()).isEqualTo(bytes);
      assertThat(f.readers.snapshot().usedBytes()).isEqualTo(0);
      assertThrows(IllegalStateException.class, f.reference::acquireResident);
      assertThrows(IllegalStateException.class, f.reference::requestResident);
      assertThrows(IllegalStateException.class, f.reference::readBlocking);
      assertThat(f.bridge.activeReadsForTesting()).isEqualTo(0);
      var first = f.open();
      var second = f.open();
      await(first.requestResident());
      await(second.requestResident());
      try (var a = first.acquireResident();
          var b = second.acquireResident()) {
        assertThat(a.value()).isSameInstanceAs(b.value());
        assertThat(((Value) a.value()).target()).isEqualTo("target");
        assertThat(f.reference.residencyForDiagnostics())
            .isEqualTo(SkyValueReference.Residency.RESIDENT);
        assertThat(f.generations.snapshot().owners()).isEqualTo(2);
        assertThat(f.generations.snapshot().decodes()).isEqualTo(1);
        var retired = first.closeAsync();
        assertThat(retired.isDone()).isFalse();
        assertThrows(SkyValueReference.UnavailableException.class, first::acquireResident);
        a.close();
        await(retired);
        assertThat(((Value) b.value()).target()).isEqualTo("target");
        assertThat(f.generations.snapshot().owners()).isEqualTo(1);
      }
      await(second.closeAsync());
      await(f.generations.whenIdle());
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
    }
  }

  @Test(timeout = 30000)
  public void cancelledReadinessAndClosingScopeCannotCancelSharedColdHydration() throws Exception {
    try (var f = new Fixture()) {
      f.adapter.entered = new CountDownLatch(1);
      f.adapter.release = new CountDownLatch(1);
      var first = f.open();
      var cancelled = first.requestResident();
      assertThat(f.adapter.entered.await(10, TimeUnit.SECONDS)).isTrue();
      var second = f.open();
      var ready = second.requestResident();
      assertThat(first.acquireResident()).isNull();
      assertThat(cancelled.cancel(true)).isTrue();
      var retired = first.closeAsync();
      assertThat(retired.isDone()).isFalse();
      assertThat(ready.isCancelled()).isFalse();
      f.adapter.release.countDown();
      await(ready);
      await(retired);
      try (var lease = second.acquireResident()) {
        assertThat(((Value) lease.value()).target()).isEqualTo("target");
      }
      assertThat(f.generations.snapshot().decodes()).isEqualTo(1);
    }
  }

  @Test(timeout = 30000)
  public void interruptibleHandoffRetiresAfterBackendWorkWithoutCancellingIt() throws Exception {
    try (var f = new Fixture()) {
      f.adapter.entered = new CountDownLatch(1);
      f.adapter.release = new CountDownLatch(1);
      var interrupted = new AtomicBoolean();
      Thread worker =
          new Thread(
              () -> {
                try (var unused = f.reference.acquireBlocking()) {
                  throw new AssertionError("unexpected completed handoff");
                } catch (InterruptedException expected) {
                  interrupted.set(true);
                }
              });
      worker.start();
      try {
        assertThat(f.adapter.entered.await(10, TimeUnit.SECONDS)).isTrue();
        worker.interrupt();
        worker.join(10000);
        assertThat(worker.isAlive()).isFalse();
        assertThat(interrupted.get()).isTrue();
        assertThat(f.bridge.activeReadsForTesting()).isEqualTo(1);
      } finally {
        f.adapter.release.countDown();
        worker.interrupt();
        worker.join(10000);
      }
      await(f.bridge.whenIdle());
      await(f.generations.whenIdle());
      assertThat(f.bridge.activeReadsForTesting()).isEqualTo(0);
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
    }
  }

  @Test(timeout = 30000)
  public void failedMutationFencesLeasesAndAuthorityStillReportsRepairedFailure() throws Exception {
    try (var f = new Fixture()) {
      var scope = f.open();
      await(scope.requestResident());
      try (var lease = scope.acquireResident()) {
        Value value = (Value) lease.value();
        f.adapter.failClear = true;
        assertThrows(IllegalStateException.class, () -> value.clear(ClearState.PACKAGES));
        assertThrows(IllegalStateException.class, lease::value);
        assertThrows(IllegalStateException.class, scope::acquireResident);
        assertThat(f.reference.residencyForDiagnostics())
            .isEqualTo(SkyValueReference.Residency.UNAVAILABLE);
        f.adapter.failClear = false;
        f.generations.retry();
        await(scope.requestResident());
        assertThat(lease.value()).isSameInstanceAs(value);
        assertThat(value.packages).isNull();
        assertThat(value.target()).isEqualTo("target");
        assertThrows(ExecutionException.class, () -> await(f.generations.whenIdle()));
        await(f.generations.whenIdle());
      }
    }
  }

  @Test(timeout = 30000)
  public void thirtyTwoReaderCapacityRecyclesExplicitlyWithoutGcAndCloseWaitsForLeases()
      throws Exception {
    try (var f = new Fixture()) {
      var active = new ArrayList<SkyValueReference.ReadScope>();
      for (int i = 0; i < 32; i++) {
        var scope = f.open();
        await(scope.requestResident());
        active.add(scope);
      }
      assertThrows(DiskBackedProcessableGraph.CapacityException.class, f.reference::openReadScope);
      for (int i = 0; i < 128; i++) {
        await(active.removeFirst().closeAsync());
        var next = f.open();
        await(next.requestResident());
        active.add(next);
        assertThat(f.bridge.activeReadsForTesting()).isEqualTo(32);
      }
      assertThat(f.generations.snapshot().decodes()).isEqualTo(1);
      try (var lease = active.getFirst().acquireResident()) {
        var closed = f.bridge.closeAsync();
        assertThat(closed.isDone()).isFalse();
        assertThrows(
            IllegalStateException.class, () -> f.bridge.reference(f.identity, RESIDENT_BYTES));
        assertThrows(
            DiskBackedProcessableGraph.CapacityException.class, f.reference::openReadScope);
        assertThat(((Value) lease.value()).target()).isEqualTo("target");
      }
      await(f.bridge.closeAsync());
      await(f.generations.whenIdle());
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
      assertThat(f.readers.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test(timeout = 30000)
  public void originalMaterializedWrapperStaysCanonicalThroughReaderHandoffAndDurableClear()
      throws Exception {
    try (var f = new Fixture()) {
      Value original = new Value();
      try (var producer = f.generations.admitMaterialized(f.identity, RESIDENT_BYTES, original)) {
        await(producer.whenReady());
        var scope = f.open();
        await(scope.requestResident());
        try (var lease = scope.acquireResident()) {
          assertThat(lease.value()).isSameInstanceAs(original);
          producer.close();
          original.clear(ClearState.ALL);
          await(f.generations.whenIdle());
          assertThat(original.target()).isNull();
          assertThat(f.generations.snapshot().decodes()).isEqualTo(0);
        }
        await(scope.closeAsync());
      }
      await(f.generations.whenIdle());
      assertThrows(IllegalStateException.class, original::target);
      var cold = f.open();
      await(cold.requestResident());
      try (var lease = cold.acquireResident()) {
        Value restored = (Value) lease.value();
        assertThat(restored).isNotSameInstanceAs(original);
        assertThat(restored.target()).isNull();
        assertThat(restored.packages).isNull();
        assertThat(f.generations.snapshot().decodes()).isEqualTo(1);
      }
    }
  }

  @Test(timeout = 30000)
  public void thirtyTwoLateReadersWaitForRetirementAndShareOneNewGeneration() throws Exception {
    try (var f = new Fixture()) {
      var first = f.open();
      await(first.requestResident());
      var late = new ArrayList<SkyValueReference.ReadScope>();
      var ready = new ArrayList<ListenableFuture<Void>>();
      await(f.generations.whenIdle());
      synchronized (f.store) {
        await(first.closeAsync()); // Logical read cleanup does not wait on the store monitor.
        assertThat(f.generations.snapshot().retirements()).isEqualTo(1);
        for (int i = 0; i < 32; i++) {
          var scope = f.open();
          late.add(scope);
          ready.add(scope.requestResident());
        }
        awaitRetirementObservers(f, ready, 32);
        assertThat(f.generations.snapshot().decodes()).isEqualTo(1);
        assertThat(ready.getFirst().cancel(true)).isTrue();
      }
      // A canceled readiness view never cancels the owner or the exact retirement it is awaiting.
      for (int i = 1; i < ready.size(); i++) {
        await(ready.get(i));
      }
      await(late.getFirst().requestResident());
      try (var firstLease = late.getFirst().acquireResident()) {
        for (var scope : late) {
          try (var lease = scope.acquireResident()) {
            assertThat(lease.value()).isSameInstanceAs(firstLease.value());
          }
        }
        assertThat(f.generations.snapshot().decodes()).isEqualTo(2);
        assertThat(f.generations.snapshot().owners()).isEqualTo(32);
      }
    }
  }

  @Test(timeout = 30000)
  public void closingWhileLateAdmissionWaitsRetainsItsDebtAndFinishesWithoutGc() throws Exception {
    try (var f = new Fixture()) {
      var first = f.open();
      await(first.requestResident());
      ListenableFuture<Void> closing;
      await(f.generations.whenIdle());
      synchronized (f.store) {
        await(first.closeAsync());
        var late = f.open();
        var ready = late.requestResident();
        awaitRetirementObservers(f, List.of(ready), 1);
        closing = f.bridge.closeAsync();
        assertThat(closing.isDone()).isFalse();
        assertThat(f.readers.snapshot().usedBytes()).isGreaterThan(0);
      }
      await(closing);
      await(f.generations.whenIdle());
      assertThat(f.bridge.activeReadsForTesting()).isEqualTo(0);
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
      assertThat(f.readers.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test(timeout = 30000)
  public void sequentialLateReadsNeedNoGlobalRegistryDrainOrForcedGc() throws Exception {
    try (var f = new Fixture()) {
      int successfulReads = 0;
      for (int i = 0; i < 128; i++) {
        var scope = f.open();
        await(scope.requestResident());
        try (var lease = scope.acquireResident()) {
          assertThat(((Value) lease.value()).target()).isEqualTo("target");
          successfulReads++;
        }
        await(scope.closeAsync());
        // Readiness can wake this thread before the registry worker leaves its callback. A new
        // reader may reuse that live cell; closing a scope does not force an otherwise unused
        // decode.
      }
      await(f.generations.whenIdle());
      assertThat(successfulReads).isEqualTo(128);
      assertThat(f.bridge.activeReadsForTesting()).isEqualTo(0);
      assertThat(f.readers.snapshot().usedBytes()).isEqualTo(0);
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
      assertThat(f.generations.snapshot().decodes()).isAtLeast(1);
      assertThat(f.generations.snapshot().decodes()).isAtMost(128);
    }
  }

  @Test(timeout = 30000)
  public void readFromReadinessCallbackReusesCellBeforeRegistryWorkerRetiresIt() throws Exception {
    try (var f = new Fixture()) {
      f.adapter.entered = new CountDownLatch(1);
      f.adapter.release = new CountDownLatch(1);
      var first = f.open();
      var ready = first.requestResident();
      assertThat(f.adapter.entered.await(10, TimeUnit.SECONDS)).isTrue();
      var workerPaused = new CountDownLatch(1);
      var workerRelease = new CountDownLatch(1);
      var callbackExited = SettableFuture.<Void>create();
      ready.addListener(
          () -> {
            try {
              workerPaused.countDown();
              assertThat(workerRelease.await(10, TimeUnit.SECONDS)).isTrue();
              callbackExited.set(null);
            } catch (Throwable failure) {
              callbackExited.setException(failure);
            }
          },
          directExecutor());
      f.adapter.release.countDown();
      try {
        assertThat(workerPaused.await(10, TimeUnit.SECONDS)).isTrue();
        await(ready);
        try (var lease = first.acquireResident()) {
          assertThat(((Value) lease.value()).target()).isEqualTo("target");
        }
        await(first.closeAsync());
        // The independent dispatcher can retire a read and admit its successor while the
        // registry worker is paused before its final retirement check. Neither read owns that task.
        assertThat(f.generations.snapshot().cells()).isEqualTo(1);
        var second = f.open();
        await(second.requestResident());
        try (var lease = second.acquireResident()) {
          assertThat(((Value) lease.value()).target()).isEqualTo("target");
        }
        await(second.closeAsync());
        assertThat(f.generations.snapshot().decodes()).isEqualTo(1);
      } finally {
        workerRelease.countDown();
      }
      await(callbackExited);
      await(f.generations.whenIdle());
      assertThat(f.bridge.activeReadsForTesting()).isEqualTo(0);
      assertThat(f.readers.snapshot().usedBytes()).isEqualTo(0);
      assertThat(f.generations.snapshot().cells()).isEqualTo(0);
      assertThat(f.generations.snapshot().decodes()).isEqualTo(1);
    }
  }

  private static void awaitRetirementObservers(
      Fixture fixture, List<ListenableFuture<Void>> pending, int count) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (fixture.generations.snapshot().observers() < count) {
      for (var future : pending) {
        assertThat(future.isDone()).isFalse();
      }
      assertThat(System.nanoTime()).isLessThan(deadline);
      TimeUnit.MILLISECONDS.sleep(1);
    }
    for (var future : pending) {
      assertThat(future.isDone()).isFalse();
    }
  }
}
