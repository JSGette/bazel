// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;

import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.SpawnExecutedEvent;
import com.google.devtools.build.lib.buildtool.buildevent.BuildStartingEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skywalker.CommandDiskGraphSession;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager.Handle;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryNodeEntry;
import com.google.devtools.build.skyframe.MemoizingEvaluator.GraphTransformerForTesting;
import com.google.devtools.build.skyframe.NodeBatch;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.NotifyingHelper;
import com.google.devtools.build.skyframe.NotifyingHelper.EventType;
import com.google.devtools.build.skyframe.NotifyingHelper.Order;
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Real native actions using one command-owned SQL graph and its ordinary payload pager. */
@RunWith(JUnit4.class)
public final class SkyWalkerCommandDiskActionPagingIntegrationTest
    extends BuildIntegrationTestCase {
  private static final String PRODUCER = "//disk_paging/shared:producer";
  private static final String EARLY = "//disk_paging/roots/a:early";
  private static final String LATE = "//disk_paging/roots/z:late";
  private static final String OUTPUT_SUFFIX = "/disk_paging/shared/shared.txt";
  private static final String BUDGET_FAILURE =
      "Command disk graph budget must also admit its action buffers and 16777216 store pending"
          + " bytes, in addition to 67108864 graph/opaque bytes";

  /** The oracle retains no decoded Artifact or FileArtifactValue. */
  private record Fingerprint(String execPath, String digest, long size) {
    static Fingerprint of(Artifact artifact, FileArtifactValue metadata) {
      return new Fingerprint(
          artifact.getExecPathString(),
          HexFormat.of().formatHex(checkNotNull(metadata.getDigest())),
          metadata.getSize());
    }

    static Fingerprint of(ActionExecutionValue value) {
      var output = Iterables.getOnlyElement(value.getAllFileValues().entrySet());
      return of(output.getKey(), output.getValue());
    }
  }

  private record Original(WeakReference<ActionExecutionValue> value, Fingerprint fingerprint) {}

  private record Cold(
      Handle originalHandle,
      Original original,
      Object nativeNodeIdentity,
      Version version,
      long deserializations,
      long synchronousColdReads,
      long payloadBytesRead) {}

  private final AtomicReference<CommandDiskGraphSession> owner = new AtomicReference<>();
  private final AtomicReference<ActionLookupData> producerKey = new AtomicReference<>();
  private final AtomicReference<Handle> originalHandle = new AtomicReference<>();
  private final AtomicReference<Cold> cold = new AtomicReference<>();
  private final AtomicReference<Gate> gate = new AtomicReference<>();
  private final AtomicReference<InMemoryNodeEntry> gatedEntry = new AtomicReference<>();
  private final AtomicReference<Fingerprint> consumed = new AtomicReference<>();
  private final AtomicReference<Path> earlyOutput = new AtomicReference<>();
  private final AtomicReference<Path> lateOutput = new AtomicReference<>();
  private final AtomicBoolean earlyCompleted = new AtomicBoolean();
  private final AtomicInteger producerSpawns = new AtomicInteger();
  private final AtomicInteger lateSpawns = new AtomicInteger();
  private final AtomicInteger suspendedReads = new AtomicInteger();
  private final AtomicInteger starts = new AtomicInteger();
  private final List<String> finalObservers = new CopyOnWriteArrayList<>();
  private final List<Throwable> observerFailures = new CopyOnWriteArrayList<>();
  private boolean resetAfterCommand;

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder()
        .addBlazeModule(
            new BlazeModule() {
              private CommandEnvironment command;

              @Override
              public void beforeCommand(CommandEnvironment env) {
                command = env;
              }

              @Override
              public void afterCommand() {
                var executor = command.getSkyframeExecutor();
                var session = executor.getSkyWalkerCommandDiskGraphForTesting();
                if (session == null || !session.evaluatorClaimed()) {
                  return;
                }
                try {
                  observeFinalOwner("afterCommand", session);
                  assertThat(session.evaluatorReleased()).isFalse();
                  if (resetAfterCommand) {
                    var pins = session.snapshot().opaque();
                    executor.resetEvaluator();
                    assertThat(executor.getSkyWalkerCommandDiskGraphForTesting())
                        .isSameInstanceAs(session);
                    assertThat(executor.getSkyWalkerActionValuePagerForTesting())
                        .isSameInstanceAs(session.actionPager());
                    assertThat(executor.getEvaluator().getInMemoryGraph())
                        .isNotSameInstanceAs(session.graph());
                    assertThat(session.evaluatorReleased()).isTrue();
                    assertThat(session.snapshot().opaque()).isEqualTo(pins);
                    observeFinalOwner("afterReset", session);
                  }
                } catch (Throwable failure) {
                  observerFailures.add(failure);
                }
              }

              @Override
              public void commandComplete() {
                var session =
                    command.getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting();
                if (session == null || !session.evaluatorClaimed()) {
                  return;
                }
                try {
                  assertThat(session.evaluatorReleased()).isEqualTo(resetAfterCommand);
                  observeFinalOwner("commandComplete", session);
                } catch (Throwable failure) {
                  observerFailures.add(failure);
                }
              }
            });
  }

  @Before
  public void configureNativeBuild() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_command_disk_graph",
        "--experimental_skywalker_page_action_values",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void buildStarting(BuildStartingEvent event) {
            starts.incrementAndGet();
            try {
              var session =
                  checkNotNull(getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting());
              owner.set(session);
              assertThat(getSkyframeExecutor().getEvaluator().getInMemoryGraph())
                  .isSameInstanceAs(session.graph());
              assertThat(session.graph()).isInstanceOf(DiskBackedProcessableGraph.class);
              assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting())
                  .isSameInstanceAs(session.actionPager());
              assertCapacities(session);
              installGraphObserver();
            } catch (Throwable failure) {
              observerFailures.add(failure);
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            try {
              String label = String.valueOf(event.getActionMetadata().getOwner().getLabel());
              if (label.equals(PRODUCER)) {
                assertThat(event.getExitCode()).isEqualTo(0);
                assertThat(event.getSpawnResult().isCacheHit()).isFalse();
                producerSpawns.incrementAndGet();
              } else if (label.equals(EARLY)) {
                earlyOutput.set(event.getActionMetadata().getPrimaryOutput().getPath());
              } else if (label.equals(LATE)) {
                lateSpawns.incrementAndGet();
                lateOutput.set(event.getActionMetadata().getPrimaryOutput().getPath());
                for (ActionInput input : event.getSpawn().getInputFiles().flatten()) {
                  if (input instanceof Artifact artifact
                      && artifact.getExecPathString().endsWith(OUTPUT_SUFFIX)) {
                    consumed.set(
                        Fingerprint.of(
                            artifact,
                            checkNotNull(
                                event.getInputMetadataProvider().getInputMetadata(input))));
                  }
                }
              }
            } catch (Exception | AssertionError failure) {
              observerFailures.add(failure);
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            try {
              if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
                earlyCompleted.set(true);
              }
              if (event.event().equals("before_directory")
                  && event.subject().equals("disk_paging/roots/z")) {
                assertThat(earlyCompleted.get()).isTrue();
                assertThat(cold.get()).isNull();
                makeProducerCold();
              }
              if (event.event().equals("target_completed") && event.subject().equals(LATE)) {
                var session = checkNotNull(owner.get());
                var observed = checkNotNull(cold.get());
                assertPersistedNode(session, observed);
                assertThat(session.snapshot().actions().deserializations())
                    .isGreaterThan(observed.deserializations());
                assertThat(session.snapshot().actions().synchronousColdReads())
                    .isEqualTo(observed.synchronousColdReads());
                assertThat(consumed.get()).isEqualTo(observed.original().fingerprint());
              }
            } catch (Exception | AssertionError failure) {
              observerFailures.add(failure);
              var waiting = gate.get();
              if (waiting != null) {
                waiting.release.setException(failure);
              }
            }
          }
        });
  }

  private void fixture() throws Exception {
    write("disk_paging/shared/input", "joint-native-payload");
    write(
        "disk_paging/shared/BUILD",
        "package(default_visibility=['//visibility:public'])",
        "filegroup(name='source', srcs=['input'])",
        "genrule(name='producer', srcs=[':source'], outs=['shared.txt'], cmd='cat $(SRCS) >$@')");
    write(
        "disk_paging/roots/a/BUILD",
        "genrule(name='early', srcs=['"
            + PRODUCER
            + "'], outs=['early.txt'], cmd='cat $(SRCS) >$@')");
    write(
        "disk_paging/roots/z/BUILD",
        "genrule(name='late', srcs=['"
            + PRODUCER
            + "'], outs=['late.txt'], cmd='cat $(SRCS) >$@')");
  }

  private static Original observeOriginal(Handle handle) {
    // This helper frame and decoded lease must disappear before the GC assertion.
    try (var lease = checkNotNull(handle.acquireResident())) {
      var value = (ActionExecutionValue) lease.value();
      return new Original(new WeakReference<>(value), Fingerprint.of(value));
    }
  }

  private void makeProducerCold() throws Exception {
    var session = checkNotNull(owner.get());
    var pager = checkNotNull(session.actionPager());
    var key = checkNotNull(producerKey.get());
    var handle = checkNotNull(originalHandle.get());
    handle.durableReady().get(30, TimeUnit.SECONDS);
    assertThat(getSkyframeExecutor().referencesCompletedActionValueForTesting(key, handle))
        .isTrue();
    var entry = checkNotNull(session.graph().get(null, Reason.OTHER, key));
    assertThat(entry.isDone()).isTrue();
    var version = entry.getVersion();
    var identity = entry.getNodeIdentity();
    var original = observeOriginal(handle);
    GcFinalization.awaitDone(handle::tryEvict);
    GcFinalization.awaitClear(original.value());
    assertThat(handle.isResident()).isFalse();
    assertThat(getSkyframeExecutor().referencesCompletedActionValueForTesting(key, handle))
        .isTrue();
    assertThat(pager.find(key)).isNull(); // Publication detached only the discovery index.

    long readBefore = session.snapshot().graph().payloadBytesRead();
    var raw = entry.getValueMaybeWithMetadataNonBlocking();
    assertThat(session.snapshot().graph().payloadBytesRead()).isGreaterThan(readBefore);
    var reference = (SkyValueReference) ValueWithMetadata.justValue(raw);
    assertThat(reference).isNotSameInstanceAs(handle);
    assertThat(reference.usesReadScopes()).isTrue();
    var observed =
        new Cold(
            handle,
            original,
            identity,
            version,
            pager.snapshot().deserializations(),
            pager.snapshot().synchronousColdReads(),
            session.snapshot().graph().payloadBytesRead());
    cold.set(observed);
    gate.set(new Gate(reference));
    assertPersistedNode(session, observed);
  }

  private void assertPersistedNode(CommandDiskGraphSession session, Cold observed)
      throws InterruptedException {
    var entry = checkNotNull(session.graph().get(null, Reason.OTHER, producerKey.get()));
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getNodeIdentity()).isSameInstanceAs(observed.nativeNodeIdentity());
    assertThat(entry.getVersion()).isEqualTo(observed.version());
  }

  private static void assertCapacities(CommandDiskGraphSession session) {
    var state = session.snapshot();
    assertThat(state.declaredBudgetBytes()).isEqualTo(CommandDiskGraphSession.DEFAULT_BUDGET_BYTES);
    assertThat(state.reservedCapacityBytes()).isEqualTo(state.declaredBudgetBytes());
    assertThat(state.actionBuffers().limitBytes()).isEqualTo(8L << 20);
    assertThat(state.declaredActionStorePendingBytes()).isEqualTo(16L << 20);
    assertThat(state.actions()).isNotNull();
    assertThat(state.opaque().closed()).isFalse();
    assertThat(state.closing()).isFalse();
    assertThat(state.closed()).isFalse();
  }

  private void observeFinalOwner(String phase, CommandDiskGraphSession session) throws Exception {
    assertThat(session).isSameInstanceAs(owner.get());
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting())
        .isSameInstanceAs(session.actionPager());
    assertCapacities(session);
    var observed = checkNotNull(cold.get());
    assertPersistedNode(session, observed);
    long before = session.snapshot().graph().payloadBytesRead();
    var entry = checkNotNull(session.graph().get(null, Reason.OTHER, producerKey.get()));
    var reference =
        (SkyValueReference)
            ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking());
    assertThat(reference.usesReadScopes()).isTrue();
    assertThat(session.snapshot().graph().payloadBytesRead()).isGreaterThan(before);
    try (var lease = reference.acquireBlocking()) {
      assertThat(Fingerprint.of((ActionExecutionValue) lease.value()))
          .isEqualTo(observed.original().fingerprint());
    }
    assertThat(observed.originalHandle().residencyForDiagnostics())
        .isNotEqualTo(SkyValueReference.Residency.UNAVAILABLE);
    finalObservers.add(phase);
  }

  private void installGraphObserver() {
    NotifyingHelper.Listener listener =
        (key, type, order, context) -> {
          var waiting = gate.get();
          if (key instanceof ActionLookupData action
              && action.getLabel() != null
              && action.getLabel().toString().equals(LATE)
              && type == EventType.ADD_EXTERNAL_DEP
              && order == Order.AFTER
              && waiting != null
              && waiting.requested.get()
              && !waiting.release.isDone()) {
            try {
              assertThat(lateSpawns.get()).isEqualTo(0);
              assertThat(checkNotNull(cold.get()).original().value().get()).isNull();
              suspendedReads.incrementAndGet();
            } catch (AssertionError failure) {
              observerFailures.add(failure);
            } finally {
              waiting.release.set(null);
            }
          }
        };
    getSkyframeExecutor()
        .getEvaluator()
        .injectGraphTransformerForTesting(
            new GraphTransformerForTesting() {
              @Override
              public InMemoryGraph transform(InMemoryGraph graph) {
                var wrapped = mock(InMemoryGraph.class, delegatesTo(graph));
                doAnswer(
                        invocation -> {
                          SkyKey key = invocation.getArgument(0);
                          SkyValueReference reference = invocation.getArgument(1);
                          if (key instanceof ActionLookupData action
                              && action.getLabel() != null
                              && action.getLabel().toString().equals(PRODUCER)) {
                            assertThat(reference).isInstanceOf(Handle.class);
                            producerKey.set(action);
                            Handle handle = (Handle) reference;
                            var previous = originalHandle.getAndSet(handle);
                            assertThat(previous == null || previous == handle).isTrue();
                          }
                          return graph.prepareValueForPublication(key, reference);
                        })
                    .when(wrapped)
                    .prepareValueForPublication(any(), any());
                doAnswer(
                        invocation -> {
                          SkyKey key = invocation.getArgument(0);
                          return gateEntry(key, graph.getIfPresent(key));
                        })
                    .when(wrapped)
                    .getIfPresent(any());
                doAnswer(
                        invocation -> {
                          SkyKey key = invocation.getArgument(2);
                          return gateEntry(
                              key,
                              graph.get(invocation.getArgument(0), invocation.getArgument(1), key));
                        })
                    .when(wrapped)
                    .get(any(), any(), any());
                doAnswer(
                        invocation -> {
                          NodeBatch batch =
                              graph.getBatch(
                                  invocation.getArgument(0),
                                  invocation.getArgument(1),
                                  invocation.getArgument(2));
                          return (NodeBatch) key -> gateEntry(key, batch.get(key));
                        })
                    .when(wrapped)
                    .getBatch(any(), any(), any());
                doAnswer(
                        invocation -> {
                          NodeBatch batch =
                              graph.createIfAbsentBatch(
                                  invocation.getArgument(0),
                                  invocation.getArgument(1),
                                  invocation.getArgument(2));
                          return (NodeBatch) key -> gateEntry(key, batch.get(key));
                        })
                    .when(wrapped)
                    .createIfAbsentBatch(any(), any(), any());
                doAnswer(
                        invocation ->
                            Maps.transformEntries(
                                graph.getBatchMap(
                                    invocation.getArgument(0),
                                    invocation.getArgument(1),
                                    invocation.getArgument(2)),
                                (key, entry) -> gateEntry(key, entry)))
                    .when(wrapped)
                    .getBatchMap(any(), any(), any());
                doCallRealMethod().when(wrapped).getBatchAsync(any(), any(), any());
                doCallRealMethod().when(wrapped).getBatchMapAsync(any(), any(), any());
                doCallRealMethod().when(wrapped).createIfAbsentBatchAsync(any(), any(), any());
                return NotifyingHelper.makeNotifyingTransformer(listener).transform(wrapped);
              }

              @Override
              public ProcessableGraph transform(ProcessableGraph graph) {
                throw new AssertionError("Command disk graph must implement InMemoryGraph");
              }
            });
  }

  private NodeEntry gateEntry(SkyKey key, NodeEntry entry) {
    var waiting = gate.get();
    if (!key.equals(producerKey.get()) || waiting == null) {
      return entry;
    }
    assertThat(entry).isInstanceOf(InMemoryNodeEntry.class);
    synchronized (gatedEntry) {
      if (gatedEntry.get() == null) {
        var nativeEntry = (InMemoryNodeEntry) entry;
        assertThat(nativeEntry.isDone()).isTrue();
        var raw = nativeEntry.getValueMaybeWithMetadataNonBlocking();
        assertThat(ValueWithMetadata.justValue(raw)).isInstanceOf(SkyValueReference.class);
        var wrapped = mock(InMemoryNodeEntry.class, delegatesTo(nativeEntry));
        doAnswer(unused -> waiting).when(wrapped).toValueNonBlocking();
        var metadata =
            ValueWithMetadata.normal(
                waiting,
                ValueWithMetadata.getMaybeErrorInfo(raw),
                ValueWithMetadata.getEvents(raw));
        doAnswer(unused -> metadata).when(wrapped).getValueMaybeWithMetadataNonBlocking();
        assertThat(wrapped.getNodeIdentity()).isSameInstanceAs(nativeEntry.getNodeIdentity());
        gatedEntry.set(wrapped);
      }
      return gatedEntry.get();
    }
  }

  /** Artificial readiness delay, preserving the actual SQL descriptor's independent read scopes. */
  private static final class Gate implements SkyValueReference {
    private final SkyValueReference delegate;
    private final SettableFuture<Void> release = SettableFuture.create();
    private final AtomicBoolean requested = new AtomicBoolean();

    Gate(SkyValueReference delegate) {
      this.delegate = delegate;
      assertThat(delegate.usesReadScopes()).isTrue();
    }

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    public ReadScope openReadScope() {
      var scope = checkNotNull(delegate.openReadScope());
      return new ReadScope() {
        @Override
        public Lease acquireResident() {
          if (!release.isDone()) {
            return null;
          }
          try {
            Futures.getDone(release);
            return scope.acquireResident();
          } catch (ExecutionException | CancellationException failure) {
            return null;
          }
        }

        @Override
        public ListenableFuture<Void> requestResident() {
          requested.set(true);
          return Futures.nonCancellationPropagating(
              Futures.whenAllSucceed(scope.requestResident(), release)
                  .call(() -> null, MoreExecutors.directExecutor()));
        }

        @Override
        public ListenableFuture<Void> closeAsync() {
          return scope.closeAsync();
        }
      };
    }

    @Override
    public Lease acquireResident() {
      throw new AssertionError("Native SQL descriptor requires an owned read scope");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("Native SQL descriptor requires an owned read scope");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      throw new AssertionError("Read gate must never replace native publication");
    }
  }

  private void runLateConsumer(boolean reset) throws Exception {
    resetAfterCommand = reset;
    fixture();
    assertThat(buildTarget("//disk_paging/roots/...").getSuccess()).isTrue();
    assertThat(observerFailures).isEmpty();
    assertThat(starts.get()).isEqualTo(1);
    assertThat(producerSpawns.get()).isEqualTo(1);
    assertThat(lateSpawns.get()).isEqualTo(1);
    assertThat(suspendedReads.get()).isEqualTo(1);
    var observed = checkNotNull(cold.get());
    assertThat(observed.original().value().get()).isNull();
    assertThat(consumed.get()).isEqualTo(observed.original().fingerprint());
    assertThat(FileSystemUtils.readContentAsLatin1(checkNotNull(earlyOutput.get())))
        .isEqualTo("joint-native-payload\n");
    assertThat(FileSystemUtils.readContentAsLatin1(checkNotNull(lateOutput.get())))
        .isEqualTo("joint-native-payload\n");
    assertThat(finalObservers)
        .containsExactlyElementsIn(
            reset
                ? List.of("afterCommand", "afterReset", "commandComplete")
                : List.of("afterCommand", "commandComplete"))
        .inOrder();
    var session = checkNotNull(owner.get());
    var last = getSkyframeExecutor().getLastCommandDiskGraphSnapshotForTesting();
    assertThat(last).isEqualTo(session.snapshot());
    assertThat(last.closed()).isTrue();
    assertThat(last.evaluatorReleased()).isTrue();
    assertThat(last.reservedCapacityBytes()).isEqualTo(0);
    assertThat(last.actionBuffers().usedBytes()).isEqualTo(0);
    assertThat(last.opaque().closed()).isTrue();
    assertThat(last.opaque().values()).isEqualTo(0);
    assertThat(last.opaque().keyIdentities()).isEqualTo(0);
    assertThat(last.opaque().versions()).isEqualTo(0);
    assertThat(last.actions().deserializations()).isGreaterThan(observed.deserializations());
    assertThat(last.actions().synchronousColdReads()).isEqualTo(observed.synchronousColdReads());
    assertThat(last.actions().residentHandles()).isEqualTo(0);
    assertThat(last.actions().registeredHandles()).isEqualTo(0);
    assertThat(last.actions().unsupportedValues()).isEqualTo(0);
    assertThat(last.actions().failures()).isEqualTo(0);
    assertThat(last.actions().cleanupFailures()).isEqualTo(0);
    assertThat(last.graph().payloadBytesRead()).isGreaterThan(observed.payloadBytesRead());
    assertThat(observed.originalHandle().residencyForDiagnostics())
        .isEqualTo(SkyValueReference.Residency.UNAVAILABLE);
    assertThrows(
        SkyValueReference.UnavailableException.class,
        () -> observed.originalHandle().acquireResident());
    assertThat(getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting()).isNull();
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    assertThat(commandDirectories()).isEmpty();
  }

  private List<Path> commandDirectories() throws IOException {
    var parent = getOutputBase().getRelative("skywalker");
    return !parent.exists()
        ? List.of()
        : parent.getDirectoryEntries().stream()
            .filter(path -> path.getBaseName().startsWith("command-opaque-"))
            .toList();
  }

  @Test(timeout = 120_000)
  public void lateNativeConsumerHydratesPersistedDescriptorWithoutProducerReplay()
      throws Exception {
    runLateConsumer(false);
  }

  @Test(timeout = 120_000)
  public void evaluatorResetKeepsJointOwnerAliveThroughFinalCommandObservers() throws Exception {
    runLateConsumer(true);
  }

  @Test(timeout = 120_000)
  public void jointBudgetRejectsBeforeOpeningGraphOrPager() throws Exception {
    addOptions("--experimental_skywalker_command_disk_graph_budget_bytes=67108864");
    write("disk_paging/shared/BUILD", "fail('budget rejection must precede package loading')");
    var failure = assertThrows(AbruptExitException.class, () -> buildTarget(PRODUCER));
    assertThat(failure).hasMessageThat().isEqualTo(BUDGET_FAILURE);
    assertThat(failure.getDetailedExitCode().getFailureDetail().getBuildConfiguration().getCode())
        .isEqualTo(FailureDetails.BuildConfiguration.Code.INVALID_BUILD_OPTIONS);
    assertThat(observerFailures).isEmpty();
    assertThat(starts.get()).isEqualTo(0);
    assertThat(producerSpawns.get()).isEqualTo(0);
    assertThat(owner.get()).isNull();
    assertThat(getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting()).isNull();
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    assertThat(getSkyframeExecutor().getLastCommandDiskGraphSnapshotForTesting()).isNull();
    assertThat(commandDirectories()).isEmpty();
  }
}
