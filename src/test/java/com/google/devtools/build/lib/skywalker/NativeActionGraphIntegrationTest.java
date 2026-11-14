// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ExternalValueOwner;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.GrowthLimits;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.Limits;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Real native action keys/payloads over graph rows; no production graph factory is enabled. */
@RunWith(JUnit4.class)
public final class NativeActionGraphIntegrationTest {
  private static final int PAGE_LIMIT = 65536;
  private static final ActionLookupData KEY =
      ActionLookupData.create(
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonicalUnchecked("//graph:action"))
              .setConfigurationKey(BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of())))
              .build(),
          0);
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final Scratch scratch = new Scratch();
  private ExecutorService io;
  private SqliteCompletionStore store;
  private SkyWalkerActionValuePager pager;
  private NativeActionGraphAdapter adapter;
  private NativeActionGraphCodec codec;
  private DiskBackedProcessableGraph graph;
  private boolean graphClosed;
  private Path payloadDatabase;
  private ArtifactRoot outputRoot;

  @Before
  public void setUp() throws Exception {
    io =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("graph-payload-io").factory());
    payloadDatabase = temporary.getRoot().toPath().resolve("payloads.sqlite");
    store = SqliteCompletionStore.open(payloadDatabase, 2 << 20, 128);
    pager =
        new SkyWalkerActionValuePager(
            store,
            scratch.getFileSystem(),
            io,
            "graph-integration",
            PAGE_LIMIT,
            2L * PAGE_LIMIT + 8192);
    adapter = new NativeActionGraphAdapter(pager);
    codec =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
            scratch.getFileSystem(),
            PAGE_LIMIT);
    graph =
        new DiskBackedProcessableGraph(
            temporary.getRoot().toPath().resolve("graph.sqlite"),
            codec,
            new Limits(8 << 20, PAGE_LIMIT, PAGE_LIMIT),
            new GrowthLimits(4, 4, 4, 4, 4, PAGE_LIMIT * 4L),
            adapter);
    outputRoot =
        ArtifactRoot.asDerivedRoot(
            scratch.resolve("/execroot"), ArtifactRoot.RootType.OUTPUT, "out");
  }

  @After
  public void tearDown() throws Exception {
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
  public void configuredKeysRoundTripFullOptionsWithoutAProcessLocalOptionCache() throws Exception {
    for (boolean shareable : List.of(false, true)) {
      EncodedKey encoded = encodeAndForgetKey(shareable);
      for (WeakReference<?> original : encoded.originals()) {
        GcFinalization.awaitClear(original);
      }
      byte[] bytes = encoded.bytes();
      var secondCodec =
          new NativeActionGraphCodec(
              new NativeGraphMetadataCodec(
                  scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
              scratch.getFileSystem(),
              PAGE_LIMIT);
      var restored = (ActionLookupData) secondCodec.decodeKey(bytes);
      assertThat(restored.getActionIndex()).isEqualTo(7);
      assertThat(restored.valueIsShareable()).isEqualTo(shareable);
      var target = (ConfiguredTargetKey) restored.getActionLookupKey();
      assertThat(target.getLabel()).isEqualTo(Label.parseCanonicalUnchecked("//graph:full"));
      assertThat(target.getExecutionPlatformLabel())
          .isEqualTo(Label.parseCanonicalUnchecked("//platform:host"));
      assertThat(target.shouldApplyRuleTransition()).isFalse();
      assertThat(target.getConfigurationKey().getOptionsChecksum()).isEqualTo(encoded.checksum());
      assertThat(target.getConfigurationKey().getOptions().get(CoreOptions.class)).isNotNull();
      assertThat(target.getConfigurationKey().getOptions().getStarlarkOptions())
          .containsExactly(Label.parseCanonicalUnchecked("//flags:mode"), "full");
      assertThat(secondCodec.encodeKey(restored, PAGE_LIMIT)).isEqualTo(bytes);
      assertThrows(
          IOException.class, () -> secondCodec.decodeKey(Arrays.copyOf(bytes, bytes.length + 1)));
      assertThrows(IOException.class, () -> codec.encodeKey(restored, 32));
    }
  }

  @Test(timeout = 60000)
  public void samePagerRejectsDifferentDatabaseAcrossAdaptersAndAllowsReopen() throws Exception {
    IOException rejected =
        assertThrows(
            IOException.class,
            () ->
                new DiskBackedProcessableGraph(
                    temporary.getRoot().toPath().resolve("other-graph.sqlite"),
                    codec,
                    new Limits(8 << 20, PAGE_LIMIT, PAGE_LIMIT),
                    new GrowthLimits(4, 4, 4, 4, 4, PAGE_LIMIT * 4L),
                    new NativeActionGraphAdapter(pager)));
    assertThat(rejected)
        .hasCauseThat()
        .hasMessageThat()
        .contains("already bound to another graph database");

    for (WeakReference<?> original : publishAndForget(1)) {
      GcFinalization.awaitClear(original);
    }
    GcFinalization.awaitDone(() -> store.pinCountForTesting() == 0);
    closeGraph();
    assertThat(ownerCount()).isEqualTo(1);
    graph =
        new DiskBackedProcessableGraph(
            temporary.getRoot().toPath().resolve("graph.sqlite"),
            codec,
            new Limits(8 << 20, PAGE_LIMIT, PAGE_LIMIT),
            new GrowthLimits(4, 4, 4, 4, 4, PAGE_LIMIT * 4L),
            new NativeActionGraphAdapter(pager));
    graphClosed = false;
    assertThat(graph.get(null, Reason.OTHER, KEY).isDone()).isTrue();
    graph.remove(KEY);
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void committedNativeGraphRowSurvivesOriginalHandleAndPayloadCollection() throws Exception {
    List<WeakReference<?>> originals = publishAndForget(2);
    for (WeakReference<?> original : originals) {
      GcFinalization.awaitClear(original);
    }
    GcFinalization.awaitDone(() -> store.pinCountForTesting() == 0);
    assertThat(graph.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(ownerCount()).isEqualTo(1);
    NodeEntry restoredEntry = graph.get(null, Reason.OTHER, KEY);
    var reference = (SkyValueReference) restoredEntry.getValueMaybeWithMetadataNonBlocking();
    reference.requestResident().get(30, TimeUnit.SECONDS);
    try (var lease = reference.acquireResident()) {
      assertThat(lease.value()).isEqualTo(value(KEY, 2));
      ((AutoCloseable) reference).close();
      graph.remove(KEY);
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      assertThat(ownerCount()).isEqualTo(0);
      assertThat(lease.value()).isEqualTo(value(KEY, 2));
      assertThat(store.collectGarbage()).isEqualTo(0);
    }
    io.submit(() -> {}).get(30, TimeUnit.SECONDS);
  }

  @Test(timeout = 60000)
  public void cancelledPreparationReleasesDurableOwnerWithoutPublishingRow() throws Exception {
    NodeEntry entry = start(KEY);
    var handle = pager.register(KEY, value(KEY, 1));
    handle.durableReady().get(30, TimeUnit.SECONDS);
    CountDownLatch workerStarted = new CountDownLatch(1);
    CountDownLatch releaseWorker = new CountDownLatch(1);
    io.execute(
        () -> {
          workerStarted.countDown();
          try {
            releaseWorker.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    assertThat(workerStarted.await(30, TimeUnit.SECONDS)).isTrue();
    try {
      var prepare = graph.prepareExternalValue(KEY, handle);
      assertThat(prepare.cancel(false)).isTrue();
      releaseWorker.countDown();
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      assertThat(ownerCount()).isEqualTo(0);
      assertThat(entry.isDone()).isFalse();
      assertThat(handle.tryEvict()).isFalse();
      graph.remove(KEY);
    } finally {
      releaseWorker.countDown();
    }
  }

  @Test(timeout = 60000)
  public void ambiguousPayloadOwnerCommitFailureIsDiscardedWithoutGraphPublication()
      throws Exception {
    NodeEntry entry = start(KEY);
    var handle = pager.register(KEY, value(KEY, 1));
    handle.durableReady().get(30, TimeUnit.SECONDS);
    store.setGraphOwnerCommitHookForTesting(
        point -> {
          if (point == SqliteCompletionStore.GraphOwnerCommitPoint.AFTER_COMMIT) {
            throw new IllegalStateException("injected ambiguous payload owner commit");
          }
        });
    var prepare = graph.prepareExternalValue(KEY, handle);
    assertThrows(ExecutionException.class, () -> prepare.get(30, TimeUnit.SECONDS));
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
    assertThat(entry.isDone()).isFalse();
    assertThat(handle.tryEvict()).isFalse();
    graph.remove(KEY);
  }

  @Test(timeout = 60000)
  public void adapterRejectsWrongDescriptorIdentityAndDelayedOldDiscardKeepsReplacement()
      throws Exception {
    var old = pager.register(KEY, value(KEY, 1));
    old.durableReady().get(30, TimeUnit.SECONDS);
    var oldOwner = new ExternalValueOwner(pager.runtimeEpoch(), 100, 1);
    byte[] oldBytes = adapter.retain(KEY, oldOwner, old).get(30, TimeUnit.SECONDS);
    var replacement = pager.register(KEY, value(KEY, 2));
    replacement.durableReady().get(30, TimeUnit.SECONDS);
    var newOwner = new ExternalValueOwner(pager.runtimeEpoch(), 100, 2);
    byte[] newBytes = adapter.retain(KEY, newOwner, replacement).get(30, TimeUnit.SECONDS);
    adapter.published(KEY, oldOwner, old);
    assertThat(pager.find(KEY)).isSameInstanceAs(replacement);
    adapter.discard(KEY, oldOwner, old).get(30, TimeUnit.SECONDS);
    adapter.discard(KEY, oldOwner, old).get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(1);
    assertThrows(
        ExecutionException.class,
        () -> adapter.restore(KEY, oldOwner, newBytes).get(30, TimeUnit.SECONDS));
    assertThrows(
        ExecutionException.class,
        () ->
            adapter
                .restore(KEY, new ExternalValueOwner(UUID.randomUUID(), 100, 2), newBytes)
                .get(30, TimeUnit.SECONDS));
    assertThrows(
        ExecutionException.class,
        () ->
            adapter
                .restore(KEY, newOwner, Arrays.copyOf(newBytes, newBytes.length + 1))
                .get(30, TimeUnit.SECONDS));
    assertThrows(
        ExecutionException.class,
        () -> adapter.restore(KEY, oldOwner, oldBytes).get(30, TimeUnit.SECONDS));
    var restored = adapter.restore(KEY, newOwner, newBytes).get(30, TimeUnit.SECONDS);
    restored.requestResident().get(30, TimeUnit.SECONDS);
    try (var lease = restored.acquireResident()) {
      assertThat(lease.value()).isEqualTo(value(KEY, 2));
    }
    ((AutoCloseable) restored).close();
    adapter.release(newOwner, newBytes).get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void nativeGraphRowFailureBeforeCommitRetiresPayloadOwnershipOnClose() throws Exception {
    assertRowFailureRetiresOwnership(DiskBackedProcessableGraph.ExternalCommitPoint.BEFORE_COMMIT);
  }

  @Test(timeout = 60000)
  public void nativeGraphRowFailureAfterCommitRetiresPayloadOwnershipOnClose() throws Exception {
    assertRowFailureRetiresOwnership(DiskBackedProcessableGraph.ExternalCommitPoint.AFTER_COMMIT);
  }

  private void assertRowFailureRetiresOwnership(
      DiskBackedProcessableGraph.ExternalCommitPoint point) throws Exception {
    NodeEntry entry = start(KEY);
    var handle = pager.register(KEY, value(KEY, 1));
    var prepared = graph.prepareExternalValue(KEY, handle).get(30, TimeUnit.SECONDS);
    graph.setExternalCommitHookForTesting(
        reached -> {
          if (reached == point) {
            throw new IllegalStateException("injected native external row commit " + point);
          }
        });
    Exception failure =
        assertThrows(Exception.class, () -> entry.setValue(prepared, IntVersion.of(1), null));
    StringBuilder diagnosis = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      diagnosis.append(cause).append('\n');
    }
    assertThat(diagnosis.toString()).contains("injected native external row commit " + point);
    assertThat(handle.tryEvict()).isFalse();
    closeGraph();
    assertThat(ownerCount()).isEqualTo(0);
  }

  private List<WeakReference<?>> publishAndForget(int outputs) throws Exception {
    NodeEntry entry = start(KEY);
    var value = value(KEY, outputs);
    var handle = pager.register(KEY, value);
    var prepared = graph.prepareExternalValue(KEY, handle).get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(1);
    assertThat(entry.isDone()).isFalse();
    assertThat(handle.tryEvict()).isFalse();
    entry.setValue(prepared, IntVersion.of(1), null);
    assertThat(entry.isDone()).isTrue();
    assertThat(pager.find(KEY)).isNull();
    var weak = new ArrayList<WeakReference<?>>();
    weak.add(new WeakReference<>(value));
    weak.add(new WeakReference<>(handle));
    weak.add(new WeakReference<>(prepared));
    for (var artifact : value.getAllFileValues().keySet()) {
      weak.add(new WeakReference<>(artifact));
    }
    return weak;
  }

  private NodeEntry start(ActionLookupData key) throws Exception {
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    assertThat(entry.addReverseDepAndCheckIfDone(null))
        .isEqualTo(NodeEntry.DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    return entry;
  }

  private ActionExecutionValue value(ActionLookupData key, int count) {
    var values = ImmutableMap.<Artifact, FileArtifactValue>builder();
    for (int i = 0; i < count; i++) {
      var artifact =
          DerivedArtifact.create(
              outputRoot,
              outputRoot.getExecPath().getRelative("file" + i),
              key.getActionLookupKey());
      artifact.setGeneratingActionKey(key);
      values.put(
          artifact,
          FileArtifactValue.createForNormalFile(new byte[] {(byte) i, 2, 3}, null, 20 + i));
    }
    return ActionExecutionValue.create(
        values.buildOrThrow(),
        ImmutableMap.of(),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private int ownerCount() {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + payloadDatabase);
        var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT count(*) FROM graph_owners")) {
      assertThat(result.next()).isTrue();
      return result.getInt(1);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private void closeGraph() throws Exception {
    if (graphClosed) {
      return;
    }
    for (int attempt = 0; attempt < 3; attempt++) {
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      try {
        graph.close();
        graphClosed = true;
        return;
      } catch (IOException pending) {
        if (!pending.getMessage().contains("External graph cleanup is pending")) {
          throw pending;
        }
      }
    }
    throw new AssertionError("Graph cleanup did not finish after its operation fence");
  }

  private record EncodedKey(byte[] bytes, String checksum, List<WeakReference<?>> originals) {}

  private EncodedKey encodeAndForgetKey(boolean shareable) throws Exception {
    var options =
        BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=bridge-test-" + shareable)
            .toBuilder()
            .addStarlarkOption(Label.parseCanonicalUnchecked("//flags:mode"), "full")
            .build();
    var target =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//graph:full"))
            .setConfigurationKey(BuildConfigurationKey.create(options))
            .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:host"))
            .setShouldApplyRuleTransition(false)
            .build();
    var key =
        shareable
            ? ActionLookupData.create(target, 7)
            : ActionLookupData.createUnshareable(target, 7);
    return new EncodedKey(
        codec.encodeKey(key, PAGE_LIMIT),
        options.checksum(),
        List.of(
            new WeakReference<>(key),
            new WeakReference<>(target),
            new WeakReference<>(options),
            new WeakReference<>(options.get(CoreOptions.class))));
  }
}
