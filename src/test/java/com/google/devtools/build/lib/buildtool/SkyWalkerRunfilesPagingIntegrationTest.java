// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static org.junit.Assert.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;

import build.bazel.remote.execution.v2.Digest;
import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionCompletionEvent;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.actions.RunfilesTreeAction;
import com.google.devtools.build.lib.actions.SpawnExecutedEvent;
import com.google.devtools.build.lib.buildtool.buildevent.BuildStartingEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.merkletree.MerkleTree;
import com.google.devtools.build.lib.remote.merkletree.MerkleTreeComputer;
import com.google.devtools.build.lib.remote.merkletree.MerkleTreeUploader;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.FakeSpawnExecutionContext;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager.Handle;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryNodeEntry;
import com.google.devtools.build.skyframe.MemoizingEvaluator.GraphTransformerForTesting;
import com.google.devtools.build.skyframe.NodeBatch;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.NotifyingHelper;
import com.google.devtools.build.skyframe.NotifyingHelper.EventType;
import com.google.devtools.build.skyframe.NotifyingHelper.Order;
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.build.skyframe.Version;
import com.google.devtools.common.options.OptionsParsingException;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native runfiles consumers; the retained analysis action intentionally keeps its tree alive. */
@RunWith(JUnit4.class)
public final class SkyWalkerRunfilesPagingIntegrationTest extends BuildIntegrationTestCase {
  private static final String TOOL = "//runfiles_paging/shared:tool";
  private static final String EARLY = "//runfiles_paging/roots/a:early";
  private static final String LATE = "//runfiles_paging/roots/z:late";

  @Before
  public void enableActionPaging() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_page_action_values",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
  }

  private void writeFixture() throws Exception {
    write("runfiles_paging/shared/data.txt", "runfiles-payload");
    write(
        "runfiles_paging/shared/defs.bzl",
        """
        def _tool(ctx):
            exe = ctx.actions.declare_file(ctx.label.name)
            script = "#!/bin/sh\\nset -eu\\ncat \\\"$0.runfiles/%s/%s\\\" > \\\"$1\\\"\\n" % (ctx.workspace_name, ctx.file.data.short_path)
            ctx.actions.write(exe, script, is_executable = True)
            return DefaultInfo(executable = exe, runfiles = ctx.runfiles(files = [ctx.file.data]))

        tool = rule(implementation = _tool, executable = True,
                    attrs = {"data": attr.label(allow_single_file = True)})

        def _consume(ctx):
            out = ctx.actions.declare_file(ctx.label.name + ".out")
            ctx.actions.run(executable = ctx.executable.tool,
                            tools = [ctx.attr.tool[DefaultInfo].files_to_run],
                            outputs = [out], arguments = [out.path], mnemonic = "RunfilesConsumer")
            return DefaultInfo(files = depset([out]))

        consume = rule(implementation = _consume,
                       attrs = {"tool": attr.label(executable = True, cfg = "exec")})
        """);
    write(
        "runfiles_paging/shared/BUILD",
        """
        load(":defs.bzl", "tool")
        tool(name = "tool", data = "data.txt", visibility = ["//visibility:public"])
        """);
    for (String name : List.of("a:early", "z:late")) {
      String[] parts = name.split(":");
      write(
          "runfiles_paging/roots/" + parts[0] + "/BUILD",
          "load('//runfiles_paging/shared:defs.bzl', 'consume')",
          "consume(name='" + parts[1] + "', tool='" + TOOL + "')");
    }
  }

  private record WeakPayload(
      WeakReference<ActionExecutionValue> envelope, WeakReference<RunfilesArtifactValue> rich) {}

  private record ColdRunfiles(
      SkyWalkerActionValuePager pager,
      Handle handle,
      NodeEntry entry,
      Version version,
      WeakPayload original,
      long deserializations,
      long synchronousColdReads) {}

  private static WeakPayload observeWithoutRetainingRichValue(
      Handle handle, RunfilesTree retainedTree, FileArtifactValue retainedProxy) {
    try (var lease = checkNotNull(handle.acquireResident())) {
      var value = (ActionExecutionValue) lease.value();
      var rich = (RunfilesArtifactValue) value.getRichArtifactData();
      assertThat(rich.getRunfilesTree()).isSameInstanceAs(retainedTree);
      assertThat(rich.getMetadata()).isSameInstanceAs(retainedProxy);
      return new WeakPayload(new WeakReference<>(value), new WeakReference<>(rich));
    }
  }

  private ColdRunfiles evict(
      ActionLookupData key, RunfilesTree retainedTree, FileArtifactValue retainedProxy)
      throws Exception {
    var skyframe = getSkyframeExecutor();
    var pager = checkNotNull(skyframe.getSkyWalkerActionValuePagerForTesting());
    var handle = checkNotNull(pager.find(key));
    var entry =
        checkNotNull(skyframe.getEvaluator().getExistingEntryAtCurrentlyEvaluatingVersion(key));
    assertThat(entry.isDone()).isTrue();
    Version version = entry.getVersion();
    assertThat(skyframe.referencesCompletedActionValueForTesting(key, handle)).isTrue();
    handle.durableReady().get(30, TimeUnit.SECONDS);
    var original = observeWithoutRetainingRichValue(handle, retainedTree, retainedProxy);
    assertThat(handle.tryEvict()).isTrue();
    assertThat(handle.isResident()).isFalse();
    GcFinalization.awaitClear(original.envelope());
    GcFinalization.awaitClear(original.rich());
    assertThat(skyframe.referencesCompletedActionValueForTesting(key, handle)).isTrue();
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getVersion()).isEqualTo(version);
    assertThat(handle.isResident()).isFalse();
    return new ColdRunfiles(
        pager,
        handle,
        entry,
        version,
        original,
        pager.snapshot().deserializations(),
        pager.snapshot().synchronousColdReads());
  }

  @Test(timeout = 120_000)
  public void lateNativeConsumerHydratesRichValueAndReusesProducerTreeAndMerkleCache()
      throws Exception {
    addOptions(
        "--experimental_skywalker_page_runfiles_values",
        "--experimental_skywalker_paging_budget_bytes=201326592");
    writeFixture();
    var producerKey = new AtomicReference<ActionLookupData>();
    var retainedTree = new AtomicReference<RunfilesTree>();
    var retainedProxy = new AtomicReference<FileArtifactValue>();
    var earlyDigest = new AtomicReference<Digest>();
    var cold = new AtomicReference<ColdRunfiles>();
    var failure = new AtomicReference<Throwable>();
    var producerCompletions = new AtomicInteger();
    var earlySpawns = new AtomicInteger();
    var lateSpawns = new AtomicInteger();
    var earlyCompleted = new AtomicBoolean();
    var gateCount = new AtomicInteger();
    var suspendedReads = new AtomicInteger();
    var readGate = new AtomicReference<GatedReference>();
    installReadGate(producerKey, readGate, lateSpawns, suspendedReads);
    var uploader = new CountingUploader();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getAction() instanceof RunfilesTreeAction action
                && event.getActionLookupData().getLabel().toString().equals(TOOL)) {
              producerKey.set(event.getActionLookupData());
              retainedTree.set(action.getRunfilesTree());
              producerCompletions.incrementAndGet();
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            var owner = event.getActionMetadata().getOwner();
            if (owner == null || owner.getLabel() == null) {
              return;
            }
            String label = owner.getLabel().toString();
            if (!label.equals(EARLY) && !label.equals(LATE)) {
              return;
            }
            try {
              assertThat(event.getSpawnResult().isCacheHit()).isFalse();
              var treeArtifact =
                  Iterables.getOnlyElement(
                      event.getSpawn().getInputFiles().flatten().stream()
                          .filter(
                              input ->
                                  input instanceof Artifact artifact && artifact.isRunfilesTree())
                          .toList());
              var rich =
                  checkNotNull(event.getInputMetadataProvider().getRunfilesMetadata(treeArtifact));
              assertThat(rich.getRunfilesTree()).isSameInstanceAs(retainedTree.get());
              if (label.equals(EARLY)) {
                earlySpawns.incrementAndGet();
                retainedProxy.set(rich.getMetadata());
                earlyDigest.set(computeMerkleRoot(event, rich.getRunfilesTree(), uploader));
                assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
              } else {
                lateSpawns.incrementAndGet();
                assertThat(cold.get()).isNotNull();
                assertThat(rich.getMetadata()).isSameInstanceAs(retainedProxy.get());
                assertThat(computeMerkleRoot(event, rich.getRunfilesTree(), uploader))
                    .isEqualTo(earlyDigest.get());
                assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
              }
            } catch (Exception | AssertionError error) {
              failure.compareAndSet(null, error);
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            try {
              if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
                earlyCompleted.set(true);
              }
              if (event.event().equals("before_directory")
                  && event.subject().equals("runfiles_paging/roots/z")) {
                gateCount.incrementAndGet();
                assertThat(earlyCompleted.get()).isTrue();
                cold.set(
                    evict(
                        checkNotNull(producerKey.get()),
                        checkNotNull(retainedTree.get()),
                        checkNotNull(retainedProxy.get())));
                readGate.set(new GatedReference(cold.get().handle()));
              }
            } catch (Exception | AssertionError error) {
              failure.compareAndSet(null, error);
            }
          }
        });
    try {
      buildTarget("//runfiles_paging/roots/...");
    } finally {
      if (readGate.get() != null) {
        readGate.get().release.set(null);
      }
    }
    if (failure.get() != null) {
      throw new AssertionError("Native runfiles paging observer failed", failure.get());
    }
    var observed = checkNotNull(cold.get());
    assertThat(gateCount.get()).isEqualTo(1);
    assertThat(checkNotNull(readGate.get()).requested.get()).isTrue();
    assertThat(suspendedReads.get()).isEqualTo(1);
    assertThat(producerCompletions.get()).isEqualTo(1);
    assertThat(earlySpawns.get()).isEqualTo(1);
    assertThat(lateSpawns.get()).isEqualTo(1);
    assertThat(observed.original().envelope().get()).isNull();
    assertThat(observed.original().rich().get()).isNull();
    assertThat(observed.entry().isDone()).isTrue();
    assertThat(observed.entry().getVersion()).isEqualTo(observed.version());
    assertThat(observed.pager().snapshot().deserializations())
        .isGreaterThan(observed.deserializations());
    assertThat(observed.pager().snapshot().synchronousColdReads())
        .isEqualTo(observed.synchronousColdReads());
    assertThat(observed.pager().snapshot().unsupportedValues()).isEqualTo(0);
    assertThat(observed.pager().snapshot().failures()).isEqualTo(0);
    assertOutputs();
    Reference.reachabilityFence(retainedTree.get());
    Reference.reachabilityFence(retainedProxy.get());
  }

  @Test(timeout = 120_000)
  public void runfilesPagingRejectsUnadmittedWorkspaceBeforeOpeningPager() throws Exception {
    addOptions("--experimental_skywalker_page_runfiles_values");
    writeFixture();
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    var failure =
        assertThrows(
            OptionsParsingException.class, () -> buildTarget("//runfiles_paging/roots/..."));
    assertThat(failure)
        .hasMessageThat()
        .contains("at least 201326592 explicitly configured accounted working-set bytes");
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
  }

  private void installReadGate(
      AtomicReference<ActionLookupData> producerKey,
      AtomicReference<GatedReference> gate,
      AtomicInteger lateSpawns,
      AtomicInteger suspendedReads) {
    NotifyingHelper.Listener listener =
        (key, type, order, context) -> {
          var observed = gate.get();
          if (key instanceof ActionLookupData action
              && action.getLabel() != null
              && action.getLabel().toString().equals(LATE)
              && type == EventType.ADD_EXTERNAL_DEP
              && order == Order.AFTER
              && observed != null
              && observed.requested.get()
              && !observed.release.isDone()) {
            try {
              assertThat(lateSpawns.get()).isEqualTo(0);
              suspendedReads.incrementAndGet();
            } finally {
              observed.release.set(null);
            }
          }
        };
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void buildStarting(BuildStartingEvent event) {
            getSkyframeExecutor()
                .getEvaluator()
                .injectGraphTransformerForTesting(
                    new GraphTransformerForTesting() {
                      @Override
                      public InMemoryGraph transform(InMemoryGraph graph) {
                        var wrapped = mock(InMemoryGraph.class, delegatesTo(graph));
                        var gatedEntry = new AtomicReference<InMemoryNodeEntry>();
                        doAnswer(
                                invocation -> {
                                  SkyKey key = invocation.getArgument(0);
                                  return gateEntry(
                                      key, graph.getIfPresent(key), producerKey, gate, gatedEntry);
                                })
                            .when(wrapped)
                            .getIfPresent(any());
                        // Normal input dependencies use get/getBatch and the metadata-preserving
                        // raw read. getIfPresent alone only covers the executor's indirect lookup.
                        doAnswer(
                                invocation -> {
                                  SkyKey key = invocation.getArgument(2);
                                  return gateEntry(
                                      key,
                                      graph.get(
                                          invocation.getArgument(0),
                                          invocation.getArgument(1),
                                          key),
                                      producerKey,
                                      gate,
                                      gatedEntry);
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
                                  return (NodeBatch)
                                      key ->
                                          gateEntry(
                                              key, batch.get(key), producerKey, gate, gatedEntry);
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
                                  return (NodeBatch)
                                      key ->
                                          gateEntry(
                                              key, batch.get(key), producerKey, gate, gatedEntry);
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
                                        (key, entry) ->
                                            gateEntry(key, entry, producerKey, gate, gatedEntry)))
                            .when(wrapped)
                            .getBatchMap(any(), any(), any());
                        // Invoke the interface defaults on the mock so their deferred lookup
                        // reaches the same gated methods, rather than the delegate's unwrapped
                        // ones.
                        doCallRealMethod().when(wrapped).getBatchAsync(any(), any(), any());
                        doCallRealMethod().when(wrapped).getBatchMapAsync(any(), any(), any());
                        doCallRealMethod()
                            .when(wrapped)
                            .createIfAbsentBatchAsync(any(), any(), any());
                        return NotifyingHelper.makeNotifyingTransformer(listener)
                            .transform(wrapped);
                      }

                      @Override
                      public ProcessableGraph transform(ProcessableGraph graph) {
                        throw new AssertionError("Fixture requires the native in-memory graph");
                      }
                    });
          }
        });
  }

  private static NodeEntry gateEntry(
      SkyKey key,
      NodeEntry entry,
      AtomicReference<ActionLookupData> producerKey,
      AtomicReference<GatedReference> gate,
      AtomicReference<InMemoryNodeEntry> gatedEntry) {
    var reference = gate.get();
    if (!key.equals(producerKey.get()) || reference == null) {
      return entry;
    }
    assertThat(entry).isInstanceOf(InMemoryNodeEntry.class);
    var nativeEntry = (InMemoryNodeEntry) entry;
    assertThat(nativeEntry.isDone()).isTrue();
    assertThat(nativeEntry.toValueNonBlocking()).isSameInstanceAs(reference.handle);
    synchronized (gatedEntry) {
      if (gatedEntry.get() == null) {
        var raw = nativeEntry.getValueMaybeWithMetadataNonBlocking();
        assertThat(ValueWithMetadata.justValue(raw)).isSameInstanceAs(reference.handle);
        var gated = mock(InMemoryNodeEntry.class, delegatesTo(nativeEntry));
        doAnswer(unused -> reference).when(gated).toValueNonBlocking();
        var withMetadata =
            ValueWithMetadata.normal(
                reference,
                ValueWithMetadata.getMaybeErrorInfo(raw),
                ValueWithMetadata.getEvents(raw));
        doAnswer(unused -> withMetadata).when(gated).getValueMaybeWithMetadataNonBlocking();
        assertThat(gated.getNodeIdentity()).isSameInstanceAs(nativeEntry.getNodeIdentity());
        gatedEntry.set(gated);
      }
      return gatedEntry.get();
    }
  }

  /** Artificial readiness delay is separate from the already verified eviction and weak GC. */
  private static final class GatedReference implements SkyValueReference {
    private final Handle handle;
    private final SettableFuture<Void> release = SettableFuture.create();
    private final AtomicBoolean requested = new AtomicBoolean();

    GatedReference(Handle handle) {
      this.handle = handle;
      assertThat(handle.isResident()).isFalse();
      assertThat(handle.usesReadScopes()).isFalse();
    }

    @Override
    public Lease acquireResident() {
      if (!release.isDone()) {
        return null;
      }
      try {
        Futures.getDone(release);
        return handle.acquireResident();
      } catch (ExecutionException | CancellationException failure) {
        return null;
      }
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      requested.set(true);
      return Futures.nonCancellationPropagating(
          Futures.whenAllSucceed(handle.requestResident(), release)
              .call(() -> null, MoreExecutors.directExecutor()));
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      throw new AssertionError("Read gate must not replace the native graph reference");
    }
  }

  @Test(timeout = 120_000)
  public void defaultRunfilesPagingOffPreservesOrdinaryNativeBuild() throws Exception {
    writeFixture();
    var producerKey = new AtomicReference<ActionLookupData>();
    var checked = new AtomicBoolean();
    var failure = new AtomicReference<Throwable>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getAction() instanceof RunfilesTreeAction
                && event.getActionLookupData().getLabel().toString().equals(TOOL)) {
              producerKey.set(event.getActionLookupData());
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (event.event().equals("before_directory")
                && event.subject().equals("runfiles_paging/roots/z")) {
              try {
                assertThat(
                        checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting())
                            .find(checkNotNull(producerKey.get())))
                    .isNull();
                checked.set(true);
              } catch (Exception | AssertionError error) {
                failure.compareAndSet(null, error);
              }
            }
          }
        });
    buildTarget("//runfiles_paging/roots/...");
    if (failure.get() != null) {
      throw new AssertionError("Default runfiles compatibility observer failed", failure.get());
    }
    assertThat(checked.get()).isTrue();
    assertOutputs();
  }

  private void assertOutputs() throws Exception {
    for (String target : List.of(EARLY, LATE)) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("runfiles-payload\n");
    }
  }

  private Digest computeMerkleRoot(
      SpawnExecutedEvent event, RunfilesTree tree, CountingUploader uploader) throws Exception {
    var context =
        new FakeSpawnExecutionContext(
            event.getSpawn(),
            event.getInputMetadataProvider(),
            getDirectories().getExecRoot(tree.getWorkspaceName()),
            new FileOutErr(),
            ImmutableClassToInstanceMap.of(),
            /* actionFileSystem= */ null);
    return new MerkleTreeComputer(
            new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256),
            uploader,
            "native-runfiles-paging",
            "native-runfiles-paging",
            tree.getWorkspaceName())
        .buildForSpawn(
            event.getSpawn(), ImmutableSet.of(), null, context, MerkleTreeComputer.BlobPolicy.KEEP)
        .digest();
  }

  /** Actual native Merkle cache work, without a remote server or retained input objects. */
  private static final class CountingUploader implements MerkleTreeUploader {
    final AtomicInteger ensureInputsPresentCount = new AtomicInteger();

    @Override
    public ListenableFuture<Void> uploadBlob(
        RemoteActionExecutionContext context, Digest digest, byte[] data, boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public ListenableFuture<Void> uploadFile(
        RemoteActionExecutionContext context,
        Digest digest,
        Path path,
        PathFragment execPath,
        boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public ListenableFuture<Void> uploadDeterministicWriter(
        RemoteActionExecutionContext context,
        Digest digest,
        DeterministicWriter writer,
        boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public void ensureInputsPresent(
        RemoteActionExecutionContext context, MerkleTree.Uploadable tree, boolean force) {
      ensureInputsPresentCount.incrementAndGet();
    }
  }
}
