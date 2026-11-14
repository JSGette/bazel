// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.graph.GraphBuilder;
import com.google.common.graph.ImmutableGraph;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ExternalValueOwner;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ExternalValues;
import com.google.devtools.build.skyframe.EmittedEventState;
import com.google.devtools.build.skyframe.ErrorInfo;
import com.google.devtools.build.skyframe.EvaluationContext;
import com.google.devtools.build.skyframe.EvaluationProgressReceiver;
import com.google.devtools.build.skyframe.EvaluationResult;
import com.google.devtools.build.skyframe.EventFilter;
import com.google.devtools.build.skyframe.GraphInconsistencyReceiver;
import com.google.devtools.build.skyframe.GroupedDeps;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.NodeEntry.DirtyType;
import com.google.devtools.build.skyframe.NotifyingHelper;
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native evaluator publication: SkyFunctions return raw handles, never prepare graph rows. */
@RunWith(JUnit4.class)
public final class NativeActionPublicationIntegrationTest {
  private static final int LIMIT = 65536;
  private static final ActionLookupData KEY =
      ActionLookupData.create(
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonicalUnchecked("//publication:action"))
              .setConfigurationKey(BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of())))
              .build(),
          0);

  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final Scratch scratch = new Scratch();
  private final StoredEventHandler events = new StoredEventHandler();
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger successfulCalls = new AtomicInteger();
  private final AtomicInteger producers = new AtomicInteger();
  private final AtomicInteger callbacks = new AtomicInteger();
  private final AtomicInteger input = new AtomicInteger(1);
  private final AtomicReference<SkyWalkerActionValuePager.Handle> lastHandle =
      new AtomicReference<>();
  private final SettableFuture<Void> startRewind = SettableFuture.create();
  private final CountDownLatch rewindFinished = new CountDownLatch(1);
  private final AtomicBoolean rewindRequested = new AtomicBoolean();
  private final AtomicInteger resets = new AtomicInteger();
  private final SequencedRecordingDifferencer changes = new SequencedRecordingDifferencer();
  private ExecutorService io;
  private ExecutorService evaluationWorker;
  private SqliteCompletionStore store;
  private SkyWalkerActionValuePager pager;
  private GatedBridge bridge;
  private DiskBackedProcessableGraph graph;
  private InMemoryMemoizingEvaluator evaluator;
  private EvaluationContext context;
  private ArtifactRoot outputRoot;
  private Path payloadDatabase;
  private List<RootedPath> dependencies;
  private RootedPath parent;
  private RootedPath rewindTrigger;
  private RootedPath unrelated;
  private boolean unrelatedRewind;

  @Before
  public void setUp() throws Exception {
    io =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("publication-io").factory());
    evaluationWorker = Executors.newSingleThreadExecutor();
    payloadDatabase = temporary.getRoot().toPath().resolve("payload.sqlite");
    store = SqliteCompletionStore.open(payloadDatabase, 2 << 20, 128);
    pager =
        new SkyWalkerActionValuePager(
            store, scratch.getFileSystem(), io, "publication", LIMIT, 3L * LIMIT + 16384);
    bridge = new GatedBridge(new NativeActionGraphAdapter(pager));
    var codec =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(scratch.getFileSystem(), pager.runtimeEpoch(), LIMIT),
            scratch.getFileSystem(),
            List.of(CoreOptions.class),
            "ab".repeat(32),
            new SerializationLimits(100000, 65536, 128, 65536, 100000, 8L << 20),
            LIMIT);
    graph =
        new DiskBackedProcessableGraph(
            temporary.getRoot().toPath().resolve("graph.sqlite"),
            codec,
            new DiskBackedProcessableGraph.Limits(8L << 20, LIMIT, LIMIT),
            new DiskBackedProcessableGraph.GrowthLimits(8, 8, 8, 8, 8, 8L * LIMIT),
            bridge);
    outputRoot =
        ArtifactRoot.asDerivedRoot(
            scratch.resolve("/execroot"), ArtifactRoot.RootType.OUTPUT, "out");
    dependencies = List.of(path("one"), path("two"), path("three"));
    parent = path("parent");
    rewindTrigger = path("rewind");
    unrelated = path("unrelated");
    var functions =
        ImmutableMap.of(
            KEY.functionName(), (SkyFunction) this::computeAction,
            dependencies.getFirst().functionName(), (SkyFunction) this::computeFile);
    GraphInconsistencyReceiver inconsistencies =
        (key, others, inconsistency) -> {
          if (inconsistency.name().equals("RESET_REQUESTED")) {
            resets.incrementAndGet();
          } else if (!inconsistency.name().equals("PARENT_FORCE_REBUILD_OF_CHILD")) {
            throw new AssertionError(inconsistency);
          }
        };
    evaluator =
        new InMemoryMemoizingEvaluator(
            functions,
            changes,
            new EvaluationProgressReceiver() {
              @Override
              public void evaluated(
                  SkyKey key,
                  EvaluationState state,
                  SkyValue value,
                  ErrorInfo error,
                  GroupedDeps deps) {
                if (key.equals(KEY) && value != null) {
                  assertThat(value).isInstanceOf(ActionExecutionValue.class);
                  assertThat(error).isNull();
                  assertThat(deps.numGroups()).isEqualTo(2);
                  assertThat(deps.getDepGroup(0)).containsExactly(dependencies.get(0));
                  assertThat(deps.getDepGroup(1))
                      .containsExactly(dependencies.get(1), dependencies.get(2));
                  assertThat(lastHandle.get().tryEvict()).isFalse();
                  callbacks.incrementAndGet();
                }
              }
            },
            inconsistencies,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            true,
            false);
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph unused) {
            return graph;
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph unused) {
            return graph;
          }
        });
    context = EvaluationContext.newBuilder().setParallelism(4).setEventHandler(events).build();
    assertThat(evaluator.evaluate(dependencies, context).hasError()).isFalse();
    assertThat(evaluator.evaluate(List.of(unrelated), context).hasError()).isFalse();
  }

  @After
  public void tearDown() throws Exception {
    bridge.allow.set(null);
    startRewind.set(null);
    evaluationWorker.shutdownNow();
    assertThat(evaluationWorker.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    try {
      closeGraph();
    } finally {
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      store.close();
    }
  }

  @Test(timeout = 60000)
  public void waitsWithoutRepeatingComputeAndPreservesGroupsEventsTypedCallbacksAndPins()
      throws Exception {
    Future<EvaluationResult<SkyValue>> running = evaluateAsync(List.of(KEY));
    assertThat(bridge.retained.await(30, TimeUnit.SECONDS)).isTrue();
    assertThat(running.isDone()).isFalse();
    assertThat(calls.get()).isEqualTo(1);
    assertThat(callbacks.get()).isEqualTo(0);
    assertThat(graph.get(null, Reason.OTHER, KEY).isDone()).isFalse();
    assertThat(ownerCount()).isEqualTo(1);
    assertThat(lastHandle.get().tryEvict()).isFalse();
    bridge.allow.set(null);
    var result = running.get(30, TimeUnit.SECONDS);
    assertThat(result.hasError()).isFalse();
    assertThat(result.get(KEY)).isEqualTo(value(1));
    assertThat(calls.get()).isEqualTo(1);
    assertThat(callbacks.get()).isEqualTo(1);
    assertThat(bridge.publications.get()).isEqualTo(1);
    assertThat(events.getEvents()).containsExactly(Event.info("produced native action 1"));
    assertThat(graph.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(pager.find(KEY)).isNull();
    assertThat(lastHandle.get().tryEvict()).isTrue();
    assertThat(evaluator.evaluate(List.of(KEY), context).get(KEY)).isEqualTo(value(1));
    assertThat(calls.get()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void nativeResultRemainsReadableAfterOriginalHandleAndPayloadAreCollected()
      throws Exception {
    bridge.allow.set(null);
    List<WeakReference<?>> originals = evaluateAndForget();
    for (WeakReference<?> original : originals) {
      GcFinalization.awaitClear(original);
    }
    GcFinalization.awaitDone(() -> store.pinCountForTesting() == 0);
    assertThat(evaluator.evaluate(List.of(KEY), context).get(KEY)).isEqualTo(value(1));
    assertThat(calls.get()).isEqualTo(1);
    assertThat(ownerCount()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void repeatedOrdinaryDoneRootReadsRetireScopesWithoutGcOrReexecution() throws Exception {
    bridge.allow.set(null);
    assertThat(evaluator.evaluate(List.of(KEY), context).get(KEY)).isEqualTo(value(1));
    int originalPins = store.pinCountForTesting();
    for (int i = 0; i < 128; i++) {
      assertThat(evaluator.evaluate(List.of(KEY), context).get(KEY)).isEqualTo(value(1));
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      assertThat(graph.restorationOwnerCountForTesting()).isEqualTo(0);
      assertThat(store.pinCountForTesting()).isEqualTo(originalPins);
    }
    assertThat(calls.get()).isEqualTo(1);
    assertThat(producers.get()).isEqualTo(1);
    assertThat(bridge.publications.get()).isEqualTo(1);
    assertThat(events.getEvents()).containsExactly(Event.info("produced native action 1"));
  }

  @Test(timeout = 60000)
  public void graphFailureInDelayedWakeIsReportedAndUnpublishedOwnerIsReclaimed() throws Exception {
    var injected = new AtomicBoolean();
    evaluator.injectGraphTransformerForTesting(
        NotifyingHelper.makeNotifyingTransformer(
            (key, event, order, detail) -> {
              if (key.equals(KEY)
                  && event == NotifyingHelper.EventType.SIGNAL
                  && order == NotifyingHelper.Order.BEFORE
                  && bridge.allow.isDone()
                  && injected.compareAndSet(false, true)) {
                throw new AssertionError("injected publication signal metadata failure");
              }
            }));
    var running = evaluateAsync(List.of(KEY));
    assertThat(bridge.retained.await(30, TimeUnit.SECONDS)).isTrue();
    bridge.allow.set(null);
    var failure = assertThrows(ExecutionException.class, () -> running.get(30, TimeUnit.SECONDS));
    assertThat(failure)
        .hasCauseThat()
        .hasMessageThat()
        .contains("injected publication signal metadata failure");
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(injected.get()).isTrue();
    assertThat(ownerCount()).isEqualTo(0);
    assertThat(bridge.publications.get()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void ambiguousOwnerCommitFailureBubblesAsNativeErrorAndReclaimsOwnership()
      throws Exception {
    bridge.allow.set(null);
    store.setGraphOwnerCommitHookForTesting(
        point -> {
          if (point == SqliteCompletionStore.GraphOwnerCommitPoint.AFTER_COMMIT) {
            throw new IllegalStateException("injected publication owner commit failure");
          }
        });
    var result = evaluator.evaluate(List.of(parent), context);
    assertThat(result.hasError()).isTrue();
    assertThat(result.getError(parent).getException())
        .hasMessageThat()
        .contains("Graph value publication failed");
    Throwable cause = result.getError(parent).getException();
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    assertThat(cause).hasMessageThat().contains("injected publication owner commit failure");
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
    assertThat(callbacks.get()).isEqualTo(0);
    assertThat(bridge.publications.get()).isEqualTo(0);
    assertThat(successfulCalls.get()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void interruptionBeforeLateRetainCompletesReclaimsOwnerAndAllowsFreshEvaluation()
      throws Exception {
    CountDownLatch exited = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Future<?> running =
        evaluationWorker.submit(
            () -> {
              try {
                evaluator.evaluate(List.of(KEY), context);
              } catch (Throwable e) {
                failure.set(e);
              } finally {
                exited.countDown();
              }
            });
    assertThat(bridge.retained.await(30, TimeUnit.SECONDS)).isTrue();
    running.cancel(true);
    assertThat(exited.await(30, TimeUnit.SECONDS)).isTrue();
    assertThat(failure.get()).isInstanceOf(InterruptedException.class);
    bridge.allow.set(null);
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
    assertThat(callbacks.get()).isEqualTo(0);
    assertThat(bridge.publications.get()).isEqualTo(0);
    assertThat(evaluator.evaluate(List.of(KEY), context).get(KEY)).isEqualTo(value(1));
    assertThat(ownerCount()).isEqualTo(1);
    assertThat(producers.get()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void childLeftDirtyDuringWaitResetsAndUsesNewInput() throws Exception {
    var running = evaluateAsync(List.of(KEY));
    assertThat(bridge.retained.await(30, TimeUnit.SECONDS)).isTrue();
    input.set(2);
    graph.get(null, Reason.OTHER, dependencies.get(0)).markDirty(DirtyType.CHANGE);
    bridge.allow.set(null);
    assertThat(running.get(30, TimeUnit.SECONDS).get(KEY)).isEqualTo(value(2));
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(successfulCalls.get()).isEqualTo(2);
    assertThat(callbacks.get()).isEqualTo(1);
    assertThat(resets.get()).isAtLeast(1);
    assertThat(ownerCount()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void childRewoundAndDoneAtSameVersionDuringWaitInvalidatesPendingPublication()
      throws Exception {
    assertRewindDuringPublication(false);
  }

  @Test(timeout = 60000)
  public void unrelatedRewindConservativelyResetsButReusesAlreadyProducedAction() throws Exception {
    assertRewindDuringPublication(true);
  }

  private void assertRewindDuringPublication(boolean unrelatedInput) throws Exception {
    unrelatedRewind = unrelatedInput;
    input.set(2);
    changes.invalidate(List.of(dependencies.get(0)));
    var running = evaluateAsync(List.of(KEY, rewindTrigger));
    assertThat(bridge.retained.await(30, TimeUnit.SECONDS)).isTrue();
    var observedVersion = graph.get(null, Reason.OTHER, dependencies.get(0)).getVersion();
    startRewind.set(null);
    assertThat(rewindFinished.await(30, TimeUnit.SECONDS)).isTrue();
    assertThat(graph.get(null, Reason.OTHER, dependencies.get(0)).isDone()).isTrue();
    assertThat(graph.get(null, Reason.OTHER, dependencies.get(0)).getVersion())
        .isEqualTo(observedVersion);
    bridge.allow.set(null);
    assertThat(running.get(30, TimeUnit.SECONDS).get(KEY)).isEqualTo(value(unrelatedInput ? 2 : 3));
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(successfulCalls.get()).isEqualTo(2);
    assertThat(callbacks.get()).isEqualTo(1);
    assertThat(producers.get()).isEqualTo(unrelatedInput ? 1 : 2);
    assertThat(ownerCount()).isEqualTo(1);
  }

  private SkyValue computeAction(SkyKey key, SkyFunction.Environment env)
      throws InterruptedException {
    calls.incrementAndGet();
    var first = (FileStateValue) env.getValue(dependencies.get(0));
    env.getValuesAndExceptions(dependencies.subList(1, 3));
    if (env.valuesMissing()) {
      return null;
    }
    successfulCalls.incrementAndGet();
    var old = lastHandle.get();
    ActionExecutionValue expected = value((int) first.getSize());
    if (old != null) {
      try (var lease = old.acquireResident()) {
        if (lease != null && lease.value().equals(expected)) {
          return old;
        }
      }
    }
    producers.incrementAndGet();
    env.getListener().handle(Event.info("produced native action " + first.getSize()));
    var handle = pager.register(KEY, expected);
    lastHandle.set(handle);
    return handle;
  }

  private SkyValue computeFile(SkyKey key, SkyFunction.Environment env)
      throws InterruptedException {
    if (key.equals(parent)) {
      return env.getValue(KEY) == null ? null : FileStateValue.DIRECTORY_FILE_STATE_NODE;
    }
    if (key.equals(rewindTrigger)) {
      SkyKey rewound = unrelatedRewind ? unrelated : dependencies.get(0);
      if (env.getValue(rewound) == null) {
        return null;
      }
      env.dependOnFuture(startRewind);
      if (env.valuesMissing()) {
        return null;
      }
      if (rewindRequested.compareAndSet(false, true)) {
        if (!unrelatedRewind) {
          input.set(3);
        }
        var rewind = GraphBuilder.directed().<SkyKey>build();
        rewind.putEdge(key, rewound);
        return SkyFunction.Reset.of(ImmutableGraph.copyOf(rewind));
      }
      rewindFinished.countDown();
    }
    return new FileStateValue.RegularFileStateValueWithDigest(
        input.get(), new byte[] {(byte) input.get()});
  }

  private Future<EvaluationResult<SkyValue>> evaluateAsync(List<? extends SkyKey> roots) {
    return evaluationWorker.submit(() -> evaluator.evaluate(roots, context));
  }

  private List<WeakReference<?>> evaluateAndForget() throws Exception {
    var result = evaluator.evaluate(List.of(KEY), context);
    assertThat(result.hasError()).isFalse();
    var handle = lastHandle.getAndSet(null);
    return List.of(new WeakReference<>(handle), new WeakReference<>(result.get(KEY)));
  }

  private RootedPath path(String name) {
    return RootedPath.toRootedPath(
        Root.fromPath(scratch.getFileSystem().getPath("/inputs")), PathFragment.create(name));
  }

  private ActionExecutionValue value(int size) {
    DerivedArtifact output =
        DerivedArtifact.create(
            outputRoot, outputRoot.getExecPath().getRelative("result"), KEY.getActionLookupKey());
    output.setGeneratingActionKey(KEY);
    return ActionExecutionValue.create(
        ImmutableMap.of(
            output, FileArtifactValue.createForNormalFile(new byte[] {(byte) size}, null, size)),
        ImmutableMap.of(),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private int ownerCount() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + payloadDatabase);
        var statement = connection.createStatement();
        var row = statement.executeQuery("SELECT count(*) FROM graph_owners")) {
      assertThat(row.next()).isTrue();
      return row.getInt(1);
    }
  }

  private void closeGraph() throws Exception {
    for (int attempt = 0; attempt < 3; attempt++) {
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      try {
        graph.close();
        return;
      } catch (IOException e) {
        if (!e.getMessage().contains("External graph cleanup is pending")) {
          throw e;
        }
      }
    }
    throw new AssertionError("Graph cleanup did not finish");
  }

  /** Delays descriptor delivery after durable retain; it never blocks the payload worker. */
  private static final class GatedBridge implements ExternalValues {
    private final NativeActionGraphAdapter delegate;
    final CountDownLatch retained = new CountDownLatch(1);
    final SettableFuture<Void> allow = SettableFuture.create();
    final AtomicInteger publications = new AtomicInteger();
    private final AtomicBoolean first = new AtomicBoolean(true);

    GatedBridge(NativeActionGraphAdapter delegate) {
      this.delegate = delegate;
    }

    @Override
    public UUID runtimeEpoch() {
      return delegate.runtimeEpoch();
    }

    @Override
    public void bindGraphDatabase(UUID id) {
      delegate.bindGraphDatabase(id);
    }

    @Override
    public String formatId() {
      return delegate.formatId();
    }

    @Override
    public boolean supports(SkyKey key, SkyValueReference reference) {
      return delegate.supports(key, reference);
    }

    @Override
    public ListenableFuture<byte[]> retain(
        SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
      var ready = delegate.retain(key, owner, reference);
      if (!first.compareAndSet(true, false)) {
        return ready;
      }
      return Futures.transformAsync(
          ready,
          bytes -> {
            retained.countDown();
            return Futures.transform(allow, unused -> bytes, MoreExecutors.directExecutor());
          },
          MoreExecutors.directExecutor());
    }

    @Override
    public ListenableFuture<SkyValueReference> restore(
        SkyKey key, ExternalValueOwner owner, byte[] descriptor) {
      return delegate.restore(key, owner, descriptor);
    }

    @Override
    public ListenableFuture<Void> releaseRestored(SkyValueReference reference) {
      return delegate.releaseRestored(reference);
    }

    @Override
    public ListenableFuture<Void> release(ExternalValueOwner owner, byte[] descriptor) {
      return delegate.release(owner, descriptor);
    }

    @Override
    public ListenableFuture<Void> discard(
        SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
      return delegate.discard(key, owner, reference);
    }

    @Override
    public void published(SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
      delegate.published(key, owner, reference);
      publications.incrementAndGet();
    }
  }
}
