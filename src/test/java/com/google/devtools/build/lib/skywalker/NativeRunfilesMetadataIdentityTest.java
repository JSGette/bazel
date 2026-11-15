// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;

import build.bazel.remote.execution.v2.Digest;
import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionInputMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.merkletree.MerkleTree;
import com.google.devtools.build.lib.remote.merkletree.MerkleTreeComputer;
import com.google.devtools.build.lib.remote.merkletree.MerkleTreeUploader;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.FakeSpawnExecutionContext;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ActionInputMetadataProvider;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Descriptor;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native weak-cache observations for a metadata alias surviving its rich runfiles value. */
@RunWith(JUnit4.class)
public final class NativeRunfilesMetadataIdentityTest extends NativeRunfilesIdentityObserverTest {
  private static final GraphNamespace NAMESPACE =
      new GraphNamespace(
          UUID.fromString("00000000-0000-0000-0000-000000000031"),
          UUID.fromString("00000000-0000-0000-0000-000000000032"));
  private final ByteBudget budget = new ByteBudget(2L << 30);
  private NativeRunfilesIdentityAdapter adapter;
  private long generation;

  @Before
  public void createAdapter() throws Exception {
    adapter = new NativeRunfilesIdentityAdapter(codec(), NAMESPACE, budget, 256, 16, 4 << 20);
  }

  @After
  public void closeAdapter() throws Exception {
    adapter.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Override
  protected Page encodeValue(ActionLookupData key, ActionExecutionValue value) throws Exception {
    var owner = new GraphOwner(NAMESPACE.ownerEpoch(), ++generation, generation);
    var published = adapter.publish(owner, key, value);
    return new Page(key, published.bytes(), published.descriptor());
  }

  @Override
  protected ActionExecutionValue reload(Page page) throws Exception {
    var descriptor = (Descriptor) page.attachment();
    return adapter.restore(descriptor.owner(), page.key(), descriptor, page.bytes());
  }

  private record RetainedProxy(
      Page page,
      FileArtifactValue proxy,
      Digest root,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich,
      WeakReference<RunfilesTree> tree) {}

  // Keep the producer, provider, context and first computer on this separate stack frame. The
  // returned record owns no runfiles object except the proxy; the serialized page contains bytes
  // and scalar partition descriptors. The native persistent cache also holds only a weak key.
  private RetainedProxy seedAndRetainOnlyProxy(
      String name, CountingUploader uploader, boolean useAdapter) throws Exception {
    var produced = produce(name, sharedArtifacts());
    var root = computeRoot(produced.value(), uploader);
    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
    var page =
        useAdapter
            ? encodeValue(produced.key(), produced.value())
            : super.encodeValue(produced.key(), produced.value());
    return new RetainedProxy(
        page,
        rich(produced.value()).getMetadata(),
        root,
        new WeakReference<>(produced.value()),
        new WeakReference<>(rich(produced.value())),
        new WeakReference<>(rich(produced.value()).getRunfilesTree()));
  }

  private static void awaitOriginalGraphCollection(RetainedProxy retained) {
    GcFinalization.awaitClear(retained.envelope());
    GcFinalization.awaitClear(retained.rich());
    GcFinalization.awaitClear(retained.tree());
    Reference.reachabilityFence(retained.proxy());
  }

  @Test(timeout = 60000)
  public void proxyOnlyAliasKeepsNativeMerkleCacheHitAfterCollection() throws Exception {
    var uploader = new CountingUploader();
    var retained = seedAndRetainOnlyProxy("proxy-cache-adapter", uploader, true);
    awaitOriginalGraphCollection(retained);

    var restored = reload(retained.page());
    assertThat(rich(restored).getMetadata()).isSameInstanceAs(retained.proxy());
    assertThat(computeRoot(restored, uploader)).isEqualTo(retained.root());
    // A fresh computer must reuse the persistent native weak-key cache, not an in-flight task.
    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
    Reference.reachabilityFence(retained.proxy());
  }

  @Test(timeout = 60000)
  public void codecOnlyControlLosesNativeMerkleCacheHitDespiteEqualMetadata() throws Exception {
    var uploader = new CountingUploader();
    var retained = seedAndRetainOnlyProxy("proxy-cache-codec", uploader, false);
    awaitOriginalGraphCollection(retained);

    var restored = super.reload(retained.page());
    assertThat(rich(restored).getMetadata()).isEqualTo(retained.proxy());
    assertThat(rich(restored).getMetadata()).isNotSameInstanceAs(retained.proxy());
    assertThat(computeRoot(restored, uploader)).isEqualTo(retained.root());
    // Independently seeded control: equal digests do not preserve the identity-compared cache key.
    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(2);
    Reference.reachabilityFence(retained.proxy());
  }

  private static Digest computeRoot(ActionExecutionValue value, CountingUploader uploader)
      throws Exception {
    Artifact output = value.getAllFileValues().keySet().iterator().next();
    var inputs = new ActionInputMap(4);
    rich(value).forEachFile(inputs::put);
    inputs.putRunfilesMetadata(output, rich(value));
    var spawn = new SpawnBuilder().withInputs(output).build();
    var context =
        new FakeSpawnExecutionContext(
            spawn,
            new ActionInputMetadataProvider(inputs),
            output.getPath().getFileSystem().getPath("/execroot"),
            new FileOutErr(),
            ImmutableClassToInstanceMap.of(),
            /* actionFileSystem= */ null);
    var computer =
        new MerkleTreeComputer(
            new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256),
            uploader,
            "metadata-observer-build",
            "metadata-observer-command",
            "workspace");
    return computer
        .buildForSpawn(
            spawn,
            ImmutableSet.of(),
            /* scrubber= */ null,
            context,
            MerkleTreeComputer.BlobPolicy.KEEP)
        .digest();
  }

  /** Counts the native subtree publication boundary without retaining or uploading its inputs. */
  private static final class CountingUploader implements MerkleTreeUploader {
    private final AtomicInteger ensureInputsPresentCount = new AtomicInteger();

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
