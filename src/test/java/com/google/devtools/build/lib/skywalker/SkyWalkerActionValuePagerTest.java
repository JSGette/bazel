// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.ArchivedTreeArtifact;
import com.google.devtools.build.lib.actions.Artifact.ConstantMetadataArtifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.Artifact.TreeFileArtifact;
import com.google.devtools.build.lib.actions.Artifact.UnresolvedSymlinkArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.FileStateType;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ActionTemplateExpansionValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.skyframe.WorkspaceStatusValue;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphRecord;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.QueryableGraph;
import com.google.devtools.build.skyframe.RetainedGraphInventory;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Actual native values/codecs and SQLite; these are focused tests, not a graph-eviction benchmark.
 */
@RunWith(JUnit4.class)
public final class SkyWalkerActionValuePagerTest {
  private static final int PAGE_LIMIT = 8192;
  private static final long BUFFER_LIMIT = 3L * PAGE_LIMIT + 16384;
  private static final ActionLookupData KEY =
      ActionLookupData.create(
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonicalUnchecked("//page:target"))
              .build(),
          0);
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final Scratch scratch = new Scratch();
  private final ManualExecutor executor = new ManualExecutor();
  private final UUID graphDatabaseId = UUID.randomUUID();
  private ArtifactRoot outputRoot;
  private Path database;
  private SqliteCompletionStore store;
  private SkyWalkerActionValuePager pager;

  @Before
  public void setUp() throws Exception {
    outputRoot = ArtifactRoot.asDerivedRoot(scratch.resolve("/execroot"), RootType.OUTPUT, "out");
    database = temporary.getRoot().toPath().resolve("pages.db");
    store = SqliteCompletionStore.open(database, 256 * 1024, 128);
    pager =
        new SkyWalkerActionValuePager(
            store, scratch.getFileSystem(), executor, "test-command", PAGE_LIMIT, BUFFER_LIMIT);
    pager.bindGraphDatabase(graphDatabaseId);
  }

  @After
  public void tearDown() throws Exception {
    pager.close();
    executor.runAll();
    store.close();
  }

  @Test
  public void graphNamespaceIsDurableBeforeOwnerPublicationAndBindingDoesNotPerformIo()
      throws Exception {
    var handle = published(value(KEY, 1));
    assertThat(store.lookupGraphNamespace(graphDatabaseId)).isEmpty();
    var retaining = pager.retainForGraph(handle, pager.graphOwner(71, 1));
    assertThat(retaining.isDone()).isFalse();
    assertThat(store.lookupGraphNamespace(graphDatabaseId)).isEmpty();
    executor.runAll();
    GraphRecord descriptor = retaining.get(1, TimeUnit.SECONDS);
    var namespace = store.lookupGraphNamespace(graphDatabaseId).orElseThrow();
    assertThat(namespace).isEqualTo(new GraphNamespace(pager.runtimeEpoch(), graphDatabaseId));
    assertThat(store.graphOwnerPage(namespace, java.util.Optional.empty(), 32, 65536).records())
        .containsExactly(descriptor);
  }

  @Test
  public void unboundGraphRetainFailsAndNewRuntimeCannotReplacePersistedNamespace()
      throws Exception {
    GraphRecord installed = retain(published(value(KEY, 1)), 72, 1);
    var namespace = store.lookupGraphNamespace(graphDatabaseId).orElseThrow();
    pager.close();
    executor.runAll();
    pager =
        new SkyWalkerActionValuePager(
            store, scratch.getFileSystem(), executor, "new-runtime", PAGE_LIMIT, BUFFER_LIMIT);
    var handle = published(value(KEY, 1));
    var unbound = pager.retainForGraph(handle, pager.graphOwner(72, 2));
    assertThat(assertThrows(ExecutionException.class, () -> unbound.get(1, TimeUnit.SECONDS)))
        .hasCauseThat()
        .hasMessageThat()
        .contains("explicit database binding");
    pager.bindGraphDatabase(graphDatabaseId);
    var conflicting = pager.retainForGraph(handle, pager.graphOwner(72, 2));
    executor.runAll();
    assertThat(assertThrows(ExecutionException.class, () -> conflicting.get(1, TimeUnit.SECONDS)))
        .hasCauseThat()
        .hasMessageThat()
        .contains("namespace");
    assertThat(store.lookupGraphNamespace(graphDatabaseId)).hasValue(namespace);
    assertThat(store.graphOwnerPage(namespace, java.util.Optional.empty(), 32, 65536).records())
        .containsExactly(installed);
    try (var retained = store.lookupGraphOwner(installed)) {
      assertThat(retained.candidate()).isEqualTo(installed.candidate());
    }
  }

  @Test
  public void nativeCodecPreservesSingleAndMultipleLocalFilesWithoutArtifactAliases()
      throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    for (int outputs : new int[] {1, 2}) {
      var original = value(KEY, outputs);
      byte[] bytes = codec.encode(KEY, original, PAGE_LIMIT);
      var decoded = codec.decode(KEY, bytes);
      var second = codec.decode(KEY, bytes);
      assertThat(decoded).isEqualTo(original);
      assertThat(decoded.hashCode()).isEqualTo(original.hashCode());
      assertThat(decoded).isNotSameInstanceAs(original);
      for (var entry : original.getAllFileValues().entrySet()) {
        assertThat(decoded.getExistingFileArtifactValue(entry.getKey()))
            .isEqualTo(entry.getValue());
        assertThat(decoded.getExistingFileArtifactValue(entry.getKey()).getContentsProxy())
            .isEqualTo(entry.getValue().getContentsProxy());
        Artifact decodedArtifact =
            decoded.getAllFileValues().keySet().stream()
                .filter(entry.getKey()::equals)
                .findFirst()
                .orElseThrow();
        assertThat(decodedArtifact).isNotSameInstanceAs(entry.getKey());
        assertThat(
                second.getAllFileValues().keySet().stream()
                    .filter(entry.getKey()::equals)
                    .findFirst()
                    .orElseThrow())
            .isNotSameInstanceAs(decodedArtifact);
      }
    }
  }

  @Test
  public void constantMetadataArtifactRetainsSubtypeAndUnshareableOwnerThroughPaging()
      throws Exception {
    // Match WorkspaceStatusFunction, including its singleton BUILD_INFO owner and action index.
    var key = ActionLookupData.createUnshareable(WorkspaceStatusValue.BUILD_INFO_KEY, 0);
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    assertThat(codec.encodeKey(key, PAGE_LIMIT)).isNotEmpty();
    var volatileStatus =
        ConstantMetadataArtifact.create(
            outputRoot,
            outputRoot.getExecPath().getRelative("volatile-status.txt"),
            key.getActionLookupKey());
    volatileStatus.setGeneratingActionKey(key);
    var original =
        ActionExecutionValue.create(
            ImmutableMap.of(
                output(key, "stable-status.txt"), metadata(1), volatileStatus, metadata(2)),
            ImmutableMap.of(),
            null,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    var handle = pager.register(key, original);
    assertThat(handle).isNotNull();
    handle.graphPublished(key, IntVersion.of(1));
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    assertThat(handle.tryEvict()).isTrue();
    var ready = handle.requestResident();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      var restored = lease.value();
      assertThat(restored).isEqualTo(original);
      var artifact =
          (DerivedArtifact)
              restored.getAllFileValues().keySet().stream()
                  .filter(volatileStatus::equals)
                  .findFirst()
                  .orElseThrow();
      assertThat(artifact.getClass()).isEqualTo(ConstantMetadataArtifact.class);
      assertThat(artifact).isNotSameInstanceAs(volatileStatus);
      assertThat(artifact.isConstantMetadata()).isTrue();
      assertThat(artifact.valueIsShareable()).isFalse();
      assertThat(artifact.getGeneratingActionKey()).isSameInstanceAs(key);
      assertThat(artifact.getGeneratingActionKey().valueIsShareable()).isFalse();
      assertThat(restored.getExistingFileArtifactValue(artifact)).isEqualTo(metadata(2));
    }
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(0);
    assertThat(pager.snapshot().deserializations()).isEqualTo(1);
  }

  @Test
  public void resolvedLocalFilesRetainAbsolutePathsAndNativeMetadataWithoutFilesystemReads()
      throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    var data = ImmutableMap.<Artifact, FileArtifactValue>builder();
    for (int i = 0; i < 2; i++) {
      var resolved = PathFragment.create(i == 0 ? "/outside-execroot/sdk/go" : "/source/MANIFEST");
      assertThat(scratch.getFileSystem().getPath(resolved).exists()).isFalse();
      var regular =
          i == 0 ? metadata(i) : FileArtifactValue.createForNormalFile(new byte[] {7, 8}, null, 19);
      var wrapped = FileArtifactValue.createFromExistingWithResolvedPath(regular, resolved);
      // The native constructor normalizes another wrapper with the same path to its delegate.
      data.put(
          output(KEY, "resolved" + i),
          FileArtifactValue.createFromExistingWithResolvedPath(wrapped, resolved));
    }
    var original = fileValue(data.buildOrThrow());
    assertThat(codec.unsupportedReason(KEY, original)).isNull();
    byte[] encoded = codec.encode(KEY, original, PAGE_LIMIT);
    for (var restored : List.of(codec.decode(KEY, encoded), codec.decode(KEY, encoded))) {
      assertThat(restored).isEqualTo(original);
      assertThat(restored.hashCode()).isEqualTo(original.hashCode());
      for (var entry : original.getAllFileValues().entrySet()) {
        var metadata = restored.getExistingFileArtifactValue(entry.getKey());
        assertThat(metadata).isNotSameInstanceAs(entry.getValue());
        assertThat(metadata.getClass()).isEqualTo(entry.getValue().getClass());
        assertThat(metadata.getResolvedPath()).isEqualTo(entry.getValue().getResolvedPath());
        assertThat(metadata.getContentsProxy()).isEqualTo(entry.getValue().getContentsProxy());
        assertThat(metadata.getDigest()).isEqualTo(entry.getValue().getDigest());
        assertThat(metadata.getSize()).isEqualTo(entry.getValue().getSize());
        assertThat(metadata.couldBeModifiedSince(entry.getValue())).isFalse();
        assertThat(metadata.isRemote()).isFalse();
        assertThat(metadata.isInline()).isFalse();
      }
    }
    var handle = published(original);
    assertThat(handle.tryEvict()).isTrue();
    var ready = handle.requestResident();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isEqualTo(original);
    }
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(0);
  }

  @Test
  public void resolvedUnknownRemoteInlineAndDirectoryDelegatesStayOutsidePager() throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    var resolved = PathFragment.create("/unsupported/resolved");
    var ordinary = metadata(1);
    var dishonest = new RegularLookingMetadata(ordinary);
    var dishonestWrapper =
        FileArtifactValue.createFromExistingWithResolvedPath(dishonest, resolved);
    var regularWrapper = FileArtifactValue.createFromExistingWithResolvedPath(ordinary, resolved);
    assertThat(dishonestWrapper.equals(regularWrapper)).isTrue();
    assertThat(regularWrapper.equals(dishonestWrapper)).isFalse();
    for (var delegate :
        List.of(
            dishonest,
            FileArtifactValue.createForRemoteFile(ordinary.getDigest(), ordinary.getSize(), 2),
            FileArtifactValue.createForRemoteFileWithMaterializationData(
                ordinary.getDigest(), ordinary.getSize(), 2, null, true),
            FileArtifactValue.createForInlineFile(
                new byte[] {1, 2, 3},
                scratch.getFileSystem().getDigestFunction().getHashFunction()),
            FileArtifactValue.createForDirectoryWithHash(new byte[] {1}),
            FileArtifactValue.createForDirectoryWithMtime(123))) {
      var value =
          fileValue(
              ImmutableMap.of(
                  output(KEY, "unsupported"),
                  FileArtifactValue.createFromExistingWithResolvedPath(delegate, resolved)));
      assertThat(codec.unsupportedReason(KEY, value))
          .isEqualTo("nonlocal or nonregular output metadata");
      assertThat(pager.register(KEY, value)).isNull();
      assertThrows(IOException.class, () -> codec.encode(KEY, value, PAGE_LIMIT));
    }
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(6);
    assertThat(executor.size()).isEqualTo(0);
  }

  @Test
  public void resolvedPayloadRejectsMalformedAndTruncatedNativeRecords() throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    var original =
        fileValue(
            ImmutableMap.of(
                output(KEY, "resolved"),
                FileArtifactValue.createFromExistingWithResolvedPath(
                    metadata(1), PathFragment.create("/external/target"))));
    byte[] bytes = codec.encode(KEY, original, PAGE_LIMIT);
    assertThrows(IOException.class, () -> codec.decode(KEY, new byte[0]));
    assertThrows(
        IOException.class, () -> codec.decode(KEY, Arrays.copyOf(bytes, bytes.length - 1)));
    assertThrows(
        IOException.class, () -> codec.decode(KEY, Arrays.copyOf(bytes, bytes.length + 1)));
    // Native ResolvedSymlinkArtifactValueCodec writes the path followed by its one-byte root
    // index. AbsoluteRoot must reject a relative path, and the sole registered root is index 0.
    String encodedText = new String(bytes, StandardCharsets.ISO_8859_1);
    int pathOffset = encodedText.indexOf("/external/target");
    assertThat(pathOffset).isAtLeast(0);
    assertThat(encodedText.lastIndexOf("/external/target")).isEqualTo(pathOffset);
    byte[] relativePath = bytes.clone();
    relativePath[pathOffset] = 'x';
    assertThrows(IOException.class, () -> codec.decode(KEY, relativePath));
    int rootIndexOffset = pathOffset + "/external/target".length();
    assertThat(bytes[rootIndexOffset]).isEqualTo((byte) 0);
    byte[] missingRoot = bytes.clone();
    missingRoot[rootIndexOffset] = 1;
    assertThrows(IOException.class, () -> codec.decode(KEY, missingRoot));
    assertThat(codec.decode(KEY, bytes)).isEqualTo(original);
    assertThrows(IOException.class, () -> codec.encode(KEY, original, bytes.length - 1));
  }

  private static ActionExecutionValue fileValue(ImmutableMap<Artifact, FileArtifactValue> data) {
    return ActionExecutionValue.create(
        data, ImmutableMap.of(), null, NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  @Test
  public void unresolvedSymlinkPreservesNativeTextDigestClassAndOwnerWithoutFilesystemReads()
      throws Exception {
    var fs = new GuardedFileSystem();
    var root = ArtifactRoot.asDerivedRoot(fs.getPath("/execroot"), RootType.OUTPUT, "out");
    var data = ImmutableMap.<Artifact, FileArtifactValue>builder();
    for (String target :
        List.of("../dangling-target", "/missing/absolute", "../latin-\u00e9-\u03bb")) {
      var artifact = unresolvedOutput(root, KEY, "link" + data.buildOrThrow().size());
      data.put(artifact, unresolvedMetadata(artifact, target));
    }
    var original = fileValue(data.buildOrThrow());
    fs.forbidIo = true;
    var codec = new ActionExecutionValuePageCodec(fs);
    byte[] bytes = codec.encode(KEY, original, PAGE_LIMIT);
    for (var restored : List.of(codec.decode(KEY, bytes), codec.decode(KEY, bytes))) {
      assertThat(restored).isEqualTo(original);
      assertThat(restored.hashCode()).isEqualTo(original.hashCode());
      for (var entry : restored.getAllFileValues().entrySet()) {
        var artifact = (DerivedArtifact) entry.getKey();
        var metadata = entry.getValue();
        var old = original.getExistingFileArtifactValue(artifact);
        assertThat(artifact.getClass()).isEqualTo(UnresolvedSymlinkArtifact.class);
        assertThat(artifact.getGeneratingActionKey()).isSameInstanceAs(KEY);
        assertThat(artifact.getPath().getFileSystem()).isSameInstanceAs(fs);
        assertThat(metadata.getClass()).isEqualTo(old.getClass());
        assertThat(metadata).isNotSameInstanceAs(old);
        assertThat(metadata.getUnresolvedSymlinkTarget())
            .isEqualTo(old.getUnresolvedSymlinkTarget());
        assertThat(metadata.getDigest()).isEqualTo(old.getDigest());
        assertThat(metadata.getType()).isEqualTo(FileStateType.SYMLINK);
        assertThat(metadata.getSize()).isEqualTo(0);
      }
    }
  }

  @Test
  public void unresolvedSymlinkPagesAndRestoresAfterNativeLinkIsDeleted() throws Exception {
    var artifact = unresolvedOutput(outputRoot, KEY, "paged-link");
    var metadata = unresolvedMetadata(artifact, "../nonexistent-target");
    var original = fileValue(ImmutableMap.of(artifact, metadata));
    var handle = published(original);
    assertThat(artifact.getPath().delete()).isTrue();
    assertThat(handle.tryEvict()).isTrue();
    var ready = handle.requestResident();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      var restored = lease.value();
      assertThat(restored).isEqualTo(original);
      assertThat(restored.getExistingFileArtifactValue(artifact).getUnresolvedSymlinkTarget())
          .isEqualTo("../nonexistent-target");
    }
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(0);
    assertThat(pager.snapshot().deserializations()).isEqualTo(1);
  }

  @Test
  public void unresolvedSymlinkRequiresExactArtifactMetadataPairAndNativeOwnerFilesystem()
      throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    var artifact = unresolvedOutput(outputRoot, KEY, "pair");
    var metadata = unresolvedMetadata(artifact, "../pair-target");
    for (var wrong :
        List.of(
            metadata(1),
            new RegularLookingMetadata(metadata(1)),
            FileArtifactValue.createFromExistingWithResolvedPath(
                metadata(1), PathFragment.create("/resolved")))) {
      var value = fileValue(ImmutableMap.of(artifact, wrong));
      assertThat(codec.unsupportedReason(KEY, value))
          .isEqualTo("invalid unresolved symlink metadata");
      assertThrows(IOException.class, () -> codec.encode(KEY, value, PAGE_LIMIT));
    }
    var ordinary = fileValue(ImmutableMap.of(output(KEY, "ordinary"), metadata));
    assertThat(codec.unsupportedReason(KEY, ordinary))
        .isEqualTo("nonlocal or nonregular output metadata");
    assertThrows(IOException.class, () -> codec.encode(KEY, ordinary, PAGE_LIMIT));
    var wrongOwner =
        fileValue(
            ImmutableMap.of(unresolvedOutput(outputRoot, otherKey(), "wrong-owner"), metadata));
    assertThat(codec.unsupportedReason(KEY, wrongOwner))
        .isEqualTo("output belongs to another action key");
    var otherFs = new GuardedFileSystem();
    var otherRoot =
        ArtifactRoot.asDerivedRoot(otherFs.getPath("/execroot"), RootType.OUTPUT, "out");
    var wrongFs =
        fileValue(ImmutableMap.of(unresolvedOutput(otherRoot, KEY, "wrong-fs"), metadata));
    assertThat(codec.unsupportedReason(KEY, wrongFs))
        .isEqualTo("output belongs to another filesystem");
    for (var unsupported : List.of(wrongOwner, wrongFs)) {
      assertThrows(IOException.class, () -> codec.encode(KEY, unsupported, PAGE_LIMIT));
      assertThat(pager.register(KEY, unsupported)).isNull();
    }
  }

  @Test
  public void unresolvedSymlinkRejectsAlteredTextDigestTruncationAndOversizedRecords()
      throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    var artifact = unresolvedOutput(outputRoot, KEY, "malformed-link");
    String target = "../uniquely-encoded-symlink-target";
    var metadata = unresolvedMetadata(artifact, target);
    var original = fileValue(ImmutableMap.of(artifact, metadata));
    byte[] bytes = codec.encode(KEY, original, PAGE_LIMIT);
    assertThrows(IOException.class, () -> codec.decode(KEY, new byte[0]));
    assertThrows(
        IOException.class, () -> codec.decode(KEY, Arrays.copyOf(bytes, bytes.length - 1)));
    assertThrows(
        IOException.class, () -> codec.decode(KEY, Arrays.copyOf(bytes, bytes.length + 1)));
    assertThrows(IOException.class, () -> codec.encode(KEY, original, bytes.length - 1));
    String encoded = new String(bytes, StandardCharsets.ISO_8859_1);
    int targetOffset = encoded.indexOf(target);
    assertThat(targetOffset).isAtLeast(0);
    assertThat(encoded.lastIndexOf(target)).isEqualTo(targetOffset);
    byte[] changedText = bytes.clone();
    changedText[targetOffset] = 'x';
    assertThrows(IOException.class, () -> codec.decode(KEY, changedText));
    String rawDigest = new String(metadata.getDigest(), StandardCharsets.ISO_8859_1);
    int digestOffset = encoded.indexOf(rawDigest);
    assertThat(digestOffset).isAtLeast(0);
    assertThat(encoded.lastIndexOf(rawDigest)).isEqualTo(digestOffset);
    byte[] changedDigest = bytes.clone();
    changedDigest[digestOffset] ^= 1;
    assertThrows(IOException.class, () -> codec.decode(KEY, changedDigest));
    assertThat(codec.decode(KEY, bytes)).isEqualTo(original);
    var large = unresolvedOutput(outputRoot, KEY, "large-target");
    var oversized = fileValue(ImmutableMap.of(large, unresolvedMetadata(large, "x".repeat(4097))));
    assertThat(codec.unsupportedReason(KEY, oversized))
        .isEqualTo("invalid unresolved symlink metadata");
    assertThrows(IOException.class, () -> codec.encode(KEY, oversized, 1 << 20));
  }

  private static UnresolvedSymlinkArtifact unresolvedOutput(
      ArtifactRoot root, ActionLookupData key, String name) {
    var output =
        UnresolvedSymlinkArtifact.create(
            root, root.getExecPath().getRelative(name), key.getActionLookupKey());
    output.setGeneratingActionKey(key);
    return output;
  }

  private static FileArtifactValue unresolvedMetadata(Artifact artifact, String target)
      throws IOException {
    artifact.getPath().getParentDirectory().createDirectoryAndParents();
    artifact.getPath().createSymbolicLink(PathFragment.create(target));
    return FileArtifactValue.createForUnresolvedSymlink(artifact);
  }

  private static final class GuardedFileSystem extends InMemoryFileSystem {
    boolean forbidIo;

    GuardedFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public FileStatus stat(PathFragment path, boolean followSymlinks) throws IOException {
      if (forbidIo) {
        throw new AssertionError("Unexpected stat during unresolved-symlink restoration");
      }
      return super.stat(path, followSymlinks);
    }

    @Override
    public InputStream getInputStream(PathFragment path) throws IOException {
      if (forbidIo) {
        throw new AssertionError("Unexpected read during unresolved-symlink restoration");
      }
      return super.getInputStream(path);
    }

    @Override
    public PathFragment readSymbolicLink(PathFragment path) throws IOException {
      if (forbidIo) {
        throw new AssertionError("Unexpected readlink during unresolved-symlink restoration");
      }
      return super.readSymbolicLink(path);
    }
  }

  /** Same public scalars as regular metadata, but an unrecognized class with dishonest equality. */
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
      throw new AssertionError("No filesystem metadata lookup is allowed");
    }

    @Override
    public boolean wasModifiedSinceDigest(com.google.devtools.build.lib.vfs.Path path) {
      throw new AssertionError("No filesystem access is allowed");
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

  @Test(timeout = 60000)
  public void graphDescriptorRestoresOrdinaryAndTreeValuesAfterOriginalClosureIsCollected()
      throws Exception {
    for (boolean tree : List.of(false, true)) {
      CollectedGraphPage page = retainAndForget(tree);
      for (WeakReference<?> original : page.original()) {
        GcFinalization.awaitClear(original);
      }
      GcFinalization.awaitDone(() -> store.pinCountForTesting() == 0);
      executor.runAll();
      assertThat(store.remove(page.descriptor().candidate().key())).isFalse();
      assertThat(store.collectGarbage()).isEqualTo(0);
      var restoring = pager.restoreFromGraph(KEY, page.descriptor().owner(), page.descriptor());
      assertThat(restoring.isDone()).isFalse();
      executor.runAll();
      var handle = restoring.get(1, TimeUnit.SECONDS);
      assertThat(handle.isResident()).isFalse();
      var loading = handle.requestResident();
      executor.runAll();
      loading.get(1, TimeUnit.SECONDS);
      try (var lease = handle.acquireResident()) {
        if (tree) {
          assertThat(lease.value().getAllTreeArtifactValues()).hasSize(1);
          var entry = lease.value().getAllTreeArtifactValues().entrySet().iterator().next();
          assertThat(((DerivedArtifact) entry.getKey()).getGeneratingActionKey()).isEqualTo(KEY);
          assertThat(entry.getValue().getChildValues()).hasSize(1);
          assertThat(entry.getValue().getChildValues().keySet().iterator().next().getParent())
              .isSameInstanceAs(entry.getKey());
        } else {
          assertThat(lease.value()).isEqualTo(value(KEY, 2));
        }
      }
      handle.close();
      var release = pager.releaseFromGraph(page.descriptor());
      executor.runAll();
      assertThat(release.get(1, TimeUnit.SECONDS)).isTrue();
      assertThat(store.lookup(page.descriptor().candidate().key())).isEmpty();
      store.collectGarbage();
    }
  }

  @Test
  public void graphRestoreRejectsWrongKeyEpochGenerationCodecAndDigests() throws Exception {
    var handle = published(value(KEY, 1));
    GraphRecord descriptor = retain(handle, 31, 2);
    var wrongOwner = new GraphOwner(UUID.randomUUID(), 31, 2);
    assertRestoreFails(otherKey(), descriptor.owner(), descriptor);
    assertRestoreFails(
        ActionLookupData.createUnshareable(KEY.getActionLookupKey(), 0),
        descriptor.owner(),
        descriptor);
    assertRestoreFails(KEY, wrongOwner, descriptor);
    assertRestoreFails(KEY, pager.graphOwner(31, 3), descriptor);
    assertRestoreFails(
        KEY,
        descriptor.owner(),
        new GraphRecord(
            descriptor.owner(),
            new Candidate(
                new CandidateKey(
                    descriptor.candidate().key().semanticKey(),
                    descriptor.candidate().key().snapshot(),
                    "wrong-codec"),
                descriptor.candidate().value(),
                descriptor.candidate().certificate()),
            descriptor.nativeKey(),
            descriptor.encodedBytes()));
    assertRestoreFails(
        KEY,
        descriptor.owner(),
        new GraphRecord(
            descriptor.owner(),
            new Candidate(
                descriptor.candidate().key(),
                new Digest("ff".repeat(32)),
                descriptor.candidate().certificate()),
            descriptor.nativeKey(),
            descriptor.encodedBytes()));
    assertRestoreFails(
        KEY,
        descriptor.owner(),
        new GraphRecord(
            descriptor.owner(),
            descriptor.candidate(),
            new Digest("ee".repeat(32)),
            descriptor.encodedBytes()));
    assertThat(store.pinCountForTesting()).isEqualTo(1);
  }

  @Test
  public void configuredActionBindingPreservesConfigurationPlatformAndTransitionWithoutCache()
      throws Exception {
    var configuration = BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of()));
    var owner =
        ConfiguredTargetKey.builder()
            .setLabel(KEY.getActionLookupKey().getLabel())
            .setConfigurationKey(configuration)
            .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:one"))
            .setShouldApplyRuleTransition(false)
            .build();
    var key = ActionLookupData.create(owner, 3);
    var handle = pager.register(key, value(key, 1));
    handle.graphPublished(key, IntVersion.of(1));
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    GraphRecord descriptor = retain(handle, 33, 1);
    assertRestoreFails(
        ActionLookupData.create(
            owner.toBuilder()
                .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:two"))
                .build(),
            3),
        descriptor.owner(),
        descriptor);
    assertRestoreFails(
        ActionLookupData.create(owner.toBuilder().setShouldApplyRuleTransition(true).build(), 3),
        descriptor.owner(),
        descriptor);
    var otherConfiguration =
        BuildConfigurationKey.create(
            BuildOptions.of(
                ImmutableMap.of(Label.parseCanonicalUnchecked("//flags:mode"), "changed")));
    assertRestoreFails(
        ActionLookupData.create(
            owner.toBuilder().setConfigurationKey(otherConfiguration).build(), 3),
        descriptor.owner(),
        descriptor);
    var restoring = pager.restoreFromGraph(key, descriptor.owner(), descriptor);
    executor.runAll();
    var restored = restoring.get(1, TimeUnit.SECONDS);
    var ready = restored.requestResident();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    try (var lease = restored.acquireResident()) {
      assertThat(lease.value()).isEqualTo(value(key, 1));
    }
    restored.close();
  }

  @Test
  public void delayedOldCleanupCannotDeleteReplacementAndReaderPinsSurviveGraphRelease()
      throws Exception {
    var old = published(value(KEY, 1));
    GraphRecord oldDescriptor = retain(old, 40, 1);
    var reader = old.acquireResident();
    var replacement = published(value(KEY, 2));
    GraphRecord replacementDescriptor = retain(replacement, 40, 2);
    assertThat(pager.detachRegistration(KEY, old.generation())).isFalse();
    assertThat(pager.find(KEY)).isSameInstanceAs(replacement);
    old.close();
    var release = pager.releaseFromGraph(oldDescriptor);
    executor.runAll();
    assertThat(release.get(1, TimeUnit.SECONDS)).isTrue();
    assertThat(reader.value().getAllFileValues()).hasSize(1);
    assertThat(store.remove(oldDescriptor.candidate().key())).isFalse();
    try (var ignored = store.lookupGraphOwner(replacementDescriptor)) {
      assertThat(store.pinCountForTesting()).isEqualTo(3);
    }
    reader.close();
    executor.runAll();
    assertThat(store.lookup(oldDescriptor.candidate().key())).isEmpty();
    assertThat(pager.find(KEY)).isSameInstanceAs(replacement);
    var delayed = pager.releaseFromGraph(oldDescriptor);
    executor.runAll();
    assertThat(delayed.get(1, TimeUnit.SECONDS)).isFalse();
    try (var lease = replacement.acquireResident()) {
      assertThat(lease.value().getAllFileValues()).hasSize(2);
    }
    assertThat(store.remove(replacementDescriptor.candidate().key())).isFalse();
  }

  @Test
  public void graphRetirementRetriesCandidateRemovalAfterOwnerDeletion() throws Exception {
    for (boolean discard : List.of(false, true)) {
      var handle = published(value(KEY, 1));
      GraphRecord descriptor = retain(handle, discard ? 61 : 60, 1);
      handle.close();
      executor.runAll();
      store.setExactRemovalHookForTesting(
          unused -> {
            throw new IllegalStateException("injected candidate retirement failure");
          });
      var failed =
          discard
              ? pager.discardForGraph(handle, descriptor.owner())
              : pager.releaseFromGraph(descriptor);
      executor.runAll();
      assertThrows(ExecutionException.class, () -> failed.get(1, TimeUnit.SECONDS));
      assertThrows(IOException.class, () -> store.lookupGraphOwner(descriptor));
      try (var retained = store.lookup(descriptor.candidate().key()).orElseThrow()) {
        assertThat(retained.candidate()).isEqualTo(descriptor.candidate());
      }
      store.setExactRemovalHookForTesting(unused -> {});
      var retry =
          discard
              ? pager.discardForGraph(handle, descriptor.owner())
              : pager.releaseFromGraph(descriptor);
      executor.runAll();
      retry.get(1, TimeUnit.SECONDS);
      assertThat(store.lookup(descriptor.candidate().key())).isEmpty();
    }
  }

  @Test
  public void failedGraphPublicationCannotAuthorizeDescriptorAndCanRetryExactIdentity()
      throws Exception {
    for (var point : SqliteCompletionStore.GraphOwnerCommitPoint.values()) {
      var handle = published(value(KEY, 1));
      GraphOwner owner = pager.graphOwner(50 + point.ordinal(), 1);
      store.setGraphOwnerCommitHookForTesting(
          reached -> {
            if (reached == point) {
              throw new IllegalStateException("injected graph publication failure");
            }
          });
      var failed = pager.retainForGraph(handle, owner);
      executor.runAll();
      assertThrows(ExecutionException.class, () -> failed.get(1, TimeUnit.SECONDS));
      store.setGraphOwnerCommitHookForTesting(unused -> {});
      var retry = pager.retainForGraph(handle, owner);
      executor.runAll();
      GraphRecord descriptor = retry.get(1, TimeUnit.SECONDS);
      try (var ignored = store.lookupGraphOwner(descriptor)) {
        assertThat(store.remove(descriptor.candidate().key())).isFalse();
      }
      handle.close();
      var release = pager.releaseFromGraph(descriptor);
      executor.runAll();
      assertThat(release.get(1, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test(timeout = 60000)
  public void oneThousandGraphPagesKeepOnlyTwoLiveHandlesAndPins() throws Exception {
    var owners = new ArrayList<GraphRecord>();
    for (int first = 0; first < 1024; first += 2) {
      var window = new ArrayList<SkyWalkerActionValuePager.Handle>();
      for (int index = first; index < first + 2; index++) {
        var key = ActionLookupData.create(KEY.getActionLookupKey(), index);
        var handle = pager.register(key, value(key, 1));
        handle.graphPublished(key, IntVersion.of(1));
        window.add(handle);
      }
      executor.runAll();
      for (var handle : window) {
        owners.add(retain(handle, handle.key().getActionIndex(), 1));
      }
      assertThat(pager.snapshot().registeredHandles()).isAtMost(2);
      assertThat(store.pinCountForTesting()).isEqualTo(2);
      for (var handle : window) {
        assertThat(pager.detachRegistration(handle.key(), handle.generation())).isTrue();
        handle.close();
      }
      executor.runAll();
      assertThat(pager.snapshot().registeredHandles()).isEqualTo(0);
      assertThat(store.pinCountForTesting()).isEqualTo(0);
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var statement = db.createStatement();
        var count = statement.executeQuery("SELECT count(*) FROM graph_owners")) {
      assertThat(count.next()).isTrue();
      assertThat(count.getInt(1)).isEqualTo(1024);
    }
    // The test owns all descriptors to audit persistence; the pager keeps no corresponding map.
    for (GraphRecord owner : owners) {
      var release = pager.releaseFromGraph(owner);
      executor.runAll();
      assertThat(release.get(1, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(pager.snapshot().peakBufferBytes()).isAtMost(BUFFER_LIMIT);
  }

  @Test
  public void graphOperationsAreDeferredAndTheirWaitingAdmissionIsBounded() throws Exception {
    var handle = pager.register(KEY, value(KEY, 1));
    var operations =
        new ArrayList<com.google.common.util.concurrent.ListenableFuture<GraphRecord>>();
    for (int i = 0; i < 32; i++) {
      operations.add(pager.retainForGraph(handle, pager.graphOwner(100 + i, 1)));
    }
    for (var pending : operations) {
      assertThat(pending.isDone()).isFalse();
    }
    assertThat(executor.size()).isEqualTo(1);
    var rejected = pager.retainForGraph(handle, pager.graphOwner(999, 1));
    assertThrows(ExecutionException.class, () -> rejected.get(1, TimeUnit.SECONDS));
    executor.runAll();
    for (var accepted : operations) {
      assertThat(accepted.get(1, TimeUnit.SECONDS)).isNotNull();
    }
    assertThat(store.pinCountForTesting()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void graphOwnershipAndRestoreRunOnTheSuppliedIoWorker() throws Exception {
    pager.close();
    executor.runAll();
    ThreadPoolExecutor io = boundedExecutor();
    CountDownLatch releaseWorker = new CountDownLatch(1);
    try {
      pager =
          new SkyWalkerActionValuePager(
              store, scratch.getFileSystem(), io, "graph-worker", PAGE_LIMIT, BUFFER_LIMIT);
      pager.bindGraphDatabase(UUID.randomUUID());
      var handle = publishOnAsyncExecutor(0);
      var publicationThread = new AtomicReference<String>();
      store.setGraphOwnerCommitHookForTesting(
          point -> publicationThread.set(Thread.currentThread().getName()));
      blockWorker(io, releaseWorker);
      var owner = pager.graphOwner(80, 1);
      var retaining = pager.retainForGraph(handle, owner);
      assertThat(retaining.isDone()).isFalse();
      assertThat(publicationThread.get()).isNull();
      releaseWorker.countDown();
      GraphRecord descriptor = retaining.get(30, TimeUnit.SECONDS);
      assertThat(publicationThread.get()).isEqualTo("pager-test-io");
      handle.close();
      var restored = pager.restoreFromGraph(KEY, owner, descriptor).get(30, TimeUnit.SECONDS);
      restored.requestResident().get(30, TimeUnit.SECONDS);
      try (var lease = restored.acquireResident()) {
        assertThat(lease.value()).isEqualTo(value(KEY, 1));
      }
      restored.close();
      assertThat(pager.releaseFromGraph(descriptor).get(30, TimeUnit.SECONDS)).isTrue();
    } finally {
      releaseWorker.countDown();
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test(timeout = 60000)
  public void inFlightGraphRestoreCannotEscapePagerShutdownSnapshot() throws Exception {
    pager.close();
    executor.runAll();
    ThreadPoolExecutor io = boundedExecutor();
    try {
      pager =
          new SkyWalkerActionValuePager(
              store, scratch.getFileSystem(), io, "restore-close", PAGE_LIMIT, BUFFER_LIMIT);
      pager.bindGraphDatabase(UUID.randomUUID());
      var worker = new AtomicReference<Thread>();
      store.setGraphOwnerCommitHookForTesting(point -> worker.set(Thread.currentThread()));
      var handle = publishOnAsyncExecutor(0);
      GraphOwner owner = pager.graphOwner(90, 1);
      GraphRecord descriptor = pager.retainForGraph(handle, owner).get(30, TimeUnit.SECONDS);
      assertThat(pager.detachRegistration(KEY, handle.generation())).isTrue();
      handle.close();
      io.submit(() -> {}).get(30, TimeUnit.SECONDS);
      com.google.common.util.concurrent.ListenableFuture<SkyWalkerActionValuePager.Handle>
          restoring;
      synchronized (store) {
        restoring = pager.restoreFromGraph(KEY, owner, descriptor);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        // Stop the worker inside restore, after its initial service-state check and key encoding.
        while (worker.get().getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
          Thread.sleep(1);
        }
        assertThat(worker.get().getState()).isEqualTo(Thread.State.BLOCKED);
        pager.close();
      }
      assertThrows(ExecutionException.class, () -> restoring.get(30, TimeUnit.SECONDS));
      io.submit(() -> {}).get(30, TimeUnit.SECONDS);
      assertThat(store.pinCountForTesting()).isEqualTo(0);
      assertThat(pager.snapshot().registeredHandles()).isEqualTo(0);
      // Shutdown leaves the durable graph owner intact for explicit graph-store retirement.
      try (var retained = store.lookupGraphOwner(descriptor)) {
        assertThat(retained.candidate()).isEqualTo(descriptor.candidate());
      }
      assertThat(store.releaseGraphOwner(descriptor)).isTrue();
      assertThat(store.remove(descriptor.candidate().key())).isTrue();
    } finally {
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  private record CollectedGraphPage(GraphRecord descriptor, List<WeakReference<?>> original) {}

  private CollectedGraphPage retainAndForget(boolean tree) throws Exception {
    ActionExecutionValue original;
    if (tree) {
      var parent = treeOutput(KEY, "graph-tree");
      original =
          treeValue(
              parent,
              TreeArtifactValue.newBuilder(parent)
                  .putChild(TreeFileArtifact.createTreeOutput(parent, "child"), metadata(5))
                  .build());
    } else {
      original = value(KEY, 2);
    }
    var handle = published(original);
    GraphRecord descriptor = retain(handle, tree ? 2 : 1, 1);
    var refs = new ArrayList<WeakReference<?>>();
    refs.add(new WeakReference<>(handle));
    refs.add(new WeakReference<>(original));
    for (var artifact : original.getAllFileValues().keySet()) {
      refs.add(new WeakReference<>(artifact));
    }
    for (var entry : original.getAllTreeArtifactValues().entrySet()) {
      refs.add(new WeakReference<>(entry.getKey()));
      refs.add(new WeakReference<>(entry.getValue()));
    }
    assertThat(pager.detachRegistration(KEY, handle.generation())).isTrue();
    return new CollectedGraphPage(descriptor, refs);
  }

  private GraphRecord retain(SkyWalkerActionValuePager.Handle handle, long node, long generation)
      throws Exception {
    var future = pager.retainForGraph(handle, pager.graphOwner(node, generation));
    executor.runAll();
    return future.get(1, TimeUnit.SECONDS);
  }

  private void assertRestoreFails(ActionLookupData key, GraphOwner expected, GraphRecord descriptor)
      throws Exception {
    var future = pager.restoreFromGraph(key, expected, descriptor);
    executor.runAll();
    assertThrows(ExecutionException.class, () -> future.get(1, TimeUnit.SECONDS));
  }

  @Test
  public void nativeCodecPreservesEmptyMixedAndArchivedTreesWithExactParentAliases()
      throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    assertThat(codec.identity()).startsWith("action-execution-local-files-trees-v4:");
    for (boolean archive : new boolean[] {false, true}) {
      for (int children : new int[] {0, 2}) {
        var parent = treeOutput(KEY, "tree");
        var builder = TreeArtifactValue.newBuilder(parent);
        for (int i = children - 1; i >= 0; i--) {
          builder.putChild(
              TreeFileArtifact.createTreeOutput(parent, "nested/child" + i), metadata(i));
        }
        if (archive) {
          builder.setArchivedRepresentation(
              ArchivedTreeArtifact.createForTree(parent), metadata(7));
        }
        var original =
            ActionExecutionValue.create(
                ImmutableMap.of(output(KEY, "ordinary"), metadata(9)),
                ImmutableMap.of(parent, builder.build()),
                null,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER));
        var bytes = codec.encode(KEY, original, PAGE_LIMIT);
        var restored = codec.decode(KEY, bytes);
        assertTreeRoundTrip(original, restored);
        assertTreeRoundTrip(original, codec.decode(KEY, bytes));
      }
    }
  }

  @Test
  public void treeOnlyResultIsDurableEvictableAndHydratedWithoutOriginalArtifacts()
      throws Exception {
    var parent = treeOutput(KEY, "only-tree");
    var original =
        treeValue(
            parent,
            TreeArtifactValue.newBuilder(parent)
                .putChild(TreeFileArtifact.createTreeOutput(parent, "a"), metadata(1))
                .build());
    var handle = published(original);
    assertThat(handle.tryEvict()).isTrue();
    var ready = handle.requestResident();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      assertTreeRoundTrip(original, lease.value());
    }
    assertThat(handle.tryEvict()).isTrue();
    assertThat(pager.snapshot().deserializations()).isEqualTo(1);
  }

  @Test
  public void remoteDirectoryResolvedAndNondefaultArchiveTreesRemainUnsupported() throws Exception {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    var parent = treeOutput(KEY, "tree");
    var child = TreeFileArtifact.createTreeOutput(parent, "child");
    var cases = new ArrayList<TreeArtifactValue>();
    cases.add(
        TreeArtifactValue.newBuilder(parent)
            .putChild(child, FileArtifactValue.createForRemoteFile(new byte[] {1}, 3, 2))
            .build());
    cases.add(
        TreeArtifactValue.newBuilder(parent)
            .putChild(child, FileArtifactValue.createForDirectoryWithHash(new byte[] {1}))
            .build());
    cases.add(
        TreeArtifactValue.newBuilder(parent)
            .putChild(
                child,
                FileArtifactValue.createFromExistingWithResolvedPath(
                    metadata(1), PathFragment.create("/another/child")))
            .build());
    cases.add(
        TreeArtifactValue.newBuilder(parent)
            .putChild(child, metadata(1))
            .setResolvedPath(PathFragment.create("/another/tree"))
            .build());
    cases.add(
        TreeArtifactValue.newBuilder(parent)
            .putChild(child, metadata(1))
            .setArchivedRepresentation(
                ArchivedTreeArtifact.createForTree(parent),
                FileArtifactValue.createForRemoteFile(new byte[] {1}, 3, 2))
            .build());
    cases.add(
        TreeArtifactValue.newBuilder(parent)
            .putChild(child, metadata(1))
            .setArchivedRepresentation(
                ArchivedTreeArtifact.createForTree(parent),
                FileArtifactValue.createFromExistingWithResolvedPath(
                    metadata(1), PathFragment.create("/another/archive")))
            .build());
    cases.add(
        TreeArtifactValue.newBuilder(parent)
            .putChild(child, metadata(1))
            .setArchivedRepresentation(
                ArchivedTreeArtifact.createWithCustomDerivedTreeRoot(
                    parent, PathFragment.create("intermediate"), PathFragment.create("custom.zip")),
                metadata(2))
            .build());
    for (var tree : cases) {
      var value = treeValue(parent, tree);
      assertThat(codec.unsupportedReason(KEY, value)).isNotNull();
      assertThat(pager.register(KEY, value)).isNull();
      assertThrows(java.io.IOException.class, () -> codec.encode(KEY, value, PAGE_LIMIT));
    }
    assertThat(executor.size()).isEqualTo(0);
  }

  @Test
  public void subtreeAndEqualButNonidenticalChildParentAreRejected() {
    var parent = treeOutput(KEY, "tree");
    var subtree = TreeArtifact.createSubTreeArtifact(parent, PathFragment.create("sub"), KEY);
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    assertThat(codec.unsupportedReason(KEY, treeValue(subtree, TreeArtifactValue.empty())))
        .isEqualTo("nonordinary or subtree output");
    var equalParent = treeOutput(KEY, "tree");
    assertThat(equalParent).isEqualTo(parent);
    var original =
        treeValue(
            equalParent,
            TreeArtifactValue.newBuilder(parent)
                .putChild(TreeFileArtifact.createTreeOutput(parent, "child"), metadata(1))
                .build());
    assertThat(codec.unsupportedReason(KEY, original))
        .isEqualTo("tree child parent or generating action mismatch");
    assertThat(pager.register(KEY, original)).isNull();
  }

  @Test
  public void actionTemplateChildrenAndMismatchedTreeOwnersRemainUnsupported() {
    var codec = new ActionExecutionValuePageCodec(scratch.getFileSystem());
    var parent = treeOutput(KEY, "tree");
    var expansion = ActionTemplateExpansionValue.key(KEY.getActionLookupKey(), 1);
    var expandedKey = ActionLookupData.create(expansion, 0);
    var child = TreeFileArtifact.createTemplateExpansionOutput(parent, "child", expansion);
    child.setGeneratingActionKey(expandedKey);
    var original =
        treeValue(
            parent, TreeArtifactValue.newBuilder(parent).putChild(child, metadata(1)).build());
    assertThat(codec.unsupportedReason(KEY, original))
        .isEqualTo("tree child parent or generating action mismatch");
    assertThat(
            codec.unsupportedReason(
                expandedKey,
                treeValue(treeOutput(expandedKey, "template"), TreeArtifactValue.empty())))
        .isEqualTo("action-template tree outputs");
    assertThat(
            codec.unsupportedReason(
                KEY, treeValue(treeOutput(otherKey(), "other"), TreeArtifactValue.empty())))
        .isEqualTo("tree output belongs to another action key");
  }

  private static void assertTreeRoundTrip(
      ActionExecutionValue original, ActionExecutionValue restored) {
    assertThat(restored).isEqualTo(original);
    assertThat(restored.hashCode()).isEqualTo(original.hashCode());
    assertThat(restored).isNotSameInstanceAs(original);
    for (var entry : restored.getAllTreeArtifactValues().entrySet()) {
      var parent = (TreeArtifact) entry.getKey();
      var tree = entry.getValue();
      var oldParent =
          original.getAllTreeArtifactValues().keySet().stream()
              .filter(parent::equals)
              .findFirst()
              .orElseThrow();
      var oldTree = original.getAllTreeArtifactValues().get(oldParent);
      assertThat(parent).isNotSameInstanceAs(oldParent);
      assertThat(parent.getGeneratingActionKey()).isSameInstanceAs(KEY);
      assertThat(tree.getDigest()).isEqualTo(oldTree.getDigest());
      assertThat(tree.getTotalChildBytes()).isEqualTo(oldTree.getTotalChildBytes());
      assertThat(tree.isEntirelyRemote()).isFalse();
      assertThat(tree.getResolvedPath()).isEmpty();
      for (var child : tree.getChildValues().entrySet()) {
        // Equality is the native cross-value identity contract. Within this one restored payload,
        // memoization additionally preserves the shared parent object, without interning originals.
        assertThat(child.getKey().getParent()).isSameInstanceAs(parent);
        assertThat(child.getKey().getGeneratingActionKey()).isSameInstanceAs(KEY);
        assertThat(child.getKey().isChildOfDeclaredDirectory()).isTrue();
        var oldChild =
            oldTree.getChildren().stream().filter(child.getKey()::equals).findFirst().orElseThrow();
        assertThat(child.getKey()).isNotSameInstanceAs(oldChild);
        assertThat(child.getValue()).isEqualTo(oldTree.getChildValues().get(oldChild));
        assertThat(restored.getExistingFileArtifactValue(child.getKey()))
            .isEqualTo(child.getValue());
      }
      tree.getArchivedRepresentation()
          .ifPresent(
              archive -> {
                assertThat(archive.archivedTreeFileArtifact().getParent()).isSameInstanceAs(parent);
                assertThat(archive).isEqualTo(oldTree.getArchivedRepresentation().orElseThrow());
                assertThat(archive.archivedTreeFileArtifact())
                    .isNotSameInstanceAs(oldTree.getArchivedArtifact());
                assertThat(
                        restored.getExistingFileArtifactValue(archive.archivedTreeFileArtifact()))
                    .isEqualTo(archive.archivedFileValue());
              });
    }
  }

  private TreeArtifact treeOutput(ActionLookupData key, String relative) {
    var tree =
        TreeArtifact.create(
            outputRoot, outputRoot.getExecPath().getRelative(relative), key.getActionLookupKey());
    tree.setGeneratingActionKey(key);
    return tree;
  }

  private static ActionExecutionValue treeValue(TreeArtifact parent, TreeArtifactValue tree) {
    return ActionExecutionValue.create(
        ImmutableMap.of(),
        ImmutableMap.of(parent, tree),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  @Test
  public void evictionRequiresDurabilityGraphPublicationAndReleasedLeases() throws Exception {
    var original = value(KEY, 1);
    var handle = pager.register(KEY, original);
    assertThat(pager.register(KEY, original)).isSameInstanceAs(handle);
    assertThat(executor.size()).isEqualTo(1);
    assertThat(pager.snapshot().serializations()).isEqualTo(0);
    assertThat(handle.tryEvict()).isFalse();
    var lease = handle.acquireResident();
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    assertThat(handle.tryEvict()).isFalse();
    handle.graphPublished(KEY, IntVersion.of(1));
    assertThat(handle.tryEvict()).isFalse();
    lease.close();
    lease.close();
    assertThrows(IllegalStateException.class, lease::value);
    assertThat(handle.tryEvict()).isTrue();
    assertThat(handle.isResident()).isFalse();
    assertThat(pager.snapshot().encodedResidentBytes()).isEqualTo(0);
    assertThat(handle.acquireResident()).isNull();
  }

  @Test
  public void coldReadersCoalesceAndCancellationDoesNotCancelAnotherReader() throws Exception {
    var original = value(KEY, 2);
    var handle = published(original);
    assertThat(handle.tryEvict()).isTrue();
    var cancelled = handle.requestResident();
    var surviving = handle.requestResident();
    cancelled.cancel(true);
    assertThat(executor.size()).isEqualTo(1);
    executor.runAll();
    surviving.get(1, TimeUnit.SECONDS);
    assertThat(cancelled.isCancelled()).isTrue();
    assertThat(pager.snapshot().deserializations()).isEqualTo(1);
    try (var first = handle.acquireResident();
        var second = handle.acquireResident()) {
      assertThat(first.value()).isSameInstanceAs(second.value());
      assertThat(first.value()).isEqualTo(original);
      assertThat(first.value()).isNotSameInstanceAs(original);
    }
    assertThat(handle.tryEvict()).isTrue();
    assertThat(pager.snapshot().evictions()).isEqualTo(2);
  }

  @Test
  public void detachedCommandAndReplacementGenerationLeaveOldGraphHandleUsable() throws Exception {
    var original = value(KEY, 1);
    var old = published(original);
    pager.detachRegistrationIndex();
    assertThat(pager.find(KEY)).isNull();
    var replacement = pager.register(KEY, value(KEY, 2));
    assertThat(replacement).isNotSameInstanceAs(old);
    assertThat(replacement.generation()).isGreaterThan(old.generation());
    executor.runAll();
    assertThat(old.tryEvict()).isTrue();
    var ready = old.requestResident();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    try (var restored = old.acquireResident()) {
      assertThat(restored.value()).isEqualTo(original);
    }
    old.close();
    try (var stillLive = replacement.acquireResident()) {
      assertThat(stillLive.value().getAllFileValues()).hasSize(2);
    }
  }

  @Test
  public void unsupportedRemoteMetadataAndMismatchedOwnersStayOutsidePager() {
    var remote =
        ActionExecutionValue.create(
            ImmutableMap.of(
                output(KEY, "remote"), FileArtifactValue.createForRemoteFile(new byte[] {1}, 7, 2)),
            ImmutableMap.of(),
            null,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    assertThat(pager.register(KEY, remote)).isNull();
    assertThat(pager.register(otherKey(), value(KEY, 1))).isNull();
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(2);
    assertThat(pager.unsupportedReasons()).containsKey("nonlocal or nonregular output metadata");
    assertThat(pager.unsupportedReasons()).containsKey("output belongs to another action key");
    assertThat(executor.size()).isEqualTo(0);
  }

  @Test
  public void boundedNativeOutputStreamFailsBeforeOversizedPayloadCanBecomeEvictable()
      throws Exception {
    pager.setEncodedResidentTargetBytes(0);
    var oversized =
        ActionExecutionValue.create(
            ImmutableMap.of(output(KEY, "x".repeat(PAGE_LIMIT * 2)), metadata(1)),
            ImmutableMap.of(),
            null,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    var handle = pager.register(KEY, oversized);
    handle.graphPublished(KEY, IntVersion.of(1));
    executor.runAll();
    assertThrows(ExecutionException.class, () -> handle.durableReady().get());
    assertThat(handle.isResident()).isTrue();
    assertThat(handle.tryEvict()).isFalse();
    assertThat(pager.snapshot().publications()).isEqualTo(0);
    assertThat(pager.snapshot().pendingSerializationHandles()).isEqualTo(0);
    assertThat(pager.snapshot().unmeasuredResidentHandles()).isEqualTo(1);
    assertThat(pager.snapshot().encodedResidentBytes()).isEqualTo(0);
    assertThat(pager.snapshot().pressureSweeps()).isEqualTo(0);
    assertThat(pager.snapshot().peakBufferBytes()).isAtMost(BUFFER_LIMIT);
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isSameInstanceAs(oversized);
    }
  }

  @Test
  public void corruptionFailsClosedWithoutReturningOldOrReexecutedValue() throws Exception {
    var handle = published(value(KEY, 1));
    assertThat(handle.tryEvict()).isTrue();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var update =
            db.prepareStatement(
                "UPDATE chunks SET data=? WHERE digest=(SELECT value FROM completed WHERE"
                    + " semantic_key=?)")) {
      update.setBytes(1, new byte[] {1, 2, 3});
      update.setString(2, "action-page:" + handle.generation());
      assertThat(update.executeUpdate()).isEqualTo(1);
    }
    var ready = handle.requestResident();
    executor.runAll();
    assertThrows(ExecutionException.class, () -> ready.get());
    assertThrows(SkyValueReference.UnavailableException.class, handle::acquireResident);
    assertThrows(ExecutionException.class, () -> handle.requestResident().get());
    assertThat(handle.isResident()).isFalse();
    assertThat(pager.snapshot().deserializations()).isEqualTo(0);
    assertThat(pager.snapshot().serializations()).isEqualTo(1);
  }

  @Test
  public void missingPayloadFailsClosed() throws Exception {
    var handle = published(value(KEY, 1));
    assertThat(handle.tryEvict()).isTrue();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var delete =
            db.prepareStatement(
                "DELETE FROM chunks WHERE digest=(SELECT value FROM completed WHERE"
                    + " semantic_key=?)")) {
      delete.setString(1, "action-page:" + handle.generation());
      assertThat(delete.executeUpdate()).isEqualTo(1);
    }
    var ready = handle.requestResident();
    executor.runAll();
    assertThrows(ExecutionException.class, () -> ready.get());
    assertThrows(SkyValueReference.UnavailableException.class, handle::readBlocking);
    assertThat(handle.isResident()).isFalse();
  }

  @Test
  public void sharedLedgerAdmitsCompletePublicationsAcrossPagersWithoutMoreStoreCredit()
      throws Exception {
    var shared = new ByteBudget(BUFFER_LIMIT);
    try (var isolatedStore =
            SqliteCompletionStore.open(
                temporary.getRoot().toPath().resolve("shared-ledger.db"), 1, 128);
        var firstPager =
            new SkyWalkerActionValuePager(
                isolatedStore,
                scratch.getFileSystem(),
                executor,
                "shared-first",
                PAGE_LIMIT,
                shared);
        var secondPager =
            new SkyWalkerActionValuePager(
                isolatedStore,
                scratch.getFileSystem(),
                executor,
                "shared-second",
                PAGE_LIMIT,
                shared)) {
      var first = firstPager.register(KEY, value(KEY, 1));
      var second = secondPager.register(otherKey(), value(otherKey(), 2));
      assertThat(executor.size()).isEqualTo(1);
      assertThat(shared.snapshot().usedBytes()).isEqualTo(BUFFER_LIMIT);
      executor.runOne();
      first.durableReady().get(1, TimeUnit.SECONDS);
      assertThat(second.durableReady().isDone()).isFalse();
      assertThat(executor.size()).isEqualTo(1);
      executor.runAll();
      second.durableReady().get(1, TimeUnit.SECONDS);
      assertThat(shared.snapshot().peakBytes()).isEqualTo(BUFFER_LIMIT);
      assertThat(shared.snapshot().usedBytes()).isEqualTo(0);
      assertThat(isolatedStore.pendingBytes().usedBytes()).isEqualTo(0);
      firstPager.close();
      secondPager.close();
      executor.runAll();
    }
  }

  @Test
  public void bufferAdmissionDefersSecondEncoderWithoutBlockingRegistration() throws Exception {
    var first = pager.register(KEY, value(KEY, 1));
    var second = pager.register(otherKey(), value(otherKey(), 2));
    assertThat(executor.size()).isEqualTo(1);
    assertThat(first.durableReady().isDone()).isFalse();
    assertThat(second.durableReady().isDone()).isFalse();
    executor.runOne();
    assertThat(first.durableReady().isDone()).isTrue();
    assertThat(second.durableReady().isDone()).isFalse();
    assertThat(executor.size()).isEqualTo(1);
    executor.runAll();
    second.durableReady().get(1, TimeUnit.SECONDS);
    assertThat(pager.snapshot().peakBufferBytes()).isEqualTo(BUFFER_LIMIT);
  }

  @Test
  public void wrongGraphKeyCannotAuthorizeEviction() throws Exception {
    var handle = pager.register(KEY, value(KEY, 1));
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    assertThrows(
        IllegalArgumentException.class, () -> handle.graphPublished(otherKey(), IntVersion.of(1)));
    assertThat(handle.tryEvict()).isFalse();
  }

  @Test
  public void compatibilityReadsCountColdEntryWithoutCountingWarmReads() throws Exception {
    var original = value(KEY, 1);
    var handle = published(original);
    assertThat(handle.readBlocking()).isSameInstanceAs(original);
    assertThat(pager.snapshot().synchronousColdReads()).isEqualTo(0);
    assertThat(handle.tryEvict()).isTrue();
    var read = CompletableFuture.supplyAsync(handle::readBlocking);
    executor.awaitTask();
    executor.runAll();
    assertThat(read.get(5, TimeUnit.SECONDS)).isEqualTo(original);
    assertThat(pager.snapshot().synchronousColdReads()).isEqualTo(1);
    handle.readBlocking();
    assertThat(pager.snapshot().synchronousColdReads()).isEqualTo(1);
    assertThat(pager.snapshot().deserializations()).isEqualTo(1);
  }

  @Test
  public void zeroTargetWaitsForEncodingGraphPublicationAndLastLease() throws Exception {
    pager.setEncodedResidentTargetBytes(0);
    var handle = pager.register(KEY, value(KEY, 2));
    var lease = handle.acquireResident();
    assertThat(pager.snapshot().pendingSerializationHandles()).isEqualTo(1);
    assertThat(pager.snapshot().unmeasuredResidentHandles()).isEqualTo(1);
    assertThat(pager.snapshot().encodedResidentBytes()).isEqualTo(0);
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    long weight = pager.snapshot().encodedResidentBytes();
    assertThat(weight).isGreaterThan(0);
    assertThat(pager.snapshot().pendingSerializationHandles()).isEqualTo(0);
    assertThat(pager.snapshot().unmeasuredResidentHandles()).isEqualTo(0);
    assertThat(pager.snapshot().encodedResidentPressureDebtBytes()).isEqualTo(weight);
    assertThat(pager.snapshot().leasedEncodedResidentBytes()).isEqualTo(weight);
    assertThat(pager.snapshot().unpublishedEncodedResidentBytes()).isEqualTo(weight);
    assertThat(executor.size()).isEqualTo(0);
    handle.graphPublished(KEY, IntVersion.of(1));
    assertThat(pager.snapshot().unpublishedEncodedResidentBytes()).isEqualTo(0);
    assertThat(executor.size()).isEqualTo(0);
    lease.close();
    assertThat(handle.isResident()).isTrue();
    assertThat(executor.size()).isEqualTo(1);
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
    assertThat(pager.snapshot().encodedResidentPressureDebtBytes()).isEqualTo(0);
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(1);
    assertThat(pager.snapshot().peakEncodedResidentBytes()).isEqualTo(weight);
  }

  @Test
  public void pressureHydrationProtectsHandoffAndConcurrentLeasesAcrossRepeatedReloads()
      throws Exception {
    var original = value(KEY, 2);
    var handle = published(original);
    pager.setEncodedResidentTargetBytes(0);
    executor.runAll();
    for (int round = 1; round <= 2; round++) {
      assertThat(handle.isResident()).isFalse();
      var cancelled = handle.requestResident();
      var survivor = handle.requestResident();
      cancelled.cancel(true);
      executor.runAll();
      survivor.get(1, TimeUnit.SECONDS);
      long weight = pager.snapshot().encodedResidentBytes();
      assertThat(weight).isGreaterThan(0);
      assertThat(handle.isResident()).isTrue();
      assertThat(pager.snapshot().handoffProtectedEncodedResidentBytes()).isEqualTo(weight);
      assertThat(pager.snapshot().encodedResidentPressureDebtBytes()).isEqualTo(weight);
      assertThat(executor.size()).isEqualTo(0);
      var first = handle.acquireResident();
      var second = handle.acquireResident();
      assertThat(first.value()).isSameInstanceAs(second.value());
      assertThat(first.value()).isEqualTo(original);
      assertThat(pager.snapshot().handoffProtectedEncodedResidentBytes()).isEqualTo(0);
      assertThat(pager.snapshot().leasedEncodedResidentBytes()).isEqualTo(weight);
      first.close();
      executor.runAll();
      assertThat(handle.isResident()).isTrue();
      second.close();
      executor.runAll();
      assertThat(handle.isResident()).isFalse();
      assertThat(pager.snapshot().deserializations()).isEqualTo(round);
    }
    assertThat(pager.snapshot().serializations()).isEqualTo(1);
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(3);
    assertThat(pager.snapshot().encodedResidentPressureDebtBytes()).isEqualTo(0);
  }

  @Test
  public void graphInventoryLeavesNativeColdHandleCountersAndHydrationHandoffUnchanged()
      throws Exception {
    var handle = published(value(KEY, 2));
    var graph = InMemoryGraph.create(/* usePooledInterning= */ false);
    var entry = graph.createIfAbsentBatch(null, QueryableGraph.Reason.OTHER, List.of(KEY)).get(KEY);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(handle, IntVersion.of(1), null);
    pager.setEncodedResidentTargetBytes(0);
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
    var coldBefore = pager.snapshot();
    for (int i = 0; i < 10; i++) {
      var inventory = RetainedGraphInventory.capture(graph);
      assertThat(inventory.nodesVisited()).isEqualTo(1);
      assertThat(inventory.buckets().get(0).bucket().residency()).isEqualTo("NONRESIDENT");
    }
    assertThat(pager.snapshot()).isEqualTo(coldBefore);
    assertThat(executor.size()).isEqualTo(0);
    assertThat(handle.isResident()).isFalse();

    var ready = handle.requestResident();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    var handoffBefore = pager.snapshot();
    assertThat(handoffBefore.handoffProtectedEncodedResidentBytes()).isGreaterThan(0);
    for (int i = 0; i < 10; i++) {
      var inventory = RetainedGraphInventory.capture(graph);
      assertThat(inventory.buckets().get(0).bucket().residency()).isEqualTo("RESIDENT");
    }
    assertThat(pager.snapshot()).isEqualTo(handoffBefore);
    assertThat(executor.size()).isEqualTo(0);
    assertThat(handle.tryEvict()).isFalse();
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isNotNull();
    }
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
    handle.close();
    assertThat(handle.residencyForDiagnostics()).isEqualTo(SkyValueReference.Residency.UNAVAILABLE);
  }

  @Test
  public void abandonedReadinessIsVisibleProtectedDebtWithoutMaintenanceSpin() throws Exception {
    var handle = published(value(KEY, 1));
    pager.setEncodedResidentTargetBytes(0);
    executor.runAll();
    var abandoned = handle.requestResident();
    abandoned.cancel(true);
    executor.runAll();
    assertThat(handle.isResident()).isTrue();
    assertThat(handle.tryEvict()).isFalse();
    assertThat(pager.snapshot().handoffProtectedEncodedResidentBytes()).isGreaterThan(0);
    assertThat(pager.snapshot().queuedEvictionCandidates()).isEqualTo(0);
    assertThat(executor.size()).isEqualTo(0);
    long sweeps = pager.snapshot().pressureSweeps();
    pager.setEncodedResidentTargetBytes(0);
    executor.runAll();
    assertThat(pager.snapshot().pressureSweeps()).isEqualTo(sweeps);
    pager.setEncodedResidentTargetBytes(Long.MAX_VALUE);
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isNotNull();
    }
    executor.runAll();
    assertThat(handle.isResident()).isTrue();
    assertThat(pager.snapshot().encodedResidentPressureDebtBytes()).isEqualTo(0);
    pager.setEncodedResidentTargetBytes(0);
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
  }

  @Test
  public void pressureSweepRechecksLeaseTakenAfterEnqueue() throws Exception {
    var handle = published(value(KEY, 1));
    pager.setEncodedResidentTargetBytes(0);
    var lease = handle.acquireResident();
    executor.runAll();
    assertThat(handle.isResident()).isTrue();
    assertThat(pager.snapshot().queuedEvictionCandidates()).isEqualTo(0);
    assertThat(pager.snapshot().pressureCandidatesExamined()).isEqualTo(1);
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(0);
    assertThat(executor.size()).isEqualTo(0);
    lease.close();
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
    assertThat(pager.snapshot().pressureCandidatesExamined()).isEqualTo(2);
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(1);
  }

  @Test
  public void warmReadinessProtectsFailedAcquisitionRaceBeforeScheduledEviction() throws Exception {
    var handle = published(value(KEY, 1));
    pager.setEncodedResidentTargetBytes(0);
    handle.requestResident().get(1, TimeUnit.SECONDS);
    executor.runAll();
    assertThat(handle.isResident()).isTrue();
    assertThat(pager.snapshot().handoffProtectedEncodedResidentBytes()).isGreaterThan(0);
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isNotNull();
    }
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
  }

  @Test
  public void pressureMaintenanceIsBoundedAndTargetCanChangeAfterCommandDetach() throws Exception {
    var handles = new ArrayList<SkyWalkerActionValuePager.Handle>();
    for (int i = 0; i < 65; i++) {
      var key = ActionLookupData.create(KEY.getActionLookupKey(), i);
      var handle = pager.register(key, value(key, 1));
      handle.graphPublished(key, IntVersion.of(1));
      executor.runAll();
      handles.add(handle);
    }
    assertThat(pager.snapshot().queuedEvictionCandidates()).isEqualTo(65);
    pager.detachRegistrationIndex();
    pager.setEncodedResidentTargetBytes(0);
    assertThat(executor.size()).isEqualTo(1);
    assertThat(pager.snapshot().pressureCandidatesExamined()).isEqualTo(0);
    executor.runOne();
    assertThat(pager.snapshot().pressureCandidatesExamined()).isEqualTo(32);
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(32);
    assertThat(executor.size()).isEqualTo(1);
    pager.setEncodedResidentTargetBytes(Long.MAX_VALUE);
    executor.runAll();
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(32);
    assertThat(pager.snapshot().queuedEvictionCandidates()).isEqualTo(33);
    pager.setEncodedResidentTargetBytes(0);
    executor.runOne();
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(64);
    assertThat(executor.size()).isEqualTo(1);
    executor.runAll();
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(65);
    assertThat(pager.snapshot().queuedEvictionCandidates()).isEqualTo(0);
    assertThat(pager.snapshot().encodedResidentPressureDebtBytes()).isEqualTo(0);
    for (var handle : handles) {
      assertThat(handle.isResident()).isFalse();
    }
  }

  @Test
  public void eligibleQueueAndScheduledMaintenanceDoNotDuplicateHandles() throws Exception {
    var handle = published(value(KEY, 1));
    for (int i = 0; i < 100; i++) {
      handle.graphPublished(KEY, IntVersion.of(1));
      try (var lease = handle.acquireResident()) {
        assertThat(lease.value()).isNotNull();
      }
    }
    assertThat(pager.snapshot().queuedEvictionCandidates()).isEqualTo(1);
    for (int i = 0; i < 100; i++) {
      pager.setEncodedResidentTargetBytes(0);
    }
    assertThat(executor.size()).isEqualTo(1);
    executor.runAll();
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(1);
    assertThat(pager.snapshot().pressureCandidatesExamined()).isEqualTo(1);
    assertThrows(IllegalArgumentException.class, () -> pager.setEncodedResidentTargetBytes(-1));
  }

  @Test
  public void inlinePressureDispatchDoesNotRecurseAcrossBoundedSweeps() throws Exception {
    for (int i = 0; i < 65; i++) {
      var key = ActionLookupData.create(KEY.getActionLookupKey(), i);
      var handle = pager.register(key, value(key, 1));
      handle.graphPublished(key, IntVersion.of(1));
      executor.runAll();
    }
    // Only maintenance is dispatched inline here; production I/O requires an async executor.
    executor.dispatchInline = true;
    pager.setEncodedResidentTargetBytes(0);
    assertThat(pager.snapshot().pressureSweeps()).isEqualTo(3);
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(65);
    assertThat(pager.snapshot().encodedResidentBytes()).isEqualTo(0);
    assertThat(executor.maximumDispatchDepth).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void cleanupFloodUsesOneBoundedExecutorSlotAndDoesNotPoisonHydration() throws Exception {
    var io = boundedExecutor();
    var releaseWorker = new CountDownLatch(1);
    try {
      pager.close();
      pager =
          new SkyWalkerActionValuePager(
              store, scratch.getFileSystem(), io, "bounded-cleanup", PAGE_LIMIT, BUFFER_LIMIT);
      var retired = new ArrayList<SkyWalkerActionValuePager.Handle>();
      for (int i = 0; i < 96; i++) {
        retired.add(publishOnAsyncExecutor(i));
      }
      var survivor = publishOnAsyncExecutor(96);
      assertThat(survivor.tryEvict()).isTrue();
      blockWorker(io, releaseWorker);
      retired.forEach(SkyWalkerActionValuePager.Handle::close);
      assertThat(pager.snapshot().pendingCleanupKeys()).isEqualTo(96);
      assertThat(io.getQueue()).hasSize(1);
      var ready = survivor.requestResident();
      assertThat(io.getQueue()).hasSize(2);
      assertThat(ready.isDone()).isFalse();
      releaseWorker.countDown();
      ready.get(30, TimeUnit.SECONDS);
      try (var lease = survivor.acquireResident()) {
        assertThat(lease.value()).isEqualTo(value(survivor.key(), 1));
      }
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      assertThat(pager.snapshot().deserializations()).isEqualTo(1);
      assertThat(pager.snapshot().failures()).isEqualTo(0);
      assertThat(pager.snapshot().pendingCleanupKeys()).isEqualTo(0);
      assertThat(pager.snapshot().cleanupRemovals()).isEqualTo(97);
      assertThat(pager.snapshot().cleanupDroppedKeys()).isEqualTo(0);
      assertThat(pager.snapshot().cleanupSchedulingFailures()).isEqualTo(0);
    } finally {
      releaseWorker.countDown();
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test(timeout = 60000)
  public void shutdownDrainsAcceptedCleanupWithoutRejectedContinuation() throws Exception {
    var io = boundedExecutor();
    var releaseWorker = new CountDownLatch(1);
    try {
      pager.close();
      pager =
          new SkyWalkerActionValuePager(
              store, scratch.getFileSystem(), io, "shutdown-cleanup", PAGE_LIMIT, BUFFER_LIMIT);
      for (int i = 0; i < 96; i++) {
        publishOnAsyncExecutor(i);
      }
      blockWorker(io, releaseWorker);
      pager.close();
      assertThat(pager.snapshot().pendingCleanupKeys()).isEqualTo(96);
      assertThat(io.getQueue()).hasSize(1);
      io.shutdown();
      releaseWorker.countDown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      assertThat(pager.snapshot().cleanupTasks()).isEqualTo(1);
      assertThat(pager.snapshot().cleanupRemovals()).isEqualTo(96);
      assertThat(pager.snapshot().pendingCleanupKeys()).isEqualTo(0);
      assertThat(pager.snapshot().cleanupDroppedKeys()).isEqualTo(0);
      assertThat(pager.snapshot().cleanupSchedulingFailures()).isEqualTo(0);
    } finally {
      releaseWorker.countDown();
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  private SkyWalkerActionValuePager.Handle publishOnAsyncExecutor(int index) throws Exception {
    var key = ActionLookupData.create(KEY.getActionLookupKey(), index);
    var handle = pager.register(key, value(key, 1));
    handle.graphPublished(key, IntVersion.of(1));
    handle.durableReady().get(30, TimeUnit.SECONDS);
    return handle;
  }

  @Test(timeout = 60000)
  public void largeByteBudgetCannotOverrunProductionIoQueue() throws Exception {
    var io =
        new ThreadPoolExecutor(
            2,
            2,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(64),
            Thread.ofPlatform().daemon(true).name("pager-capacity-test-", 0).factory(),
            new ThreadPoolExecutor.AbortPolicy());
    var release = new CountDownLatch(1);
    var budget = new ByteBudget(1L << 30);
    var handles = new ArrayList<SkyWalkerActionValuePager.Handle>();
    try {
      pager.close();
      executor.runAll();
      pager =
          new SkyWalkerActionValuePager(
              store, scratch.getFileSystem(), io, "large-budget", 1 << 20, budget);
      blockWorker(io, release);
      blockWorker(io, release);
      for (int i = 0; i < 128; i++) {
        var key = ActionLookupData.create(KEY.getActionLookupKey(), i);
        var handle = pager.register(key, value(key, 1));
        handle.graphPublished(key, IntVersion.of(1));
        handles.add(handle);
      }
      assertThat(pager.snapshot().failures()).isEqualTo(0);
      assertThat(io.getQueue().size()).isAtMost(34);
      release.countDown();
      for (var handle : handles) {
        handle.durableReady().get(30, TimeUnit.SECONDS);
        assertThat(handle.tryEvict()).isTrue();
      }
      // Independently flood cold restoration after publication has fully drained.
      blockWorker(io, release = new CountDownLatch(1));
      blockWorker(io, release);
      var ready = new ArrayList<com.google.common.util.concurrent.ListenableFuture<Void>>();
      for (var handle : handles) {
        ready.add(handle.requestResident());
      }
      assertThat(pager.snapshot().failures()).isEqualTo(0);
      assertThat(io.getQueue().size()).isAtMost(34);
      release.countDown();
      for (int i = 0; i < handles.size(); i++) {
        ready.get(i).get(30, TimeUnit.SECONDS);
        try (var lease = handles.get(i).acquireResident()) {
          assertThat(lease.value()).isEqualTo(value(handles.get(i).key(), 1));
        }
      }
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
      assertThat(pager.snapshot().publications()).isEqualTo(128);
      assertThat(pager.snapshot().deserializations()).isEqualTo(128);
      assertThat(pager.snapshot().failures()).isEqualTo(0);
      assertThat(pager.snapshot().cleanupSchedulingFailures()).isEqualTo(0);
      assertThat(pager.snapshot().cleanupDroppedKeys()).isEqualTo(0);
    } finally {
      release.countDown();
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static ThreadPoolExecutor boundedExecutor() {
    return new ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(2),
        Thread.ofPlatform().daemon(true).name("pager-test-io").factory(),
        new ThreadPoolExecutor.AbortPolicy());
  }

  @Test(timeout = 60000)
  public void closeRefundsByteAdmittedOperationsWaitingForExecutorSlots() throws Exception {
    var io =
        new ThreadPoolExecutor(
            2,
            2,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(64),
            Thread.ofPlatform().daemon(true).name("pager-close-capacity-test-", 0).factory(),
            new ThreadPoolExecutor.AbortPolicy());
    var release = new CountDownLatch(1);
    var budget = new ByteBudget(1L << 30);
    var handles = new ArrayList<SkyWalkerActionValuePager.Handle>();
    try {
      pager.close();
      executor.runAll();
      pager =
          new SkyWalkerActionValuePager(
              store, scratch.getFileSystem(), io, "close-large-budget", 1 << 20, budget);
      blockWorker(io, release);
      blockWorker(io, release);
      for (int i = 0; i < 128; i++) {
        var key = ActionLookupData.create(KEY.getActionLookupKey(), i);
        handles.add(pager.register(key, value(key, 1)));
      }
      assertThat(io.getQueue()).hasSize(32);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(128L * (3 * (1 << 20) + 16384));
      // Native retirement shuts the executor after closing the pager. Later slot admissions are
      // rejected; every previously admitted byte reservation must still be refunded exactly once.
      pager.close();
      io.shutdown();
      release.countDown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      for (var handle : handles) {
        assertThrows(
            ExecutionException.class, () -> handle.durableReady().get(1, TimeUnit.SECONDS));
      }
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
      assertThat(pager.snapshot().pendingSerializationHandles()).isEqualTo(0);
      assertThat(pager.snapshot().publications()).isEqualTo(0);
    } finally {
      release.countDown();
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  public void rejectedExecutorReturnsSlotsAndBytesForLaterAcceptedPublication() throws Exception {
    var rejecting = new java.util.concurrent.atomic.AtomicBoolean(true);
    Executor switchable =
        operation -> {
          if (rejecting.get()) {
            throw new java.util.concurrent.RejectedExecutionException(
                "injected capacity rejection");
          }
          executor.execute(operation);
        };
    pager.close();
    var budget = new ByteBudget(1L << 30);
    pager =
        new SkyWalkerActionValuePager(
            store, scratch.getFileSystem(), switchable, "recover-admission", 1 << 20, budget);
    for (int i = 0; i < 128; i++) {
      var key = ActionLookupData.create(KEY.getActionLookupKey(), i);
      var handle = pager.register(key, value(key, 1));
      assertThrows(ExecutionException.class, () -> handle.durableReady().get(1, TimeUnit.SECONDS));
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    rejecting.set(false);
    var handle = pager.register(KEY, value(KEY, 2));
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    assertThat(pager.snapshot().publications()).isEqualTo(1);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  private static void blockWorker(ThreadPoolExecutor io, CountDownLatch release) throws Exception {
    var started = new CountDownLatch(1);
    io.execute(
        () -> {
          started.countDown();
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
          }
        });
    assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
  }

  private SkyWalkerActionValuePager.Handle published(ActionExecutionValue value) throws Exception {
    var handle = pager.register(KEY, value);
    handle.graphPublished(KEY, IntVersion.of(1));
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    return handle;
  }

  private static ActionLookupData otherKey() {
    return ActionLookupData.create(KEY.getActionLookupKey(), 1);
  }

  private ActionExecutionValue value(ActionLookupData key, int count) {
    var data = ImmutableMap.<Artifact, FileArtifactValue>builder();
    for (int i = 0; i < count; i++) {
      data.put(output(key, "file" + i), metadata(i));
    }
    return ActionExecutionValue.create(
        data.buildOrThrow(),
        ImmutableMap.of(),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private static FileArtifactValue metadata(int value) {
    return FileArtifactValue.createForNormalFile(
        new byte[] {(byte) value, 2, 3},
        new FileContentsProxy(11 + value, 22 + value, 33 + value),
        123 + value);
  }

  private DerivedArtifact output(ActionLookupData key, String relative) {
    var output =
        DerivedArtifact.create(
            outputRoot, outputRoot.getExecPath().getRelative(relative), key.getActionLookupKey());
    output.setGeneratingActionKey(key);
    return output;
  }

  private static final class ManualExecutor implements Executor {
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private boolean dispatchInline;
    private int dispatchDepth;
    private int maximumDispatchDepth;

    @Override
    public void execute(Runnable task) {
      synchronized (this) {
        if (!dispatchInline) {
          tasks.add(task);
          notifyAll();
          return;
        }
        dispatchDepth++;
        maximumDispatchDepth = Math.max(maximumDispatchDepth, dispatchDepth);
      }
      try {
        task.run();
      } finally {
        synchronized (this) {
          dispatchDepth--;
        }
      }
    }

    synchronized int size() {
      return tasks.size();
    }

    void runOne() {
      Runnable task;
      synchronized (this) {
        task = tasks.remove();
      }
      task.run();
    }

    void runAll() {
      while (size() != 0) {
        runOne();
      }
    }

    synchronized void awaitTask() throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (tasks.isEmpty()) {
        long remaining = deadline - System.nanoTime();
        assertThat(remaining).isGreaterThan(0);
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      }
    }
  }
}
