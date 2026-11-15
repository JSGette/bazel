// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionKeyContext;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.FilesetArtifact;
import com.google.devtools.build.lib.actions.Artifact.RunfilesArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.Artifact.UnresolvedSymlinkArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.FileStateType;
import com.google.devtools.build.lib.actions.FilesetOutputTree;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.SymlinkEntry;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue.RunfileSymlinksMode;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Prerequisite serialization proofs only: this fixture does not activate rich-value paging. */
@RunWith(JUnit4.class)
public final class NativeRunfilesValueCodecTest {
  private static final String RUNTIME = "ab".repeat(32);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(200000, 100000, 128, 65536, 2000000, 64L << 20);
  private static final int RECORD_LIMIT = 4 << 20;
  private final NoIoFileSystem fileSystem = new NoIoFileSystem();
  private final ArtifactRoot outputRoot =
      ArtifactRoot.asDerivedRoot(fileSystem.getPath("/execroot"), RootType.OUTPUT, "out");
  private final ActionLookupData key =
      ActionLookupData.createUnshareable(
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonicalUnchecked("//runfiles:consumer"))
              .build(),
          7);

  private NativeRunfilesValueCodec codec() {
    return codec(LIMITS, RECORD_LIMIT, RUNTIME);
  }

  private NativeRunfilesValueCodec codec(
      SerializationLimits limits, int recordLimit, String runtime) {
    return new NativeRunfilesValueCodec(
        fileSystem, ImmutableList.of(CoreOptions.class), runtime, limits, recordLimit);
  }

  private byte[] encode(NativeRunfilesValueCodec codec, ActionExecutionValue value)
      throws Exception {
    var out = new ByteArrayOutputStream();
    codec.write(key, value, out);
    return out.toByteArray();
  }

  private SourceArtifact source(String path, ArtifactOwner owner) {
    return new SourceArtifact(
        ArtifactRoot.asSourceRoot(Root.fromPath(fileSystem.getPath("/source"))),
        PathFragment.create(path),
        owner);
  }

  private ActionLookupData foreignKey(String name, String cpu, int index) throws Exception {
    return ActionLookupData.create(
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//foreign:" + name))
            .setConfigurationKey(
                BuildConfigurationKey.create(
                    BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=" + cpu)))
            .build(),
        index);
  }

  private DerivedArtifact generated(String path, ActionLookupData owner) {
    var artifact =
        DerivedArtifact.create(
            outputRoot, outputRoot.getExecPath().getRelative(path), owner.getActionLookupKey());
    artifact.setGeneratingActionKey(owner);
    return artifact;
  }

  private UnresolvedSymlinkArtifact unresolved(String path, ActionLookupData owner) {
    var artifact =
        UnresolvedSymlinkArtifact.create(
            outputRoot, outputRoot.getExecPath().getRelative(path), owner.getActionLookupKey());
    artifact.setGeneratingActionKey(owner);
    return artifact;
  }

  private RunfilesArtifact output() {
    var artifact =
        RunfilesArtifact.create(
            outputRoot,
            outputRoot.getExecPath().getRelative("consumer.runfiles"),
            key.getActionLookupKey());
    artifact.setGeneratingActionKey(key);
    return artifact;
  }

  private static FileArtifactValue metadata(int n) {
    return FileArtifactValue.createForNormalFile(
        new byte[] {(byte) n, 2, 3},
        n == 0 ? null : new FileContentsProxy(n, n + 10, n + 100),
        n + 17);
  }

  private RunfilesTreeImpl tree(
      Runfiles runfiles,
      Artifact manifest,
      boolean links,
      boolean cached,
      RunfileSymlinksMode mode) {
    return RunfilesTreeImpl.fromSerializationData(
        new RunfilesTreeImpl.SerializationData(
            output().getExecPath(), runfiles, manifest, outputRoot, links, cached, mode));
  }

  private ActionExecutionValue value(
      RunfilesTree tree, ImmutableList<Artifact> files, ImmutableList<FileArtifactValue> metadata) {
    return envelope(
        new RunfilesArtifactValue(
            tree,
            files,
            metadata,
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of()),
        FileArtifactValue.RUNFILES_TREE_MARKER);
  }

  private ActionExecutionValue envelope(RunfilesArtifactValue rich, FileArtifactValue marker) {
    return ActionExecutionValue.create(
        ImmutableMap.of(output(), marker),
        ImmutableMap.of(),
        rich,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private ActionExecutionValue simpleValue() {
    return singleFileValue(metadata(0));
  }

  @Test
  public void cacheCellTracksMappingComputedAfterCaptureAndTreeCollection() throws Exception {
    var file = generated("late-map", key);
    RunfilesTreeImpl original =
        tree(
            new Runfiles.Builder("workspace").addArtifact(file).build(),
            null,
            true,
            true,
            RunfileSymlinksMode.CREATE);
    var data = original.serializationData();
    var cell = original.mappingCacheForSerialization();
    assertThat(cell).isNotNull();
    assertThat(cell.peek()).isNull();
    // The map does not exist when the serialization state and cache cell are captured.
    var alias = original.getMapping();
    var originalRef = new WeakReference<>(original);
    original = null;
    GcFinalization.awaitClear(originalRef);

    var restored = RunfilesTreeImpl.fromSerializationData(data, cell);

    assertThat(restored.mappingCacheForSerialization()).isSameInstanceAs(cell);
    assertThat(restored.getMapping()).isSameInstanceAs(alias);
    assertThat(alias.values()).contains(file);
  }

  @Test
  public void cacheCellTracksReplacementMappingAfterOldMapCollection() throws Exception {
    var file = generated("replacement-map", key);
    RunfilesTreeImpl original =
        tree(
            new Runfiles.Builder("workspace").addArtifact(file).build(),
            null,
            true,
            true,
            RunfileSymlinksMode.CREATE);
    var oldMap = new WeakReference<>(original.getMapping());
    var data = original.serializationData();
    var cell = original.mappingCacheForSerialization();
    GcFinalization.awaitClear(oldMap);
    assertThat(cell.peek()).isNull();

    var replacement = original.getMapping();
    var originalRef = new WeakReference<>(original);
    original = null;
    GcFinalization.awaitClear(originalRef);

    var restored = RunfilesTreeImpl.fromSerializationData(data, cell);
    assertThat(restored.getMapping()).isSameInstanceAs(replacement);
    assertThat(replacement.values()).contains(file);
  }

  @Test
  public void cacheCellRetainsNeitherOriginalTreeNorMapping() throws Exception {
    var file = generated("collected-map", key);
    RunfilesTreeImpl original =
        tree(
            new Runfiles.Builder("workspace").addArtifact(file).build(),
            null,
            true,
            true,
            RunfileSymlinksMode.CREATE);
    var data = original.serializationData();
    var cell = original.mappingCacheForSerialization();
    var mapRef = new WeakReference<>(original.getMapping());
    var originalRef = new WeakReference<>(original);
    original = null;
    GcFinalization.awaitClear(originalRef);
    GcFinalization.awaitClear(mapRef);
    assertThat(cell.peek()).isNull();

    var restored = RunfilesTreeImpl.fromSerializationData(data, cell);
    var recomputed = restored.getMapping();

    assertThat(recomputed.values()).contains(file);
    assertThat(cell.peek()).isSameInstanceAs(recomputed);
    assertThat(restored.getMapping()).isSameInstanceAs(recomputed);
  }

  @Test
  public void restoredTreesShareOneCacheDuringConcurrentMappingComputation() throws Exception {
    var file = generated("parallel-map", key);
    var original =
        tree(
            new Runfiles.Builder("workspace").addArtifact(file).build(),
            null,
            true,
            true,
            RunfileSymlinksMode.CREATE);
    var cell = original.mappingCacheForSerialization();
    var restored = RunfilesTreeImpl.fromSerializationData(original.serializationData(), cell);
    var ready = new CountDownLatch(4);
    var start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(4);
    var futures = new ArrayList<Future<SortedMap<PathFragment, Artifact>>>();
    try {
      for (int i = 0; i < 4; i++) {
        var selected = i % 2 == 0 ? original : restored;
        futures.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                  return selected.getMapping();
                }));
      }
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(cell.peek()).isNull();
      start.countDown();
      var first = futures.get(0).get(10, TimeUnit.SECONDS);
      for (var future : futures) {
        assertThat(future.get(10, TimeUnit.SECONDS)).isSameInstanceAs(first);
      }
      assertThat(first.values()).contains(file);
    } finally {
      start.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  public void disabledMappingCacheCannotAcquireAnotherTreesCacheCell() {
    var runfiles =
        new Runfiles.Builder("workspace").addArtifact(generated("no-cache", key)).build();
    var uncached = tree(runfiles, null, true, false, RunfileSymlinksMode.CREATE);
    var cached = tree(runfiles, null, true, true, RunfileSymlinksMode.CREATE);

    assertThat(uncached.mappingCacheForSerialization()).isNull();
    assertThat(
            RunfilesTreeImpl.fromSerializationData(uncached.serializationData())
                .mappingCacheForSerialization())
        .isNull();
    assertThrows(
        IllegalStateException.class,
        () ->
            RunfilesTreeImpl.fromSerializationData(
                uncached.serializationData(), cached.mappingCacheForSerialization()));
  }

  private ActionExecutionValue singleFileValue(FileArtifactValue metadata) {
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    return value(
        tree(
            new Runfiles.Builder("workspace").addArtifact(file).build(),
            null,
            false,
            false,
            RunfileSymlinksMode.CREATE),
        ImmutableList.of(file),
        ImmutableList.of(metadata));
  }

  private static RunfilesArtifactValue rich(ActionExecutionValue value) {
    return (RunfilesArtifactValue) value.getRichArtifactData();
  }

  private static byte[] fingerprint(RunfilesTree tree, boolean absolute) {
    var fp = new Fingerprint();
    tree.fingerprint(new ActionKeyContext(), fp, absolute);
    return fp.digestAndReset();
  }

  @Test
  public void nativeFieldsForeignOwnersMetadataAndFingerprintsRoundTripWithoutIo()
      throws Exception {
    var firstOwner = foreignKey("first", "runfiles-first", 3);
    var secondOwner = foreignKey("second", "runfiles-second", 9);
    var source = source("pkg/source", firstOwner.getActionLookupKey());
    var generated = generated("pkg/generated", firstOwner);
    var manifest = generated("pkg/repo_mapping", secondOwner);
    var runfiles =
        new Runfiles.Builder("workspace").addArtifact(source).addArtifact(generated).build();
    for (boolean cache : new boolean[] {false, true}) {
      for (RunfileSymlinksMode mode : RunfileSymlinksMode.values()) {
        var originalTree = tree(runfiles, manifest, true, cache, mode);
        var original =
            value(
                originalTree,
                ImmutableList.of(source, generated, manifest),
                ImmutableList.of(metadata(0), metadata(1), metadata(2)));
        var restored = codec().read(key, encode(codec(), original));
        var restoredRich = rich(restored);
        var restoredTree = (RunfilesTreeImpl) restoredRich.getRunfilesTree();
        assertThat(restoredRich).isEqualTo(rich(original));
        assertThat(restoredRich).isNotSameInstanceAs(rich(original));
        assertThat(restoredTree).isNotSameInstanceAs(originalTree);
        assertThat(restoredTree.getMapping()).isEqualTo(originalTree.getMapping());
        assertThat(restoredTree.getExecPath()).isEqualTo(originalTree.getExecPath());
        assertThat(restoredTree.getWorkspaceName()).isEqualTo("workspace");
        assertThat(restoredTree.getSymlinksMode()).isEqualTo(mode);
        assertThat(restoredTree.isBuildRunfileLinks()).isTrue();
        assertThat(restoredTree.isMappingCached()).isEqualTo(cache);
        assertThat(restoredTree.serializationData().originatingTargetRoot()).isEqualTo(outputRoot);
        assertThat(fingerprint(restoredTree, false)).isEqualTo(fingerprint(originalTree, false));
        assertThat(fingerprint(restoredTree, true)).isEqualTo(fingerprint(originalTree, true));
        assertThat(restoredTree.getEmptyFilenamesForLogging()).isEmpty();
        assertThat(restoredTree.getSymlinksForLogging().toList()).isEmpty();
        assertThat(restoredTree.getRootSymlinksForLogging().toList()).isEmpty();

        var data = restoredRich.serializationData();
        assertThat(data.files().get(0)).isNotSameInstanceAs(source);
        assertThat(data.files().get(0).getArtifactOwner())
            .isEqualTo(firstOwner.getActionLookupKey());
        assertThat(((DerivedArtifact) data.files().get(1)).getGeneratingActionKey())
            .isEqualTo(firstOwner);
        assertThat(((DerivedArtifact) data.files().get(2)).getGeneratingActionKey())
            .isEqualTo(secondOwner);
        assertThat(restoredTree.getRepoMappingManifestForLogging())
            .isSameInstanceAs(data.files().get(2));
        assertThat(data.fileValues())
            .containsExactly(metadata(0), metadata(1), metadata(2))
            .inOrder();
        assertThat(data.fileValues().get(1).getContentsProxy())
            .isEqualTo(metadata(1).getContentsProxy());
        var restoredOutput =
            (RunfilesArtifact) restored.getAllFileValues().keySet().iterator().next();
        assertThat(restoredOutput.getGeneratingActionKey()).isEqualTo(key);
        // The native artifact inherits SkyKey's shareability; its generating action is unshareable.
        assertThat(restoredOutput.valueIsShareable())
            .isEqualTo(original.getAllFileValues().keySet().iterator().next().valueIsShareable());
        assertThat(restoredOutput.getGeneratingActionKey().valueIsShareable()).isFalse();
        assertThat(restored.getAllFileValues().get(restoredOutput))
            .isSameInstanceAs(FileArtifactValue.RUNFILES_TREE_MARKER);
      }
    }
  }

  @Test
  public void nestedDagAliasesAndDistinctEqualLookingSymlinksPreserveNativeConflictOrder()
      throws Exception {
    var first = source("pkg/first", ArtifactOwner.NULL_OWNER);
    var middle = source("pkg/middle", ArtifactOwner.NULL_OWNER);
    var firstEntry = SymlinkEntry.fromSerialization(PathFragment.create("same"), first);
    var middleEntry = SymlinkEntry.fromSerialization(PathFragment.create("same"), middle);
    var lastEntry = SymlinkEntry.fromSerialization(PathFragment.create("same"), first);
    Object[] shared = {firstEntry, middleEntry};
    Object[] children = {shared, lastEntry, shared};
    NestedSet<SymlinkEntry> links =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 3, children, null, 0);
    NestedSet<Artifact> artifacts =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 2, new Object[] {first, middle}, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace", artifacts, links, links, Runfiles.ConflictPolicy.WARN, artifacts));
    var original =
        value(
            tree(runfiles, null, false, true, RunfileSymlinksMode.CREATE),
            ImmutableList.of(first, middle),
            ImmutableList.of(metadata(0), metadata(1)));
    var restored = rich(codec().read(key, encode(codec(), original)));
    var restoredTree = (RunfilesTreeImpl) restored.getRunfilesTree();
    var data = restoredTree.serializationData().runfiles().serializationData();
    assertThat(data.symlinks()).isSameInstanceAs(data.rootSymlinks());
    assertThat(data.artifacts()).isSameInstanceAs(data.cachedAllArtifacts());
    Object[] restoredChildren = (Object[]) data.symlinks().getChildren();
    assertThat(restoredChildren[0]).isSameInstanceAs(restoredChildren[2]);
    Object[] restoredShared = (Object[]) restoredChildren[0];
    var restoredFirst = (SymlinkEntry) restoredShared[0];
    var restoredLast = (SymlinkEntry) restoredChildren[1];
    assertThat(restoredFirst).isNotSameInstanceAs(restoredLast);
    assertThat(restoredFirst.getPath()).isEqualTo(restoredLast.getPath());
    assertThat(restoredFirst.getArtifact()).isSameInstanceAs(restoredLast.getArtifact());
    assertThat(restoredFirst.getArtifact())
        .isSameInstanceAs(restored.serializationData().files().get(0));
    assertThat(restoredTree.getMapping().get(PathFragment.create("workspace/same")))
        .isEqualTo(first);
    assertThat(restoredTree.getMapping().get(PathFragment.create("same"))).isEqualTo(first);
    assertThat(fingerprint(restoredTree, true))
        .isEqualTo(fingerprint(rich(original).getRunfilesTree(), true));
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<?>> originals) {}

  private Forgotten encodeAndForget(NativeRunfilesValueCodec codec) throws Exception {
    var original = simpleValue();
    var rich = rich(original);
    return new Forgotten(
        encode(codec, original),
        ImmutableList.of(
            new WeakReference<>(original),
            new WeakReference<>(rich),
            new WeakReference<>(rich.getRunfilesTree()),
            new WeakReference<>(rich.serializationData().files().getFirst())));
  }

  @Test
  public void codecDoesNotRetainOriginalPayloadAndRepeatedReadsHaveSeparateIdentityDomains()
      throws Exception {
    var codec = codec();
    var forgotten = encodeAndForget(codec);
    for (var reference : forgotten.originals()) {
      GcFinalization.awaitClear(reference);
    }
    var first = rich(codec.read(key, forgotten.bytes()));
    var second = rich(codec.read(key, forgotten.bytes()));
    assertThat(first).isEqualTo(second);
    assertThat(first).isNotSameInstanceAs(second);
    assertThat(first.getRunfilesTree()).isNotSameInstanceAs(second.getRunfilesTree());
    assertThat(first.serializationData().files().getFirst())
        .isNotSameInstanceAs(second.serializationData().files().getFirst());
  }

  @Test
  public void canonicalEmptyRunfilesRetainsSingletonAndNativeEmptySetOrders() throws Exception {
    var original =
        value(
            tree(Runfiles.EMPTY, null, false, true, RunfileSymlinksMode.SKIP),
            ImmutableList.of(),
            ImmutableList.of());
    var restored = rich(codec().read(key, encode(codec(), original)));
    var restoredTree = (RunfilesTreeImpl) restored.getRunfilesTree();
    assertThat(restoredTree.serializationData().runfiles()).isSameInstanceAs(Runfiles.EMPTY);
    var data = restoredTree.serializationData().runfiles().serializationData();
    assertThat(data.artifacts()).isSameInstanceAs(NestedSetBuilder.emptySet(Order.COMPILE_ORDER));
    assertThat(data.symlinks()).isSameInstanceAs(NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    assertThat(data.rootSymlinks()).isSameInstanceAs(data.symlinks());
    assertThat(data.cachedAllArtifacts()).isNull();
    assertThat(restoredTree.getMapping()).isEqualTo(rich(original).getRunfilesTree().getMapping());
    assertThat(restored).isEqualTo(rich(original));
  }

  @Test
  public void unknownTreeAndCustomSupplierRejectWithoutInvokingCallbacks() throws Exception {
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    var calls = new AtomicInteger();
    var customTree =
        new RunfilesTreeImpl(
            output().getExecPath(), new Runfiles.Builder("workspace").addArtifact(file).build()) {
          @Override
          public java.util.SortedMap<PathFragment, Artifact> getMapping() {
            calls.incrementAndGet();
            return super.getMapping();
          }
        };
    var original = value(customTree, ImmutableList.of(file), ImmutableList.of(metadata(0)));
    calls.set(0);
    assertThrows(SerializationException.class, () -> encode(codec(), original));
    assertThat(calls.get()).isEqualTo(0);

    var supplier =
        new Runfiles.EmptyFilesSupplier() {
          @Override
          public Iterable<PathFragment> getExtraPaths(Set<PathFragment> manifestPaths) {
            calls.incrementAndGet();
            return ImmutableList.of();
          }

          @Override
          public void fingerprint(Fingerprint fp) {
            calls.incrementAndGet();
          }
        };
    var customRunfiles =
        new Runfiles.Builder("workspace").addArtifact(file).setEmptyFilesSupplier(supplier).build();
    var supplied =
        value(
            tree(customRunfiles, null, false, false, RunfileSymlinksMode.CREATE),
            ImmutableList.of(file),
            ImmutableList.of(metadata(0)));
    calls.set(0);
    assertThrows(SerializationException.class, () -> encode(codec(), supplied));
    assertThat(calls.get()).isEqualTo(0);
    assertThat(codec().read(key, encode(codec(), simpleValue()))).isNotNull();
  }

  @Test
  public void nonregularMetadataUnsupportedSourceOwnerAndTreesStayOutsideFiniteSubset()
      throws Exception {
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    var tree =
        tree(
            new Runfiles.Builder("workspace").addArtifact(file).build(),
            null,
            false,
            false,
            RunfileSymlinksMode.CREATE);
    for (var unsupported :
        ImmutableList.of(
            FileArtifactValue.createForRemoteFile(new byte[] {1}, 17, 1),
            FileArtifactValue.createForDirectoryWithHash(new byte[] {1}),
            FileArtifactValue.createForNormalFile(new byte[65], null, 17))) {
      var original = value(tree, ImmutableList.of(file), ImmutableList.of(unsupported));
      assertThrows(SerializationException.class, () -> encode(codec(), original));
    }
    var unknownOwner =
        source("pkg/unknown", () -> Label.parseCanonicalUnchecked("//unknown:owner"));
    var unknownValue =
        value(
            tree(
                new Runfiles.Builder("workspace").addArtifact(unknownOwner).build(),
                null,
                false,
                false,
                RunfileSymlinksMode.CREATE),
            ImmutableList.of(unknownOwner),
            ImmutableList.of(metadata(0)));
    assertThrows(SerializationException.class, () -> encode(codec(), unknownValue));
    var directory =
        TreeArtifact.create(
            outputRoot,
            outputRoot.getExecPath().getRelative("directory"),
            key.getActionLookupKey());
    directory.setGeneratingActionKey(key);
    var treeValue =
        envelope(
            new RunfilesArtifactValue(
                tree,
                ImmutableList.of(file),
                ImmutableList.of(metadata(0)),
                ImmutableList.of(directory),
                ImmutableList.of(TreeArtifactValue.empty()),
                ImmutableList.of(),
                ImmutableList.of()),
            FileArtifactValue.RUNFILES_TREE_MARKER);
    assertThrows(SerializationException.class, () -> encode(codec(), treeValue));
    var fileset =
        FilesetArtifact.create(
            outputRoot, outputRoot.getExecPath().getRelative("fileset"), key.getActionLookupKey());
    fileset.setGeneratingActionKey(key);
    var filesetValue =
        envelope(
            new RunfilesArtifactValue(
                tree,
                ImmutableList.of(file),
                ImmutableList.of(metadata(0)),
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(fileset),
                ImmutableList.of(FilesetOutputTree.EMPTY)),
            FileArtifactValue.RUNFILES_TREE_MARKER);
    assertThrows(SerializationException.class, () -> encode(codec(), filesetValue));
  }

  @Test
  public void resolvedRegularMetadataPreservesPathProxyFlatteningAndPageAliasesWithoutIo()
      throws Exception {
    var first = generated("first", foreignKey("producer", "resolved", 0));
    var second = generated("second", first.getGeneratingActionKey());
    var tree =
        tree(
            new Runfiles.Builder("workspace").addArtifact(first).addArtifact(second).build(),
            null,
            false,
            false,
            RunfileSymlinksMode.CREATE);
    for (int n : ImmutableList.of(0, 1)) {
      var regular = metadata(n);
      var path = PathFragment.create("/outside-execroot/sdk/resolved-" + n);
      var wrapped = FileArtifactValue.createFromExistingWithResolvedPath(regular, path);
      var flattened = FileArtifactValue.createFromExistingWithResolvedPath(wrapped, path);
      var original =
          value(tree, ImmutableList.of(first, second), ImmutableList.of(flattened, flattened));
      var codec = codec();
      var restored = codec.read(key, encode(codec, original));
      var values = rich(restored).serializationData().fileValues();
      assertThat(values.get(0)).isSameInstanceAs(values.get(1));
      assertThat(values.get(0)).isNotSameInstanceAs(flattened);
      assertThat(values.get(0).getClass()).isEqualTo(flattened.getClass());
      assertThat(values.get(0)).isEqualTo(flattened);
      assertThat(values.get(0).hashCode()).isEqualTo(flattened.hashCode());
      assertThat(values.get(0).getResolvedPath()).isEqualTo(path);
      assertThat(values.get(0).getContentsProxy()).isEqualTo(regular.getContentsProxy());
      assertThat(values.get(0).getDigest()).isEqualTo(regular.getDigest());
      assertThat(values.get(0).getSize()).isEqualTo(regular.getSize());
      assertThat(rich(restored).getMetadata()).isEqualTo(rich(original).getMetadata());
      assertThat(fingerprint(rich(restored).getRunfilesTree(), true))
          .isEqualTo(fingerprint(tree, true));
    }
  }

  @Test
  public void resolvedRemoteInlineDirectoryAndDishonestDelegatesFailClosed() throws Exception {
    var ordinary = metadata(1);
    var path = PathFragment.create("/unsupported/resolved");
    var dishonest = new RegularLookingMetadata(ordinary);
    var dishonestWrapper = FileArtifactValue.createFromExistingWithResolvedPath(dishonest, path);
    var regularWrapper = FileArtifactValue.createFromExistingWithResolvedPath(ordinary, path);
    assertThat(dishonestWrapper.equals(regularWrapper)).isTrue();
    assertThat(regularWrapper.equals(dishonestWrapper)).isFalse();
    for (var delegate :
        ImmutableList.of(
            dishonest,
            FileArtifactValue.createForRemoteFile(ordinary.getDigest(), ordinary.getSize(), 2),
            FileArtifactValue.createForRemoteFileWithMaterializationData(
                ordinary.getDigest(), ordinary.getSize(), 2, null, true),
            FileArtifactValue.createForInlineFile(
                new byte[] {1, 2, 3}, fileSystem.getDigestFunction().getHashFunction()),
            FileArtifactValue.createForDirectoryWithHash(new byte[] {1}),
            FileArtifactValue.createForDirectoryWithMtime(123),
            FileArtifactValue.createForNormalFile(new byte[65], null, 17))) {
      var original =
          singleFileValue(FileArtifactValue.createFromExistingWithResolvedPath(delegate, path));
      assertThrows(SerializationException.class, () -> encode(codec(), original));
    }
    assertThat(codec().read(key, encode(codec(), singleFileValue(regularWrapper)))).isNotNull();
  }

  @Test
  public void resolvedPathsAndMetadataFramingRemainBoundedAndStrict() throws Exception {
    var codec = codec();
    assertThat(codec.formatId()).startsWith("strict-native-runfiles-prerequisite-v4:");
    for (String path : ImmutableList.of("/" + "x".repeat(1025), "/a".repeat(65))) {
      var original =
          singleFileValue(
              FileArtifactValue.createFromExistingWithResolvedPath(
                  metadata(0), PathFragment.create(path)));
      assertThrows(SerializationException.class, () -> encode(codec, original));
    }
    byte[] digest = {41, 42, 43, 44, 45, 46, 47};
    var path = PathFragment.create("/unique-resolved-path-framing-check");
    var original =
        singleFileValue(
            FileArtifactValue.createFromExistingWithResolvedPath(
                FileArtifactValue.createForNormalFile(digest, null, 17), path));
    byte[] bytes = encode(codec, original);
    int digestAt = uniqueOffset(bytes, digest);
    assertThat(bytes[digestAt - 1]).isEqualTo((byte) digest.length);
    assertThat(bytes[digestAt - 2]).isEqualTo((byte) 1);
    byte[] invalidTag = bytes.clone();
    invalidTag[digestAt - 2] = 3;
    byte[] longDigest = bytes.clone();
    longDigest[digestAt - 1] = 65;
    byte[] relativePath = bytes.clone();
    relativePath[uniqueOffset(bytes, path.getPathString().getBytes(StandardCharsets.UTF_8))] = 'x';
    byte[] oldVersion = bytes.clone();
    oldVersion[4] = 1;
    for (byte[] malformed :
        ImmutableList.of(
            invalidTag,
            longDigest,
            relativePath,
            oldVersion,
            Arrays.copyOf(bytes, digestAt + 2),
            Arrays.copyOf(bytes, bytes.length - 1))) {
      assertThrows(SerializationException.class, () -> codec.read(key, malformed));
    }
    assertThat(codec.read(key, bytes)).isNotNull();
  }

  @Test
  public void unresolvedInputsRestoreAfterDeletionOrReplacementWithoutFilesystemReads()
      throws Exception {
    var owner = foreignKey("symlinks", "unresolved", 3);
    for (boolean replaced : ImmutableList.of(false, true)) {
      var first = unresolved("link-" + replaced + "-a", owner);
      var second = unresolved("link-" + replaced + "-b", owner);
      FileArtifactValue metadata;
      String target = replaced ? "/absolute/missing/target" : "../missing/caf\u00e9";
      fileSystem.allowFixtureIo = true;
      try {
        first.getPath().getParentDirectory().createDirectoryAndParents();
        first.getPath().createSymbolicLink(PathFragment.create(target));
        second.getPath().createSymbolicLink(PathFragment.create(target));
        metadata = FileArtifactValue.createForUnresolvedSymlink(first);
      } finally {
        fileSystem.allowFixtureIo = false;
      }
      var tree =
          tree(
              new Runfiles.Builder("workspace").addArtifact(first).addArtifact(second).build(),
              null,
              false,
              false,
              RunfileSymlinksMode.CREATE);
      var original =
          value(tree, ImmutableList.of(first, second), ImmutableList.of(metadata, metadata));
      var codec = codec();
      byte[] bytes = encode(codec, original);
      fileSystem.allowFixtureIo = true;
      try {
        first.getPath().delete();
        second.getPath().delete();
        if (replaced) {
          first.getPath().createSymbolicLink(PathFragment.create("../different-now"));
          second.getPath().createSymbolicLink(PathFragment.create("../different-now"));
        }
      } finally {
        fileSystem.allowFixtureIo = false;
      }

      var restored = rich(codec.read(key, bytes));
      var data = restored.serializationData();
      for (Artifact input : data.files()) {
        assertThat(input.getClass()).isEqualTo(UnresolvedSymlinkArtifact.class);
        assertThat(input.isSymlink()).isTrue();
        assertThat(((DerivedArtifact) input).getGeneratingActionKey()).isEqualTo(owner);
      }
      var actual = data.fileValues().getFirst();
      assertThat(actual).isSameInstanceAs(data.fileValues().get(1));
      assertThat(actual).isNotSameInstanceAs(metadata);
      assertThat(actual.getClass()).isEqualTo(metadata.getClass());
      assertThat(actual).isEqualTo(metadata);
      assertThat(actual.hashCode()).isEqualTo(metadata.hashCode());
      assertThat(actual.getType()).isEqualTo(FileStateType.SYMLINK);
      assertThat(actual.getSize()).isEqualTo(0);
      assertThat(actual.getUnresolvedSymlinkTarget()).isEqualTo(target);
      assertThat(actual.getDigest()).isEqualTo(metadata.getDigest());
      // Independent native-format golden: SHA256 of Latin-1 target, with the first byte xor 0xff.
      assertThat(HexFormat.of().formatHex(actual.getDigest()))
          .isEqualTo(
              replaced
                  ? "a61fc9e317d5844fc1e2eb466c2a2b996b57a4d0cd51f61354d3aa5e330e297c"
                  : "9984f49daaa4c80b20669813604864c08e514d4c8d5bbb12b35b64c6618d2d2f");
      assertThat(restored.getMetadata()).isEqualTo(rich(original).getMetadata());
      assertThat(restored.getRunfilesTree().getMapping().values())
          .containsAtLeastElementsIn(data.files());
    }
  }

  @Test
  public void unresolvedNativeFactoryAndCodecRejectUnboundedNoncanonicalTargets() throws Exception {
    var hash = fileSystem.getDigestFunction().getHashFunction();
    for (String target : ImmutableList.of(".", "a\0b", "a//b", "a/../b")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> FileArtifactValue.createForUnresolvedSymlinkForSerialization(target, hash));
    }
    var input = unresolved("bounded-link", key);
    // Native readlink returns normalized PathFragment text, including empty text for '.'.
    var empty = FileArtifactValue.createForUnresolvedSymlinkForSerialization("", hash);
    var restoredEmpty =
        rich(codec().read(key, encode(codec(), unresolvedValue(input, empty))))
            .serializationData()
            .fileValues()
            .getFirst();
    assertThat(restoredEmpty.getUnresolvedSymlinkTarget()).isEmpty();
    assertThat(HexFormat.of().formatHex(restoredEmpty.getDigest()))
        .isEqualTo("1cb0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    for (String target : ImmutableList.of("x".repeat(1025), "a/".repeat(64) + "z")) {
      var metadata = FileArtifactValue.createForUnresolvedSymlinkForSerialization(target, hash);
      assertThrows(
          SerializationException.class, () -> encode(codec(), unresolvedValue(input, metadata)));
    }
  }

  @Test
  public void unresolvedInputKindsAndNativeDigestMustAgree() throws Exception {
    var input = unresolved("checked-link", key);
    var metadata =
        FileArtifactValue.createForUnresolvedSymlinkForSerialization(
            "../target", fileSystem.getDigestFunction().getHashFunction());
    assertThrows(
        SerializationException.class, () -> encode(codec(), unresolvedValue(input, metadata(0))));
    assertThrows(SerializationException.class, () -> encode(codec(), singleFileValue(metadata)));
    var fake = new UnresolvedLookingMetadata(metadata);
    assertThrows(SerializationException.class, () -> encode(codec(), unresolvedValue(input, fake)));
    // Native digest arrays are exposed to callers. Do not authenticate a modified producer value.
    metadata.getDigest()[0] ^= 1;
    assertThrows(
        SerializationException.class, () -> encode(codec(), unresolvedValue(input, metadata)));
  }

  @Test
  public void unresolvedWireRejectsNoncanonicalTargetsAndPriorFormat() throws Exception {
    String target = "unique-unresolved/target";
    var input = unresolved("wire-link", key);
    var metadata =
        FileArtifactValue.createForUnresolvedSymlinkForSerialization(
            target, fileSystem.getDigestFunction().getHashFunction());
    var codec = codec();
    byte[] bytes = encode(codec, unresolvedValue(input, metadata));
    int at = uniqueOffset(bytes, target.getBytes(StandardCharsets.UTF_8));
    byte[] nul = bytes.clone();
    nul[at] = 0;
    byte[] noncanonical = bytes.clone();
    noncanonical[at + target.indexOf('/') - 1] = '/';
    byte[] prior = bytes.clone();
    prior[4] = 2;
    byte[] badArtifact = bytes.clone();
    int artifactAt =
        uniqueOffset(bytes, input.getExecPathString().getBytes(StandardCharsets.UTF_8));
    badArtifact[artifactAt] = '/';
    for (byte[] malformed :
        ImmutableList.of(nul, noncanonical, prior, badArtifact, Arrays.copyOf(bytes, at + 3))) {
      assertThrows(SerializationException.class, () -> codec.read(key, malformed));
    }
    assertThat(codec.read(key, bytes)).isNotNull();
  }

  private ActionExecutionValue unresolvedValue(Artifact input, FileArtifactValue metadata) {
    return value(
        tree(
            new Runfiles.Builder("workspace").addArtifact(input).build(),
            null,
            false,
            false,
            RunfileSymlinksMode.CREATE),
        ImmutableList.of(input),
        ImmutableList.of(metadata));
  }

  private static final class UnresolvedLookingMetadata extends FileArtifactValue {
    private final FileArtifactValue delegate;

    UnresolvedLookingMetadata(FileArtifactValue delegate) {
      this.delegate = delegate;
    }

    @Override
    public FileStateType getType() {
      return FileStateType.SYMLINK;
    }

    @Override
    public byte[] getDigest() {
      return delegate.getDigest();
    }

    @Override
    public String getUnresolvedSymlinkTarget() {
      return delegate.getUnresolvedSymlinkTarget();
    }

    @Override
    public long getSize() {
      return 0;
    }

    @Override
    public long getModifiedTime() {
      throw new AssertionError("Unexpected mtime read");
    }

    @Override
    public boolean wasModifiedSinceDigest(com.google.devtools.build.lib.vfs.Path path) {
      throw new AssertionError("Unexpected filesystem read");
    }
  }

  private static int uniqueOffset(byte[] bytes, byte[] pattern) {
    int found = -1;
    for (int i = 0; i <= bytes.length - pattern.length; i++) {
      if (Arrays.equals(bytes, i, i + pattern.length, pattern, 0, pattern.length)) {
        assertThat(found).isEqualTo(-1);
        found = i;
      }
    }
    assertThat(found).isAtLeast(0);
    return found;
  }

  /** Matches public scalars and lies in equals, but is not the exact native regular class. */
  private static final class RegularLookingMetadata extends FileArtifactValue {
    private final FileArtifactValue regular;

    RegularLookingMetadata(FileArtifactValue regular) {
      this.regular = regular;
    }

    @Override
    public FileStateType getType() {
      return FileStateType.REGULAR_FILE;
    }

    @Override
    public byte[] getDigest() {
      return regular.getDigest();
    }

    @Override
    public FileContentsProxy getContentsProxy() {
      return regular.getContentsProxy();
    }

    @Override
    public long getSize() {
      return regular.getSize();
    }

    @Override
    public long getModifiedTime() {
      throw new AssertionError("Unexpected filesystem metadata access");
    }

    @Override
    public boolean wasModifiedSinceDigest(com.google.devtools.build.lib.vfs.Path path) {
      throw new AssertionError("Unexpected filesystem access");
    }

    @Override
    public boolean equals(Object other) {
      return true;
    }

    @Override
    public int hashCode() {
      return regular.hashCode();
    }
  }

  @Test
  public void exactMarkerKeySchemaAndRecordFramingAreEnforced() throws Exception {
    var codec = codec();
    var original = simpleValue();
    var wrongMarker = envelope(rich(original), FileArtifactValue.MISSING_FILE_MARKER);
    assertThrows(SerializationException.class, () -> encode(codec, wrongMarker));
    byte[] bytes = encode(codec, original);
    var wrongKey =
        ActionLookupData.createUnshareable(key.getActionLookupKey(), key.getActionIndex() + 1);
    assertThrows(SerializationException.class, () -> codec.read(wrongKey, bytes));
    assertThrows(
        SerializationException.class,
        () -> codec(LIMITS, RECORD_LIMIT, "cd".repeat(32)).read(key, bytes));
    for (byte[] malformed :
        ImmutableList.of(
            new byte[0],
            Arrays.copyOf(bytes, bytes.length - 1),
            Arrays.copyOf(bytes, bytes.length + 1))) {
      assertThrows(SerializationException.class, () -> codec.read(key, malformed));
    }
    byte[] badHeader = bytes.clone();
    badHeader[0] ^= 1;
    assertThrows(SerializationException.class, () -> codec.read(key, badHeader));
    assertThat(codec.read(key, bytes)).isNotNull();
  }

  @Test
  public void mappingSymlinkAndRepositoryManifestMustHaveUniqueMetadataInputs() throws Exception {
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    var missing = source("pkg/missing", ArtifactOwner.NULL_OWNER);
    var files = ImmutableList.<Artifact>of(file);
    var values = ImmutableList.of(metadata(0));
    var missingDirect =
        value(
            tree(
                new Runfiles.Builder("workspace").addArtifact(file).addArtifact(missing).build(),
                null,
                false,
                false,
                RunfileSymlinksMode.CREATE),
            files,
            values);
    var missingSymlink =
        value(
            tree(
                new Runfiles.Builder("workspace")
                    .addArtifact(file)
                    .addSymlink(PathFragment.create("missing-link"), missing)
                    .build(),
                null,
                false,
                false,
                RunfileSymlinksMode.CREATE),
            files,
            values);
    var missingManifest =
        value(
            tree(
                new Runfiles.Builder("workspace").addArtifact(file).build(),
                generated("repo_mapping", foreignKey("manifest", "runfiles-manifest", 2)),
                false,
                false,
                RunfileSymlinksMode.CREATE),
            files,
            values);
    var duplicate =
        value(
            tree(
                new Runfiles.Builder("workspace").addArtifact(file).build(),
                null,
                false,
                false,
                RunfileSymlinksMode.CREATE),
            ImmutableList.of(file, file),
            ImmutableList.of(metadata(0), metadata(0)));
    for (var invalid :
        ImmutableList.of(missingDirect, missingSymlink, missingManifest, duplicate)) {
      assertThrows(SerializationException.class, () -> encode(codec(), invalid));
    }
  }

  @Test
  public void cachedArtifactsMustMatchTheActualRunfilesUnion() throws Exception {
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    var linked = source("pkg/linked", ArtifactOwner.NULL_OWNER);
    var extra = source("pkg/extra", ArtifactOwner.NULL_OWNER);
    NestedSet<Artifact> artifacts = NestedSetBuilder.create(Order.STABLE_ORDER, file);
    NestedSet<SymlinkEntry> links =
        NestedSetBuilder.create(
            Order.STABLE_ORDER,
            SymlinkEntry.fromSerialization(PathFragment.create("linked"), linked));
    for (NestedSet<Artifact> inconsistent :
        ImmutableList.<NestedSet<Artifact>>of(
            NestedSetBuilder.<Artifact>emptySet(Order.STABLE_ORDER),
            artifacts,
            NestedSetBuilder.create(Order.STABLE_ORDER, file, linked, extra))) {
      var runfiles =
          Runfiles.fromSerializationData(
              new Runfiles.SerializationData(
                  "workspace",
                  artifacts,
                  links,
                  NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                  Runfiles.ConflictPolicy.WARN,
                  inconsistent));
      var original =
          value(
              tree(runfiles, null, false, false, RunfileSymlinksMode.CREATE),
              ImmutableList.of(file, linked, extra),
              ImmutableList.of(metadata(0), metadata(1), metadata(2)));
      assertThrows(SerializationException.class, () -> encode(codec(), original));
    }
  }

  @Test
  public void repeatedLeafSlotsCannotHideAnOversizedBackingArray() throws Exception {
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    var children = new Object[4097];
    Arrays.fill(children, file);
    NestedSet<Artifact> artifacts =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 2, children, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                artifacts,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                null));
    var original =
        value(
            tree(runfiles, null, false, false, RunfileSymlinksMode.CREATE),
            ImmutableList.of(file),
            ImmutableList.of(metadata(0)));
    assertThrows(SerializationException.class, () -> encode(codec(), original));
  }

  private ActionExecutionValue sharedDagValue(int maximumDepth) {
    var file = source("pkg/deep-shared", ArtifactOwner.NULL_OWNER);
    Object[] shared = {file, file};
    Object deep = shared;
    for (int i = 0; i < maximumDepth - 2; i++) {
      deep = new Object[] {deep, file};
    }
    // The shared array is first visited at depth1, then at maximumDepth-1. Its leaf
    // still adds one level when reached through the later, deeper alias.
    Object[] children = {shared, deep};
    NestedSet<Artifact> artifacts =
        NestedSet.forDeserialization(Order.STABLE_ORDER, maximumDepth + 1, children, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                artifacts,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                artifacts));
    return value(
        tree(runfiles, null, false, true, RunfileSymlinksMode.CREATE),
        ImmutableList.of(file),
        ImmutableList.of(metadata(0)));
  }

  private NativeRunfilesValueCodec profiledCodec(RunfilesAdmissionProfile profile) {
    return new NativeRunfilesValueCodec(
        fileSystem,
        ImmutableList.of(CoreOptions.class),
        RUNTIME,
        profile.serializationLimits(),
        RECORD_LIMIT,
        profile);
  }

  private ActionExecutionValue largeProfileValue(int fileCount, int depth) {
    var files = ImmutableList.<Artifact>builderWithExpectedSize(fileCount);
    var values = ImmutableList.<FileArtifactValue>builderWithExpectedSize(fileCount);
    for (int i = 0; i < fileCount; i++) {
      files.add(source("wide/file" + i, ArtifactOwner.NULL_OWNER));
      values.add(metadata(i));
    }
    var inputs = files.build();
    Object[] shared = inputs.toArray();
    Object deep = shared;
    for (int i = 0; i < depth - 2; i++) {
      deep = new Object[] {deep, inputs.getFirst()};
    }
    Object[] children = {shared, deep};
    var artifacts =
        NestedSet.<Artifact>forDeserialization(Order.COMPILE_ORDER, depth + 1, children, null, 0);
    var cached =
        NestedSet.<Artifact>forDeserialization(Order.STABLE_ORDER, depth + 1, children, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                artifacts,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                cached));
    return value(
        tree(runfiles, null, false, true, RunfileSymlinksMode.CREATE), inputs, values.build());
  }

  @Test
  public void wideCodecMeasuresActualLargeSerializationAndPreservesDeepDagIdentity()
      throws Exception {
    var profile = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    var codec = profiledCodec(profile);
    var original = largeProfileValue(2048, 58);
    var bytes = new ByteArrayOutputStream();
    var written = codec.writeMeasured(key, original, bytes);
    assertThat(written.objects()).isGreaterThan(2048);
    assertThat(written.memoReservations()).isGreaterThan(2048);
    assertThat(written.dagEdges()).isGreaterThan(2048);
    assertThat(written.collectionEntries()).isGreaterThan(2048);
    assertThat(written.allocationBytes()).isAtMost(profile.codecWorkBytes());
    var decoded = codec.readMeasured(key, bytes.toByteArray());
    assertThat(decoded.measurement().memoReservations()).isGreaterThan(2048);
    assertThat(decoded.measurement().allocationBytes()).isAtMost(profile.codecWorkBytes());
    assertThat(decoded.measurement().peakDepth())
        .isAtMost(profile.serializationLimits().maxDepth());
    var rich = rich(decoded.value());
    assertThat(rich.serializationData().files()).hasSize(2048);
    var data =
        ((RunfilesTreeImpl) rich.getRunfilesTree())
            .serializationData()
            .runfiles()
            .serializationData();
    Object[] root = (Object[]) data.artifacts().getChildren();
    Object deep = root[1];
    for (int i = 0; i < 56; i++) {
      deep = ((Object[]) deep)[0];
    }
    assertThat(deep).isSameInstanceAs(root[0]);
    assertThat(data.cachedAllArtifacts().getChildren()).isSameInstanceAs(root);
    assertThat(((Object[]) deep)[0]).isSameInstanceAs(rich.serializationData().files().getFirst());
    assertThat(fingerprint(rich.getRunfilesTree(), true))
        .isEqualTo(fingerprint(rich(original).getRunfilesTree(), true));
    // This codec-only shape intentionally exceeds the old cumulative 4096 expansion slots;
    // codec reservations are not a claim that the stricter identity adapter admits all maxima.
    assertThrows(SerializationException.class, () -> encode(codec(), original));
  }

  @Test
  public void explicitTinyProfileMatchesDefaultAndProfilesCannotReadEachOthersRecords()
      throws Exception {
    var value = simpleValue();
    var tiny = profiledCodec(RunfilesAdmissionProfile.TINY_V1);
    var wide = profiledCodec(RunfilesAdmissionProfile.WIDE_CENSUS_V1);
    byte[] defaultBytes = encode(codec(), value);
    assertThat(tiny.formatId()).isEqualTo(codec().formatId());
    assertThat(encode(tiny, value)).isEqualTo(defaultBytes);
    assertThat(wide.formatId()).isNotEqualTo(tiny.formatId());
    byte[] wideBytes = encode(wide, value);
    assertThrows(SerializationException.class, () -> tiny.read(key, wideBytes));
    assertThrows(SerializationException.class, () -> wide.read(key, defaultBytes));
  }

  @Test
  public void wideProfileStillRejectsUnknownMetadataAndExcessiveDeclaredLimits() throws Exception {
    var wide = profiledCodec(RunfilesAdmissionProfile.WIDE_CENSUS_V1);
    var unsupported = singleFileValue(FileArtifactValue.createForRemoteFile(new byte[] {1}, 17, 1));
    assertThrows(SerializationException.class, () -> encode(wide, unsupported));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NativeRunfilesValueCodec(
                fileSystem,
                ImmutableList.of(CoreOptions.class),
                RUNTIME,
                RunfilesAdmissionProfile.WIDE_CENSUS_V1.serializationLimits(),
                RECORD_LIMIT,
                RunfilesAdmissionProfile.TINY_V1));
    var deep = sharedDagValue(65);
    assertThrows(SerializationException.class, () -> encode(wide, deep));
  }

  @Test
  public void wideRecordCeilingIsExactWhileLegacyTinyConstructorRemainsCompatible() {
    var profile = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    assertThat(
            new NativeRunfilesValueCodec(
                fileSystem,
                ImmutableList.of(CoreOptions.class),
                RUNTIME,
                profile.serializationLimits(),
                profile.maximumRecordBytes(),
                profile))
        .isNotNull();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NativeRunfilesValueCodec(
                fileSystem,
                ImmutableList.of(CoreOptions.class),
                RUNTIME,
                profile.serializationLimits(),
                profile.maximumRecordBytes() + 1,
                profile));
    // Constructor compatibility only; this does not expand tiny adapter/pager admission.
    assertThat(codec(LIMITS, 64 << 20, RUNTIME)).isNotNull();
  }

  @Test
  public void deepSharedDagRoundTripsAtTheActualDepthBoundary() throws Exception {
    for (int depth : new int[] {58, 64}) {
      var original = sharedDagValue(depth);
      var restored = rich(codec().read(key, encode(codec(), original)));
      var restoredTree = (RunfilesTreeImpl) restored.getRunfilesTree();
      var data = restoredTree.serializationData().runfiles().serializationData();
      Object[] root = (Object[]) data.artifacts().getChildren();
      Object deep = root[1];
      for (int i = 0; i < depth - 2; i++) {
        deep = ((Object[]) deep)[0];
      }
      assertThat(deep).isSameInstanceAs(root[0]);
      assertThat(data.cachedAllArtifacts()).isSameInstanceAs(data.artifacts());
      assertThat(((Object[]) deep)[0])
          .isSameInstanceAs(restored.serializationData().files().get(0));
      assertThat(fingerprint(restoredTree, true))
          .isEqualTo(fingerprint(rich(original).getRunfilesTree(), true));
    }
  }

  @Test
  public void laterDeeperAliasCannotHideAnOverDepthSubtree() throws Exception {
    var original = sharedDagValue(65);
    assertThat(assertThrows(SerializationException.class, () -> encode(codec(), original)))
        .hasMessageThat()
        .contains("Runfiles nested DAG exceeds finite traversal bound");
  }

  @Test
  public void activeAncestorAliasIsRejectedWithoutRecursiveTraversal() throws Exception {
    var original = sharedDagValue(4);
    var tree = (RunfilesTreeImpl) rich(original).getRunfilesTree();
    Object[] root =
        (Object[])
            tree.serializationData().runfiles().serializationData().artifacts().getChildren();
    // Construct native metadata while the graph is valid, then present a quiescent malformed DAG
    // to the codec. The rejection must happen before native mapping reconstruction.
    root[1] = root;
    assertThat(assertThrows(SerializationException.class, () -> encode(codec(), original)))
        .hasMessageThat()
        .contains("Cyclic runfiles nested DAG");
  }

  @Test
  public void recordByteLimitBoundsPartialWritesAndRejectsOversizedReads() throws Exception {
    var file = source("pkg/" + "x".repeat(900), ArtifactOwner.NULL_OWNER);
    var original =
        value(
            tree(
                new Runfiles.Builder("workspace").addArtifact(file).build(),
                null,
                false,
                false,
                RunfileSymlinksMode.CREATE),
            ImmutableList.of(file),
            ImmutableList.of(metadata(0)));
    byte[] bytes = encode(codec(), original);
    assertThat(bytes.length).isGreaterThan(256);
    var shortRecord = codec(LIMITS, 256, RUNTIME);
    assertThrows(SerializationException.class, () -> shortRecord.read(key, bytes));
    var out = new ByteArrayOutputStream();
    assertThrows(SerializationException.class, () -> shortRecord.write(key, original, out));
    assertThat(out.size()).isAtMost(256);
  }

  @Test
  public void lowAllocationBudgetAndLongSegmentedPathsRejectBeforeNativeReconstruction()
      throws Exception {
    var original = simpleValue();
    var codec = codec();
    byte[] bytes = encode(codec, original);
    var constrained =
        codec(
            new SerializationLimits(200000, 100000, 128, 65536, 2000000, 512),
            RECORD_LIMIT,
            RUNTIME);
    assertThrows(SerializationException.class, () -> encode(constrained, original));
    assertThrows(SerializationException.class, () -> constrained.read(key, bytes));
    for (String path : ImmutableList.of("segment/".repeat(65) + "file", "x".repeat(1025))) {
      var file = source(path, ArtifactOwner.NULL_OWNER);
      var value =
          value(
              tree(
                  new Runfiles.Builder("workspace").addArtifact(file).build(),
                  null,
                  false,
                  false,
                  RunfileSymlinksMode.CREATE),
              ImmutableList.of(file),
              ImmutableList.of(metadata(0)));
      assertThrows(SerializationException.class, () -> encode(codec, value));
    }
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    var longPrefix =
        value(
            tree(
                new Runfiles.Builder("w".repeat(257)).addArtifact(file).build(),
                null,
                false,
                false,
                RunfileSymlinksMode.CREATE),
            ImmutableList.of(file),
            ImmutableList.of(metadata(0)));
    assertThrows(SerializationException.class, () -> encode(codec, longPrefix));
    assertThat(codec.read(key, bytes)).isNotNull();
  }

  /** The test data is path-only; any accidental filesystem hydration fails immediately. */
  private static final class NoIoFileSystem extends InMemoryFileSystem {
    private volatile boolean allowFixtureIo;

    private NoIoFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public FileStatus stat(PathFragment path, boolean followSymlinks) throws IOException {
      if (allowFixtureIo) {
        return super.stat(path, followSymlinks);
      }
      throw new AssertionError("Unexpected stat during native runfiles serialization");
    }

    @Override
    public InputStream getInputStream(PathFragment path) throws IOException {
      if (allowFixtureIo) {
        return super.getInputStream(path);
      }
      throw new AssertionError("Unexpected file read during native runfiles serialization");
    }

    @Override
    public PathFragment readSymbolicLink(PathFragment path) throws IOException {
      if (allowFixtureIo) {
        return super.readSymbolicLink(path);
      }
      throw new AssertionError("Unexpected readlink during native runfiles serialization");
    }

    @Override
    public byte[] getxattr(PathFragment path, String name, boolean followSymlinks)
        throws IOException {
      if (allowFixtureIo) {
        return super.getxattr(path, name, followSymlinks);
      }
      throw new AssertionError("Unexpected metadata read during native runfiles serialization");
    }
  }
}
