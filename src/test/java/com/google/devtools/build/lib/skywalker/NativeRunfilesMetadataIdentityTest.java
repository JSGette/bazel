// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;

import build.bazel.remote.execution.v2.Digest;
import com.github.luben.zstd.ZstdInputStream;
import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionInputMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.RunfilesArtifact;
import com.google.devtools.build.lib.actions.Artifact.UnresolvedSymlinkArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.actions.RunfilesTreeAction;
import com.google.devtools.build.lib.actions.SpawnResult;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue.RunfileSymlinksMode;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.compress.CompressionServiceImpl;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.exec.CompactSpawnLogContext;
import com.google.devtools.build.lib.exec.Protos.ExecLogEntry;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.merkletree.MerkleTree;
import com.google.devtools.build.lib.remote.merkletree.MerkleTreeComputer;
import com.google.devtools.build.lib.remote.merkletree.MerkleTreeUploader;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.FakeSpawnExecutionContext;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ActionInputMetadataProvider;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Descriptor;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.time.Duration;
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

  @Test(timeout = 60000)
  public void deletedUnresolvedInputsKeepNativeMerkleAndCompactLogTargets() throws Exception {
    observeUnresolvedConsumers(false);
  }

  @Test(timeout = 60000)
  public void replacedUnresolvedInputsKeepNativeMerkleAndCompactLogTargets() throws Exception {
    observeUnresolvedConsumers(true);
  }

  private void observeUnresolvedConsumers(boolean replaced) throws Exception {
    var fs = new SymlinkFixtureFileSystem();
    var root = ArtifactRoot.asDerivedRoot(fs.getPath("/execroot"), RootType.OUTPUT, "out");
    var key =
        ActionLookupData.createUnshareable(
            ConfiguredTargetKey.builder()
                .setLabel(Label.parseCanonicalUnchecked("//unresolved:consumer_" + replaced))
                .build(),
            7);
    var inputKey = ActionLookupData.create(key.getActionLookupKey(), 2);
    var links = ImmutableList.<Artifact>builder();
    var inputs = new ActionInputMap(2);
    var targets = ImmutableMap.<String, String>builder();
    for (String target : ImmutableList.of("../missing/relative", "/outside/missing/absolute")) {
      String name = target.startsWith("/") ? "absolute-link" : "relative-link";
      var link =
          UnresolvedSymlinkArtifact.create(
              root, root.getExecPath().getRelative(name), inputKey.getActionLookupKey());
      link.setGeneratingActionKey(inputKey);
      link.getPath().getParentDirectory().createDirectoryAndParents();
      link.getPath().createSymbolicLink(PathFragment.create(target));
      inputs.put(link, FileArtifactValue.createForUnresolvedSymlink(link));
      links.add(link);
      targets.put(link.getExecPathString(), target);
    }
    var files = links.build();
    var expectedTargets = targets.buildOrThrow();
    var output =
        RunfilesArtifact.create(
            root, root.getExecPath().getRelative("consumer.runfiles"), key.getActionLookupKey());
    output.setGeneratingActionKey(key);
    var runfiles = new Runfiles.Builder("workspace").addArtifacts(files).build();
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                output.getExecPath(),
                runfiles,
                null,
                null,
                false,
                false,
                RunfileSymlinksMode.CREATE));
    var producer =
        new RunfilesTreeAction(
            ActionsTestUtil.NULL_ACTION_OWNER, tree, tree.getArtifacts(), ImmutableSet.of(output));
    var nativeRich =
        (RunfilesArtifactValue)
            producer.reconstructRichDataOnActionCacheHit(new ActionInputMetadataProvider(inputs));
    var original =
        ActionExecutionValue.create(
            ImmutableMap.of(output, FileArtifactValue.RUNFILES_TREE_MARKER),
            ImmutableMap.of(),
            nativeRich,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    var codec =
        new NativeRunfilesValueCodec(
            fs,
            ImmutableList.of(CoreOptions.class),
            "ab".repeat(32),
            new SerializationLimits(200000, 100000, 128, 65536, 2000000, 64L << 20),
            4 << 20);
    var encoded = new ByteArrayOutputStream();
    fs.allowFixtureIo = false;
    codec.write(key, original, encoded);
    var uploader = new CountingUploader();
    var expectedRoot = computeRoot(original, uploader);
    assertThat(unresolvedLogTargets(original, fs)).containsExactlyEntriesIn(expectedTargets);

    fs.allowFixtureIo = true;
    try {
      for (Artifact file : files) {
        file.getPath().delete();
        if (replaced) {
          file.getPath().createSymbolicLink(PathFragment.create("../changed-after-publication"));
        }
      }
    } finally {
      fs.allowFixtureIo = false;
    }
    var restored = codec.read(key, encoded.toByteArray());
    assertThat(computeRoot(restored, uploader)).isEqualTo(expectedRoot);
    assertThat(unresolvedLogTargets(restored, fs)).containsExactlyEntriesIn(expectedTargets);
    for (Artifact input : rich(restored).serializationData().files()) {
      assertThat(input.getClass()).isEqualTo(UnresolvedSymlinkArtifact.class);
    }
    var expectedMetadata = rich(original).serializationData().fileValues();
    var actualMetadata = rich(restored).serializationData().fileValues();
    for (int i = 0; i < expectedMetadata.size(); i++) {
      assertThat(actualMetadata.get(i).getClass()).isEqualTo(expectedMetadata.get(i).getClass());
      assertThat(actualMetadata.get(i)).isEqualTo(expectedMetadata.get(i));
      assertThat(actualMetadata.get(i).getUnresolvedSymlinkTarget())
          .isEqualTo(expectedMetadata.get(i).getUnresolvedSymlinkTarget());
    }
  }

  private static ImmutableMap<String, String> unresolvedLogTargets(
      ActionExecutionValue value, SymlinkFixtureFileSystem fs) throws Exception {
    var output = value.getAllFileValues().keySet().iterator().next();
    var inputs = new ActionInputMap(4);
    rich(value).forEachFile(inputs::put);
    inputs.putRunfilesMetadata(output, rich(value));
    var bytes = new ByteArrayOutputStream();
    var context =
        new CompactSpawnLogContext(
            new BufferedOutputStream(bytes),
            "unresolved-runfiles-observer",
            PathFragment.create("/execroot"),
            "workspace",
            null,
            DigestHashFunction.SHA256,
            SyscallCache.NO_CACHE,
            new CompressionServiceImpl(),
            new UUID(0, 0),
            new StoredEventHandler(),
            spawn -> true,
            false);
    try {
      context.logSpawn(
          new SpawnBuilder("unresolved-observer").withInput(output).build(),
          new ActionInputMetadataProvider(inputs),
          () -> {
            throw new AssertionError("Native runfiles log must use its input metadata");
          },
          fs,
          Duration.ZERO,
          new SpawnResult.Builder()
              .setRunnerName("observer")
              .setStatus(SpawnResult.Status.SUCCESS)
              .build());
    } finally {
      context.close();
    }
    var targets = ImmutableMap.<String, String>builder();
    try (var in = new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      for (ExecLogEntry entry; (entry = ExecLogEntry.parseDelimitedFrom(in)) != null; ) {
        if (entry.hasUnresolvedSymlink()) {
          targets.put(
              entry.getUnresolvedSymlink().getPath(), entry.getUnresolvedSymlink().getTargetPath());
        }
      }
    }
    return targets.buildOrThrow();
  }

  private static final class SymlinkFixtureFileSystem extends InMemoryFileSystem {
    private volatile boolean allowFixtureIo = true;

    SymlinkFixtureFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public FileStatus stat(PathFragment path, boolean followSymlinks) throws IOException {
      if (!allowFixtureIo) {
        throw new AssertionError("Unexpected stat after native metadata capture");
      }
      return super.stat(path, followSymlinks);
    }

    @Override
    public InputStream getInputStream(PathFragment path) throws IOException {
      if (!allowFixtureIo) {
        throw new AssertionError("Unexpected file read after native metadata capture");
      }
      return super.getInputStream(path);
    }

    @Override
    public PathFragment readSymbolicLink(PathFragment path) throws IOException {
      if (!allowFixtureIo) {
        throw new AssertionError("Unexpected readlink after native metadata capture");
      }
      return super.readSymbolicLink(path);
    }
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
