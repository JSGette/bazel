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
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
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
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Set;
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
    var file = source("pkg/source", ArtifactOwner.NULL_OWNER);
    return value(
        tree(
            new Runfiles.Builder("workspace").addArtifact(file).build(),
            null,
            false,
            false,
            RunfileSymlinksMode.CREATE),
        ImmutableList.of(file),
        ImmutableList.of(metadata(0)));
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
            FileArtifactValue.createFromExistingWithResolvedPath(
                metadata(0), PathFragment.create("/resolved/source")),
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
    private NoIoFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public FileStatus stat(PathFragment path, boolean followSymlinks) {
      throw new AssertionError("Unexpected stat during native runfiles serialization");
    }

    @Override
    public InputStream getInputStream(PathFragment path) {
      throw new AssertionError("Unexpected file read during native runfiles serialization");
    }

    @Override
    public PathFragment readSymbolicLink(PathFragment path) {
      throw new AssertionError("Unexpected readlink during native runfiles serialization");
    }

    @Override
    public byte[] getxattr(PathFragment path, String name, boolean followSymlinks) {
      throw new AssertionError("Unexpected metadata read during native runfiles serialization");
    }
  }
}
