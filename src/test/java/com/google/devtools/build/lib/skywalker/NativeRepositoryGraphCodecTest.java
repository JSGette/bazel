// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.packages.BuildFileName;
import com.google.devtools.build.lib.packages.semantics.BuildLanguageOptions;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue;
import com.google.devtools.build.lib.skyframe.ArtifactFunction.DirectoryArtifactTraversalRequest;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skywalker.NativeActionGraphCodec;
import com.google.devtools.build.lib.skywalker.NativeArtifactGraphCodec;
import com.google.devtools.build.lib.skywalker.NativeGraphMetadataCodec;
import com.google.devtools.build.lib.skywalker.NativeRepositoryGraphCodec;
import com.google.devtools.build.lib.skywalker.NativeSemanticsGraphCodec;
import com.google.devtools.build.lib.skywalker.NativeTraversalGraphCodec;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.EmittedEventState;
import com.google.devtools.build.skyframe.EvaluationContext;
import com.google.devtools.build.skyframe.EvaluationProgressReceiver;
import com.google.devtools.build.skyframe.EventFilter;
import com.google.devtools.build.skyframe.GraphInconsistencyReceiver;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.NotComparableSkyValue;
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyValue;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.starlark.java.eval.StarlarkSemantics;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native external filesystem consumers of injected repository observations, without fetching. */
@RunWith(JUnit4.class)
public final class NativeRepositoryGraphCodecTest {
  private static final int LIMIT = 65536;
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final InMemoryFileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
  private final Root workspace = Root.fromPath(fs.getPath("/workspace"));
  private final Root repositoryRoot = Root.fromPath(fs.getPath("/output/external/repo+"));
  private final RepositoryName repository = RepositoryName.createUnvalidated("repo+");
  private final UUID epoch = UUID.randomUUID();
  private final NativeRepositoryGraphCodec codec = codec(epoch);

  private NativeRepositoryGraphCodec codec(UUID runtimeEpoch) {
    return new NativeRepositoryGraphCodec(
        new NativeSemanticsGraphCodec(
            new NativeTraversalGraphCodec(
                new NativeArtifactGraphCodec(
                    new NativeActionGraphCodec(
                        new NativeGraphMetadataCodec(fs, runtimeEpoch, LIMIT),
                        fs,
                        List.of(CoreOptions.class),
                        "ab".repeat(32),
                        new SerializationLimits(100000, 65536, 128, 65536, 100000, 8L << 20),
                        LIMIT),
                    fs,
                    LIMIT),
                LIMIT),
            LIMIT),
        fs,
        LIMIT);
  }

  @Test
  public void repositoryIdentityPreservesInvisibleContextAndDiagnosticSuffix() throws Exception {
    for (RepositoryName name :
        List.of(
            RepositoryName.MAIN,
            repository,
            repository.toNonVisible(RepositoryName.MAIN, "; did you mean 'other'?"),
            repository.toNonVisible(RepositoryName.create("context+"), "\u2603"))) {
      var key = RepositoryDirectoryValue.key(name);
      var restored = codec.decodeKey(codec.encodeKey(key, LIMIT));
      assertThat(restored).isEqualTo(key);
      assertThat(restored.argument().toString()).isEqualTo(name.toString());
      assertThat(codec.encodeKeyIdentity(restored, LIMIT))
          .isEqualTo(codec.encodeKeyIdentity(key, LIMIT));
    }
    var first = RepositoryDirectoryValue.key(repository.toNonVisible(RepositoryName.MAIN, "first"));
    var second =
        RepositoryDirectoryValue.key(repository.toNonVisible(RepositoryName.MAIN, "second"));
    assertThat(codec.encodeKeyIdentity(first, LIMIT))
        .isNotEqualTo(codec.encodeKeyIdentity(second, LIMIT));
    assertThat(codec.encodeKeyIdentity(RepositoryDirectoryValue.key(repository), LIMIT))
        .isNotEqualTo(codec.encodeKeyIdentity(first, LIMIT));
  }

  @Test
  public void valuesKeepNativeTypesAndAlwaysChangedMarkerWithoutFilesystemReads() throws Exception {
    for (SkyValue value :
        List.of(
            new RepositoryDirectoryValue.Success(repositoryRoot, false),
            new RepositoryDirectoryValue.Success(repositoryRoot, true),
            new RepositoryDirectoryValue.Success(Root.absoluteRoot(fs), false),
            new RepositoryDirectoryValue.Failure(""),
            new RepositoryDirectoryValue.Failure("Missing \u2603 repo\nfull diagnostic"))) {
      var restored = codec.decodeValue(codec.encodeValue(value, LIMIT));
      assertThat(restored).isEqualTo(value);
      assertThat(restored.getClass()).isEqualTo(value.getClass());
      assertThat(restored).isInstanceOf(NotComparableSkyValue.class);
    }
    assertThat(repositoryRoot.asPath().exists()).isFalse();
  }

  @Test
  public void malformedRecordsAndForeignRootsFailClosedWithinBudgets() throws Exception {
    byte[] valid =
        codec.encodeValue(new RepositoryDirectoryValue.Success(repositoryRoot, true), LIMIT);
    for (int length = 0; length < valid.length; length++) {
      byte[] truncated = Arrays.copyOf(valid, length);
      assertThrows(IOException.class, () -> codec.decodeValue(truncated));
    }
    assertThrows(
        IOException.class, () -> codec.decodeValue(Arrays.copyOf(valid, valid.length + 1)));
    for (int offset : List.of(6, valid.length - 1)) {
      byte[] booleanCorruption = valid.clone();
      booleanCorruption[offset] = 2;
      assertThrows(IOException.class, () -> codec.decodeValue(booleanCorruption));
    }
    for (String path : List.of("relative", "/a/../b", "/a//b", "/a\0b")) {
      byte[] malformed = successRecord(path);
      assertThrows(IOException.class, () -> codec.decodeValue(malformed));
    }
    byte[] failure = codec.encodeValue(new RepositoryDirectoryValue.Failure("x"), LIMIT);
    failure[10] = (byte) 0xff;
    assertThrows(IOException.class, () -> codec.decodeValue(failure));
    byte[] huge = failure.clone();
    ByteBuffer.wrap(huge).putInt(6, Integer.MAX_VALUE);
    assertThrows(IOException.class, () -> codec.decodeValue(huge));
    byte[] key = codec.encodeKey(RepositoryDirectoryValue.key(repository), LIMIT);
    assertThrows(IOException.class, () -> codec.decodeValue(key));
    byte[] badName = key.clone();
    badName[10] = '/';
    assertThrows(IOException.class, () -> codec.decodeKey(badName));
    byte[] badVisibility = key.clone();
    badVisibility[badVisibility.length - 1] = 2;
    assertThrows(IOException.class, () -> codec.decodeKey(badVisibility));
    byte[] unknownTag = key.clone();
    unknownTag[5] = 3;
    assertThrows(IOException.class, () -> codec.decodeKey(unknownTag));
    var foreign = new InMemoryFileSystem(DigestHashFunction.SHA256);
    assertThrows(
        IOException.class,
        () ->
            codec.encodeValue(
                new RepositoryDirectoryValue.Success(
                    Root.fromPath(foreign.getPath("/repo")), false),
                LIMIT));
    assertThrows(
        IOException.class,
        () ->
            codec.encodeValue(
                new RepositoryDirectoryValue.Success(Root.absoluteRoot(foreign), false), LIMIT));
    assertThrows(
        IOException.class,
        () ->
            codec.encodeKey(
                RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("bad/name")), LIMIT));
    assertThrows(
        IOException.class,
        () -> codec.encodeValue(new RepositoryDirectoryValue.Failure("\ud800"), LIMIT));
    assertThrows(
        IOException.class,
        () -> codec.encodeValue(new RepositoryDirectoryValue.Failure("x".repeat(256)), 256));
    assertThrows(IOException.class, () -> codec.decodeValue(new byte[LIMIT + 1]));
    assertThrows(
        IOException.class, () -> codec.encodeKey(RepositoryDirectoryValue.key(repository), 5));
  }

  @Test
  public void compactFormatIdentityPreservesDelegateIncompatibilityOnCleanReopen()
      throws Exception {
    assertThat(codec.formatId()).hasLength(95);
    assertThat(codec(epoch).formatId()).isEqualTo(codec.formatId());
    var different = codec(UUID.randomUUID());
    assertThat(different.formatId()).isNotEqualTo(codec.formatId());
    var database = temporary.getRoot().toPath().resolve("identity.sqlite");
    var limits = new DiskBackedProcessableGraph.Limits(1L << 20, LIMIT, LIMIT);
    try (var graph = new DiskBackedProcessableGraph(database, codec, limits)) {
      assertThat(graph.snapshot().doneNodes()).isEqualTo(0);
    }
    assertThrows(
        IOException.class, () -> new DiskBackedProcessableGraph(database, different, limits));
    try (var graph = new DiskBackedProcessableGraph(database, codec(epoch), limits)) {
      assertThat(graph.snapshot().doneNodes()).isEqualTo(0);
    }
  }

  @Test(timeout = 60000)
  public void nativeExternalDirectoryRestoresColdAndEqualRefetchInvalidatesContentsAndMembership()
      throws Exception {
    repositoryRoot.asPath().getRelative("tree/empty").createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(repositoryRoot.asPath().getRelative("tree/file"), "first");
    repositoryRoot
        .asPath()
        .getRelative("tree/link")
        .createSymbolicLink(PathFragment.create("file"));
    var observation =
        new AtomicReference<RepositoryDirectoryValue>(
            new RepositoryDirectoryValue.Success(repositoryRoot, false));
    var calls = new AtomicInteger();
    var observed = new AtomicReference<WeakReference<SkyValue>>();
    var changes = new SequencedRecordingDifferencer();
    try (var disk = disk("external.sqlite")) {
      var evaluator = evaluator(disk, changes, observation, calls, observed);
      var context = context();
      SourceArtifact tree =
          new SourceArtifact(
              ArtifactRoot.asExternalSourceRoot(repositoryRoot),
              PathFragment.create("external/repo+/tree"),
              ArtifactOwner.NULL_OWNER);
      byte[] original = directoryDigest(evaluator, context, tree);
      var repositoryKey = RepositoryDirectoryValue.key(repository);
      var version = disk.getIfPresent(repositoryKey).getVersion();
      observation.set(new RepositoryDirectoryValue.Success(repositoryRoot, false));
      GcFinalization.awaitClear(observed.get());
      int beforeCold = calls.get();
      assertThat(directoryDigest(evaluator, context, tree)).isEqualTo(original);
      assertThat(calls.get()).isEqualTo(beforeCold);
      assertThat(disk.getIfPresent(repositoryKey).getValue())
          .isInstanceOf(NotComparableSkyValue.class);
      assertThat(disk.getIfPresent(PrecomputedValue.STARLARK_SEMANTICS.getKey()).isDone()).isTrue();
      var request = DirectoryArtifactTraversalRequest.forGraph(path("tree"), true, tree);
      var restored = (RecursiveFilesystemTraversalValue) disk.getIfPresent(request).getValue();
      assertThat(
              restored.getTransitiveFiles().toList().stream()
                  .map(file -> file.getNameInSymlinkTree().getPathString())
                  .toList())
          .containsExactly("tree/file", "tree/link", "tree/empty");
      var emptyPackage =
          PackageLookupValue.key(
              PackageIdentifier.create(repository, PathFragment.create("tree/empty")));
      assertThat(((PackageLookupValue) disk.getIfPresent(emptyPackage).getValue()).packageExists())
          .isFalse();
      // Only the repository observation is dirtied. Equal root metadata cannot prune away the
      // fresh native FileState/DirectoryListingState observations of the refetched contents.
      FileSystemUtils.writeContentAsLatin1(
          repositoryRoot.asPath().getRelative("tree/file"), "replacement");
      observation.set(new RepositoryDirectoryValue.Success(repositoryRoot, false));
      changes.invalidate(List.of(repositoryKey));
      byte[] changed = directoryDigest(evaluator, context, tree);
      assertThat(changed).isNotEqualTo(original);
      assertThat(calls.get()).isEqualTo(beforeCold + 1);
      assertThat(disk.getIfPresent(repositoryKey).getVersion()).isNotEqualTo(version);
      FileSystemUtils.writeContentAsLatin1(
          repositoryRoot.asPath().getRelative("tree/added"), "new");
      changes.invalidate(List.of(repositoryKey));
      assertThat(directoryDigest(evaluator, context, tree)).isNotEqualTo(changed);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    }
  }

  @Test(timeout = 60000)
  public void nativeMissingRepositoryPackageLookupRestoresItsDiagnosticCold() throws Exception {
    var observation =
        new AtomicReference<RepositoryDirectoryValue>(
            new RepositoryDirectoryValue.Failure("repository is unavailable \u2603"));
    var calls = new AtomicInteger();
    var observed = new AtomicReference<WeakReference<SkyValue>>();
    try (var disk = disk("missing.sqlite")) {
      var evaluator =
          evaluator(disk, new SequencedRecordingDifferencer(), observation, calls, observed);
      var key =
          PackageLookupValue.key(PackageIdentifier.create(repository, PathFragment.create("pkg")));
      var result = evaluator.<PackageLookupValue>evaluate(List.of(key), context());
      assertThat(result.hasError()).isFalse();
      assertThat(result.get(key).packageExists()).isFalse();
      assertThat(result.get(key).getErrorMsg()).contains("repository is unavailable \u2603");
      observation.set(null);
      GcFinalization.awaitClear(observed.get());
      int beforeCold = calls.get();
      var cold = evaluator.<PackageLookupValue>evaluate(List.of(key), context());
      assertThat(cold.hasError()).isFalse();
      assertThat(cold.get(key).getErrorMsg()).isEqualTo(result.get(key).getErrorMsg());
      assertThat(calls.get()).isEqualTo(beforeCold);
      assertThat(disk.getIfPresent(RepositoryDirectoryValue.key(repository)).getValue())
          .isInstanceOf(RepositoryDirectoryValue.Failure.class);
    }
  }

  private InMemoryMemoizingEvaluator evaluator(
      DiskBackedProcessableGraph disk,
      SequencedRecordingDifferencer changes,
      AtomicReference<RepositoryDirectoryValue> observation,
      AtomicInteger repositoryCalls,
      AtomicReference<WeakReference<SkyValue>> observed) {
    var output = fs.getPath("/output");
    var buildFiles = ImmutableList.of(BuildFileName.BUILD_DOT_BAZEL, BuildFileName.BUILD);
    var locator =
        new AtomicReference<>(
            new PathPackageLocator(output, ImmutableList.of(workspace), buildFiles));
    var directories =
        new BlazeDirectories(
            new ServerDirectories(fs.getPath("/install"), output, output),
            workspace.asPath(),
            "bazel");
    var external =
        ExternalFilesHelper.createForTesting(
            locator,
            ExternalFilesHelper.ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS,
            directories);
    ImmutableMap<SkyFunctionName, SkyFunction> functions =
        ImmutableMap.<SkyFunctionName, SkyFunction>builder()
            .put(
                SkyFunctions.REPOSITORY_DIRECTORY,
                (key, env) -> {
                  assertThat(key.argument()).isEqualTo(repository);
                  repositoryCalls.incrementAndGet();
                  var value = observation.get();
                  assertThat(value).isNotNull();
                  if (observed.get() == null) {
                    observed.set(new WeakReference<>(value));
                  }
                  return value;
                })
            .put(
                path("tree").functionName(),
                new FileStateFunction(() -> null, SyscallCache.NO_CACHE, external))
            .put(SkyFunctions.FILE, new FileFunction(locator, directories))
            .put(SkyFunctions.DIRECTORY_LISTING, new DirectoryListingFunction())
            .put(
                SkyFunctions.DIRECTORY_LISTING_STATE,
                new DirectoryListingStateFunction(external, SyscallCache.NO_CACHE))
            .put(
                SkyFunctions.PACKAGE_LOOKUP,
                new PackageLookupFunction(new AtomicReference<>(ImmutableSet.of()), buildFiles))
            .put(SkyFunctions.IGNORED_SUBDIRECTORIES, IgnoredSubdirectoriesFunction.NOOP)
            .put(
                SkyFunctions.RECURSIVE_FILESYSTEM_TRAVERSAL,
                new RecursiveFilesystemTraversalFunction(
                    SyscallCache.NO_CACHE, output.getRelative("external")))
            .put(
                Artifact.ARTIFACT,
                new ArtifactFunction(
                    () -> true,
                    MetadataConsumerForMetrics.NO_OP,
                    SyscallCache.NO_CACHE,
                    null,
                    () -> {
                      throw new AssertionError("No remote source evaluation");
                    }))
            .buildOrThrow();
    PrecomputedValue.PATH_PACKAGE_LOCATOR.set(changes, locator.get());
    PrecomputedValue.STARLARK_SEMANTICS.set(
        changes,
        StarlarkSemantics.builder()
            .setBool(
                BuildLanguageOptions.INCOMPATIBLE_CHECK_EXTERNAL_REPO_SOURCE_DIR_PACKAGE_BOUNDARY,
                true)
            .build());
    var evaluator =
        new InMemoryMemoizingEvaluator(
            functions,
            changes,
            EvaluationProgressReceiver.NULL,
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            true,
            false);
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph unused) {
            return disk;
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph unused) {
            return disk;
          }
        });
    return evaluator;
  }

  private DiskBackedProcessableGraph disk(String name) throws IOException {
    return new DiskBackedProcessableGraph(
        temporary.getRoot().toPath().resolve(name),
        codec,
        new DiskBackedProcessableGraph.Limits(32L << 20, LIMIT, LIMIT));
  }

  private RootedPath path(String relative) {
    return RootedPath.toRootedPath(repositoryRoot, PathFragment.create(relative));
  }

  private static EvaluationContext context() {
    return EvaluationContext.newBuilder()
        .setParallelism(2)
        .setEventHandler(new StoredEventHandler())
        .build();
  }

  private static byte[] directoryDigest(
      InMemoryMemoizingEvaluator evaluator, EvaluationContext context, SourceArtifact tree)
      throws Exception {
    var result = evaluator.<SkyValue>evaluate(List.of(tree), context);
    assertThat(result.hasError()).isFalse();
    return ((FileArtifactValue) result.get(tree)).getDigest();
  }

  private static byte[] successRecord(String path) throws IOException {
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    out.writeInt(0x53575231);
    out.writeByte(2);
    out.writeByte(1);
    out.writeBoolean(false);
    byte[] encoded = path.getBytes(StandardCharsets.UTF_8);
    out.writeInt(encoded.length);
    out.write(encoded);
    out.writeBoolean(false);
    return bytes.toByteArray();
  }
}
