// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ClosePoint;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ExternalValueOwner;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Explicit native evaluator ownership, including nonterminal backend resource failures. */
@RunWith(JUnit4.class)
public final class OwnedGraphEvaluatorTest {
  // These fixtures inject changing external observations and invalidate them across evaluations.
  private static final SkyFunctionName FUNCTION =
      SkyFunctionName.createNonHermetic("OWNED_BACKEND");
  private static final Key ROOT = new Key("root");
  private static final Key CHILD = new Key("child");
  private static final DiskBackedProcessableGraph.Limits LIMITS =
      new DiskBackedProcessableGraph.Limits(1L << 20, 4096, 1024);

  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Test
  public void productionConstructorOwnsDiskWithoutCreatingPoolsAndReopensNativeDependencies()
      throws Exception {
    Path path = path("native.sqlite");
    var source = new AtomicInteger(1);
    var computes = new AtomicInteger();
    SkyFunction function =
        (key, env) -> {
          computes.incrementAndGet();
          if (key.equals(CHILD)) {
            return new Value(source.get());
          }
          Value child = (Value) env.getValue(CHILD);
          return child == null ? null : new Value(child.number() + 10);
        };
    var originalPool = SkyKey.SkyKeyInterner.globalPool;
    var first = disk(path);
    var evaluator = evaluator(first, function, new SequencedRecordingDifferencer());
    assertThat(evaluator.getInMemoryGraph()).isSameInstanceAs(first);
    assertThat(SkyKey.SkyKeyInterner.globalPool).isSameInstanceAs(originalPool);
    assertThat(evaluator.evaluate(List.of(ROOT), context()).get(ROOT)).isEqualTo(new Value(11));
    assertThat(first.getIfPresent(ROOT).getDirectDeps()).containsExactly(CHILD);
    evaluator.prepareForDiscard();
    assertThat(first.isResourceClosedForTesting()).isFalse();
    evaluator.cleanupInterningPools();
    assertThat(first.isResourceClosedForTesting()).isTrue();
    assertThat(SkyKey.SkyKeyInterner.globalPool).isSameInstanceAs(originalPool);
    int originalComputes = computes.get();

    var second = disk(path);
    var changes = new SequencedRecordingDifferencer();
    var reopened = evaluator(second, function, changes);
    try {
      assertThat(reopened.evaluate(List.of(ROOT), context()).get(ROOT)).isEqualTo(new Value(11));
      assertThat(computes.get()).isEqualTo(originalComputes);
      source.set(2);
      changes.invalidate(List.of(CHILD));
      assertThat(reopened.evaluate(List.of(ROOT), context()).get(ROOT)).isEqualTo(new Value(12));
      assertThat(computes.get()).isGreaterThan(originalComputes);
    } finally {
      reopened.cleanupInterningPools();
    }
  }

  @Test
  public void decoratorCannotReplaceTheOwnedBackendAndCloseRunsOnce() throws Exception {
    for (boolean deterministic : List.of(false, true)) {
      Path path = path("decorated-" + deterministic + ".sqlite");
      var backend = disk(path);
      assertThat(backend.nextEvaluationVersion(IntVersion.of(50))).isEqualTo(IntVersion.of(51));
      var closes = new AtomicInteger();
      backend.setCloseHookForTesting(
          point -> {
            if (point == ClosePoint.BEFORE_CONNECTION_CLOSE) {
              closes.incrementAndGet();
            }
          });
      var evaluator = evaluator(backend, (key, env) -> new Value(7));
      decorate(evaluator, deterministic);
      assertThat(evaluator.evaluate(List.of(ROOT), context()).get(ROOT)).isEqualTo(new Value(7));
      assertThat(backend.getIfPresent(ROOT).getVersion()).isEqualTo(IntVersion.of(52));
      evaluator.cleanupInterningPools();
      evaluator.cleanupInterningPools();
      assertThat(closes.get()).isEqualTo(1);
      assertThat(backend.isResourceClosedForTesting()).isTrue();

      var reopened = disk(path);
      var changes = new SequencedRecordingDifferencer();
      changes.invalidate(List.of(ROOT));
      var fresh = evaluator(reopened, (key, env) -> new Value(8), changes);
      decorate(fresh, deterministic);
      try {
        assertThat(fresh.evaluate(List.of(ROOT), context()).get(ROOT)).isEqualTo(new Value(8));
        assertThat(reopened.getIfPresent(ROOT).getVersion()).isEqualTo(IntVersion.of(53));
      } finally {
        fresh.cleanupInterningPools();
      }
    }
  }

  private static void decorate(InMemoryMemoizingEvaluator evaluator, boolean deterministic) {
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph graph) {
            return deterministic
                ? new DeterministicInMemoryGraph(graph, NotifyingHelper.Listener.NULL_LISTENER)
                : new NotifyingInMemoryGraph(graph, NotifyingHelper.Listener.NULL_LISTENER);
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph graph) {
            throw new AssertionError("Only the evaluator graph view is transformed");
          }
        });
  }

  @Test
  public void failedConstructionLeavesBackendWithCaller() throws Exception {
    var backend = disk(path("construction.sqlite"));
    try {
      Map<SkyFunctionName, SkyFunction> invalid = new HashMap<>();
      invalid.put(FUNCTION, null);
      assertThrows(
          NullPointerException.class,
          () ->
              new InMemoryMemoizingEvaluator(
                  invalid,
                  new SequencedRecordingDifferencer(),
                  EvaluationProgressReceiver.NULL,
                  GraphInconsistencyReceiver.THROWING,
                  EventFilter.FULL_STORAGE,
                  new EmittedEventState(),
                  backend));
      assertThat(backend.isResourceClosedForTesting()).isFalse();
      assertThat(backend.snapshot().doneNodes()).isEqualTo(0);
    } finally {
      backend.close();
    }
  }

  @Test
  public void failedLeasesPrecedePoolsAndBackendFailureRetainsOwnerForRetry() throws Exception {
    var backend = new CloseableHeap();
    var reference = new Reference();
    reference.failLease.set(true);
    backend.failClose = true;
    var evaluator = evaluator(backend, (key, env) -> reference);
    assertThrows(RuntimeException.class, () -> evaluator.evaluate(List.of(ROOT), context()));
    for (int i = 0; i < 2; i++) {
      assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
      assertThat(backend.poolCloses).isEqualTo(0);
      assertThat(backend.resourceCloses).isEqualTo(0);
      assertThat(reference.readers.get()).isEqualTo(1);
    }
    reference.failLease.set(false);
    for (int i = 0; i < 2; i++) {
      assertThat(assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools))
          .hasCauseThat()
          .hasMessageThat()
          .contains("injected backend close failure");
      assertThat(evaluator.getInMemoryGraph()).isSameInstanceAs(backend);
      assertThat(backend.poolCloses).isEqualTo(1);
      assertThat(reference.readers.get()).isEqualTo(0);
    }
    backend.failClose = false;
    evaluator.cleanupInterningPools();
    evaluator.cleanupInterningPools();
    assertThat(backend.resourceCloses).isEqualTo(3);
    assertThrows(IllegalStateException.class, () -> evaluator.evaluate(List.of(ROOT), context()));
  }

  @Test
  public void interruptedBackendCloseRestoresInterruptAndCanBeRetried() {
    var backend = new CloseableHeap();
    backend.interruptClose = true;
    var evaluator = evaluator(backend, (key, env) -> new Value(1));
    try {
      assertThat(assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools))
          .hasCauseThat()
          .isInstanceOf(InterruptedException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
      backend.interruptClose = false;
      evaluator.cleanupInterningPools();
    }
    assertThat(backend.poolCloses).isEqualTo(1);
    assertThat(backend.resourceCloses).isEqualTo(2);
  }

  @Test
  public void pendingAndFailedExternalReleaseRemainOwnedUntilLaterCleanupRetries()
      throws Exception {
    var external = new External();
    var backend = disk(path("external.sqlite"), external);
    var evaluator = evaluator(backend, (key, env) -> new Value(1));
    start(backend, ROOT);
    var preparation = backend.prepareExternalValue(ROOT, new Reference()).get(10, TimeUnit.SECONDS);
    var release = SettableFuture.<Void>create();
    external.release = release;
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(external.releaseCalls).isEqualTo(1);
    assertThat(backend.isResourceClosedForTesting()).isFalse();
    assertThat(backend.retainedBytesForTesting()).isGreaterThan(0);
    release.setException(new IOException("first durable release failure"));
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(external.releaseCalls)
        .isEqualTo(1); // First close reports, rather than erases, failure.
    external.release = Futures.immediateFailedFuture(new IOException("still unavailable"));
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(external.releaseCalls).isEqualTo(2);
    assertThat(external.owners).hasSize(1);
    external.release = Futures.immediateVoidFuture();
    evaluator.cleanupInterningPools();
    assertThat(external.releaseCalls).isEqualTo(3);
    assertThat(external.owners).isEmpty();
    assertThat(backend.isResourceClosedForTesting()).isTrue();
    assertThat(backend.retainedBytesForTesting()).isEqualTo(0);
    preparation.close(); // A late explicit unused-preparation close remains harmless.
  }

  @Test
  public void unfinishedRetainMustSettleAndDiscardBeforeOwnedConnectionCanClose() throws Exception {
    var external = new External();
    var retain = SettableFuture.<byte[]>create();
    external.retain = retain;
    var backend = disk(path("late.sqlite"), external);
    var evaluator = evaluator(backend, (key, env) -> new Value(1));
    start(backend, ROOT);
    var preparation = backend.prepareExternalValue(ROOT, new Reference());
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(backend.isResourceClosedForTesting()).isFalse();
    retain.set(new byte[] {1});
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> preparation.get(10, TimeUnit.SECONDS));
    backend.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    assertThat(external.discardCalls).isEqualTo(1);
    assertThat(external.owners).isEmpty();
    evaluator.cleanupInterningPools();
    assertThat(backend.isResourceClosedForTesting()).isTrue();
  }

  @Test
  public void restoredPinFailurePreventsCleanCertificateAndRetainsEvaluatorUntilRetry()
      throws Exception {
    Path path = path("restored-owner.sqlite");
    var external = new External();
    var backend = disk(path, external);
    var evaluator = evaluator(backend, (key, env) -> new Value(1));
    start(backend, ROOT);
    var prepared = backend.prepareExternalValue(ROOT, new Reference()).get(10, TimeUnit.SECONDS);
    backend.getIfPresent(ROOT).setValue(prepared, IntVersion.of(1), null);
    var restored =
        (SkyValueReference) backend.getIfPresent(ROOT).getValueMaybeWithMetadataNonBlocking();
    restored.requestResident().get(10, TimeUnit.SECONDS);
    var lease = restored.acquireResident();
    ((AutoCloseable) restored).close();
    backend.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    assertThat(external.restoredReleaseCalls.get()).isEqualTo(0);
    assertThat(assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools))
        .hasCauseThat()
        .hasMessageThat()
        .contains("External graph cleanup is pending for restored read-pin owners");
    assertThrows(IOException.class, () -> disk(path, external));
    assertThat(lease.value()).isEqualTo(new Value(1));
    var release = SettableFuture.<Void>create();
    external.restoredRelease = release;
    lease.close();
    var fence = backend.whenExternalOperationsComplete();
    release.setException(new IOException("injected restored pin cleanup failure"));
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> fence.get(10, TimeUnit.SECONDS));
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(backend.isResourceClosedForTesting()).isFalse();
    assertThat(evaluator.getInMemoryGraph()).isSameInstanceAs(backend);
    assertThrows(IOException.class, () -> disk(path, external));
    external.restoredRelease = Futures.immediateVoidFuture();
    try {
      evaluator.cleanupInterningPools();
    } catch (IllegalStateException pending) {
      assertThat(pending).hasCauseThat().hasMessageThat().contains("cleanup is pending");
      backend.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
      evaluator.cleanupInterningPools();
    }
    assertThat(external.restoredReleaseCalls.get()).isEqualTo(2);
    assertThat(backend.isResourceClosedForTesting()).isTrue();
    try (var reopened = disk(path, external)) {
      assertThat(reopened.getIfPresent(ROOT).isDone()).isTrue();
    }
  }

  @Test
  public void failedPhysicalCloseRetriesOnlyConnectionAfterAnotherOwnerReopens() throws Exception {
    Path path = path("physical.sqlite");
    var backend = disk(path);
    var evaluator = evaluator(backend, (key, env) -> new Value(1));
    evaluator.evaluate(List.of(ROOT), context());
    var failConnection = new AtomicBoolean(true);
    var markers = new AtomicInteger();
    var closes = new AtomicInteger();
    backend.setCloseHookForTesting(
        point -> {
          if (point == ClosePoint.BEFORE_CLEAN_MARKER) {
            markers.incrementAndGet();
          } else if (point == ClosePoint.BEFORE_CONNECTION_CLOSE) {
            closes.incrementAndGet();
            if (failConnection.get()) {
              throw new IllegalStateException("injected physical close failure");
            }
          }
        });
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(backend.isResourceClosedForTesting()).isFalse();
    assertThat(backend.retainedBytesForTesting()).isGreaterThan(0);
    assertThrows(
        DiskBackedProcessableGraph.GraphStorageException.class, () -> backend.getIfPresent(ROOT));
    try (var reopened = disk(path)) {
      assertThat(reopened.getIfPresent(ROOT).getValue()).isEqualTo(new Value(1));
      failConnection.set(false);
      evaluator.cleanupInterningPools();
      assertThat(markers.get()).isEqualTo(1);
      assertThat(closes.get()).isEqualTo(2);
      assertThat(backend.isResourceClosedForTesting()).isTrue();
      assertThat(backend.retainedBytesForTesting()).isEqualTo(0);
      // Retrying the old close must not certify the newly opened, currently owned database clean.
      assertThrows(IOException.class, () -> disk(path));
      assertThat(reopened.getIfPresent(ROOT).isDone()).isTrue();
    }
    evaluator.cleanupInterningPools();
    assertThat(closes.get()).isEqualTo(2);
  }

  @Test
  public void metadataFailureNeverBecomesCleanOnRetryAndKeepsCloseFailureSecondary()
      throws Exception {
    Path path = path("unclean.sqlite");
    var backend = disk(path);
    var evaluator = evaluator(backend, (key, env) -> new Value(1));
    evaluator.evaluate(List.of(ROOT), context());
    var metadataAttempts = new AtomicInteger();
    var failConnection = new AtomicBoolean(true);
    backend.setCloseHookForTesting(
        point -> {
          if (point == ClosePoint.BEFORE_ADJACENCY_CLEANUP) {
            metadataAttempts.incrementAndGet();
            throw new IllegalStateException("injected metadata retirement failure");
          }
          if (point == ClosePoint.BEFORE_CONNECTION_CLOSE && failConnection.get()) {
            throw new IllegalStateException("injected connection failure");
          }
        });
    var failure = assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(failure).hasCauseThat().hasMessageThat().contains("retire disk graph metadata");
    assertThat(failure.getCause().getSuppressed()).hasLength(1);
    assertThat(backend.isResourceClosedForTesting()).isFalse();
    assertThat(backend.retainedBytesForTesting()).isGreaterThan(0);
    failConnection.set(false);
    evaluator.cleanupInterningPools();
    assertThat(metadataAttempts.get()).isEqualTo(1);
    assertThat(backend.isResourceClosedForTesting()).isTrue();
    assertThat(backend.retainedBytesForTesting()).isEqualTo(0);
    assertThrows(IOException.class, () -> disk(path));
  }

  private Path path(String name) {
    return temporary.getRoot().toPath().resolve(name);
  }

  private static DiskBackedProcessableGraph disk(Path path) throws IOException {
    return new DiskBackedProcessableGraph(path, new Codec(), LIMITS);
  }

  private static DiskBackedProcessableGraph disk(Path path, External external) throws IOException {
    return new DiskBackedProcessableGraph(
        path,
        new Codec(),
        LIMITS,
        new DiskBackedProcessableGraph.GrowthLimits(8, 16, 16, 16, 16, 4096),
        external);
  }

  private static void start(DiskBackedProcessableGraph graph, Key key) throws Exception {
    var node = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    node.addReverseDepAndCheckIfDone(null);
    node.markRebuilding();
  }

  private static InMemoryMemoizingEvaluator evaluator(InMemoryGraph graph, SkyFunction function) {
    return evaluator(graph, function, new SequencedRecordingDifferencer());
  }

  private static InMemoryMemoizingEvaluator evaluator(
      InMemoryGraph graph, SkyFunction function, SequencedRecordingDifferencer changes) {
    return new InMemoryMemoizingEvaluator(
        Map.of(FUNCTION, function),
        changes,
        EvaluationProgressReceiver.NULL,
        GraphInconsistencyReceiver.THROWING,
        EventFilter.FULL_STORAGE,
        new EmittedEventState(),
        graph);
  }

  private static EvaluationContext context() {
    return EvaluationContext.newBuilder()
        .setParallelism(2)
        .setEventHandler(new StoredEventHandler())
        .build();
  }

  private record Key(String name) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return FUNCTION;
    }
  }

  private record Value(int number) implements SkyValue {}

  private static final class CloseableHeap extends InMemoryGraphImpl implements AutoCloseable {
    int poolCloses;
    int resourceCloses;
    boolean failClose;
    boolean interruptClose;

    CloseableHeap() {
      super(false);
    }

    @Override
    public void cleanupInterningPools() {
      poolCloses++;
      super.cleanupInterningPools();
    }

    @Override
    public void close() throws Exception {
      resourceCloses++;
      if (interruptClose) {
        throw new InterruptedException("injected interrupted close");
      }
      if (failClose) {
        throw new IOException("injected backend close failure");
      }
    }
  }

  private static final class Reference implements SkyValueReference {
    final AtomicInteger readers = new AtomicInteger();
    final AtomicBoolean failLease = new AtomicBoolean();
    final AtomicBoolean closed = new AtomicBoolean();

    @Override
    public Lease acquireResident() {
      if (closed.get()) {
        throw new UnavailableException("Restored fixture reference is closed", null);
      }
      readers.incrementAndGet();
      return new Lease() {
        private final AtomicBoolean closed = new AtomicBoolean();

        @Override
        public SkyValue value() {
          return new Value(1);
        }

        @Override
        public void close() {
          if (failLease.get()) {
            throw new IllegalStateException("injected lease close failure");
          }
          if (closed.compareAndSet(false, true)) {
            readers.decrementAndGet();
          }
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return Futures.immediateVoidFuture();
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}
  }

  private static final class External implements DiskBackedProcessableGraph.ExternalValues {
    private final UUID epoch = UUID.randomUUID();
    private final Map<ExternalValueOwner, SkyValueReference> owners = new HashMap<>();
    ListenableFuture<byte[]> retain = Futures.immediateFuture(new byte[] {1});
    ListenableFuture<Void> release = Futures.immediateVoidFuture();
    volatile ListenableFuture<Void> restoredRelease = Futures.immediateVoidFuture();
    final AtomicInteger restoredReleaseCalls = new AtomicInteger();
    int releaseCalls;
    int discardCalls;

    @Override
    public UUID runtimeEpoch() {
      return epoch;
    }

    @Override
    public void bindGraphDatabase(UUID id) {}

    @Override
    public String formatId() {
      return "owned-backend-external-test-v1";
    }

    @Override
    public boolean supports(SkyKey key, SkyValueReference reference) {
      return reference instanceof Reference;
    }

    @Override
    public ListenableFuture<byte[]> retain(
        SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
      owners.put(owner, reference);
      return retain;
    }

    @Override
    public ListenableFuture<SkyValueReference> restore(
        SkyKey key, ExternalValueOwner owner, byte[] descriptor) {
      assertThat(owners).containsKey(owner);
      return Futures.immediateFuture(new Reference());
    }

    @Override
    public ListenableFuture<Void> releaseRestored(SkyValueReference reference) {
      restoredReleaseCalls.incrementAndGet();
      Reference restored = (Reference) reference;
      assertThat(restored.readers.get()).isEqualTo(0);
      return Futures.transform(
          restoredRelease,
          unused -> {
            restored.closed.set(true);
            return null;
          },
          MoreExecutors.directExecutor());
    }

    @Override
    public ListenableFuture<Void> release(ExternalValueOwner owner, byte[] descriptor) {
      releaseCalls++;
      return Futures.transform(
          release,
          unused -> {
            owners.remove(owner);
            return null;
          },
          MoreExecutors.directExecutor());
    }

    @Override
    public ListenableFuture<Void> discard(
        SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
      discardCalls++;
      owners.remove(owner);
      return Futures.immediateVoidFuture();
    }

    @Override
    public void published(SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {}
  }

  private static final class Codec implements DiskBackedProcessableGraph.Codec {
    @Override
    public String formatId() {
      return "owned-backend-integer-test-v1";
    }

    @Override
    public byte[] encodeKey(SkyKey key, int limit) throws IOException {
      if (key == ErrorTransienceValue.KEY) {
        return new byte[] {0};
      }
      if (!(key instanceof Key typed)) {
        throw new IOException("Unsupported test key");
      }
      byte[] text = typed.name().getBytes(UTF_8);
      if (text.length + 1 > limit) {
        throw new IOException("Test key exceeds budget");
      }
      return ByteBuffer.allocate(text.length + 1).put((byte) 1).put(text).array();
    }

    @Override
    public SkyKey decodeKey(byte[] bytes) throws IOException {
      if (bytes.length == 1 && bytes[0] == 0) {
        return ErrorTransienceValue.KEY;
      }
      if (bytes.length < 1 || bytes[0] != 1) {
        throw new IOException("Malformed test key");
      }
      return new Key(new String(bytes, 1, bytes.length - 1, UTF_8));
    }

    @Override
    public byte[] encodeValue(SkyValue value, int limit) throws IOException {
      boolean wrapped = value instanceof ValueWithMetadata;
      if (wrapped
          && (ValueWithMetadata.getMaybeErrorInfo(value) != null
              || !ValueWithMetadata.getEvents(value).isEmpty())) {
        throw new IOException("Unsupported test metadata");
      }
      SkyValue plain = ValueWithMetadata.justValue(value);
      if (plain == ErrorTransienceValue.INSTANCE) {
        return new byte[] {(byte) (wrapped ? 1 : 0), 0};
      }
      if (!(plain instanceof Value typed) || limit < 6) {
        throw new IOException("Unsupported test value");
      }
      return ByteBuffer.allocate(6)
          .put((byte) (wrapped ? 1 : 0))
          .put((byte) 1)
          .putInt(typed.number())
          .array();
    }

    @Override
    public SkyValue decodeValue(byte[] bytes) throws IOException {
      if (bytes.length < 2 || bytes[0] < 0 || bytes[0] > 1) {
        throw new IOException("Malformed test value");
      }
      SkyValue value;
      if (bytes.length == 2 && bytes[1] == 0) {
        value = ErrorTransienceValue.INSTANCE;
      } else if (bytes.length == 6 && bytes[1] == 1) {
        value = new Value(ByteBuffer.wrap(bytes, 2, 4).getInt());
      } else {
        throw new IOException("Malformed test value");
      }
      return bytes[0] == 0 ? value : ValueWithMetadata.wrapWithMetadata(value);
    }

    @Override
    public byte[] encodeVersion(Version version, int limit) throws IOException {
      if (version == Version.minimal()) {
        return new byte[] {0};
      }
      if (!(version instanceof IntVersion typed) || limit < 9) {
        throw new IOException("Unsupported test version");
      }
      return ByteBuffer.allocate(9).put((byte) 1).putLong(typed.getVal()).array();
    }

    @Override
    public Version decodeVersion(byte[] bytes) throws IOException {
      if (bytes.length == 1 && bytes[0] == 0) {
        return Version.minimal();
      }
      if (bytes.length != 9 || bytes[0] != 1) {
        throw new IOException("Malformed test version");
      }
      return IntVersion.of(ByteBuffer.wrap(bytes, 1, 8).getLong());
    }
  }
}
