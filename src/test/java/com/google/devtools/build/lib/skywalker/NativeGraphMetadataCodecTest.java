// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.actions.FileValue;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.packages.BuildFileName;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.skyframe.DirectoryListingFunction;
import com.google.devtools.build.lib.skyframe.DirectoryListingStateFunction;
import com.google.devtools.build.lib.skyframe.DirectoryListingStateValue;
import com.google.devtools.build.lib.skyframe.DirectoryListingValue;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper;
import com.google.devtools.build.lib.skyframe.FileFunction;
import com.google.devtools.build.lib.skyframe.FileStateFunction;
import com.google.devtools.build.lib.skyframe.SkyFunctions;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.EmittedEventState;
import com.google.devtools.build.skyframe.ErrorTransienceValue;
import com.google.devtools.build.skyframe.EvaluationContext;
import com.google.devtools.build.skyframe.EvaluationProgressReceiver;
import com.google.devtools.build.skyframe.EventFilter;
import com.google.devtools.build.skyframe.GraphInconsistencyReceiver;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionException;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native filesystem identities/observations through actual memoizing evaluation and disk rows. */
@RunWith(JUnit4.class)
public final class NativeGraphMetadataCodecTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final InMemoryFileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
  private final UUID epoch = UUID.randomUUID();
  private final NativeGraphMetadataCodec codec = new NativeGraphMetadataCodec(fs, epoch, 65536);
  private final Root root = Root.fromPath(fs.getPath("/workspace"));

  @Test
  public void exactKeysPreserveFunctionRootAndPath() throws Exception {
    for (RootedPath path :
        List.of(
            RootedPath.toRootedPath(root, PathFragment.create("a/ß-文件")),
            RootedPath.toRootedPath(Root.absoluteRoot(fs), PathFragment.create("/a/b")))) {
      for (SkyKey key :
          List.of(
              FileStateValue.key(path), FileValue.key(path),
              DirectoryListingStateValue.key(path), DirectoryListingValue.key(path))) {
        SkyKey restored = codec.decodeKey(codec.encodeKey(key, 4096));
        assertThat(restored).isEqualTo(key);
        assertThat(restored.functionName()).isSameInstanceAs(key.functionName());
        assertThat(codec.encodeKey(restored, 4096)).isEqualTo(codec.encodeKey(key, 4096));
      }
    }
    assertThat(codec.decodeKey(codec.encodeKey(ErrorTransienceValue.KEY, 256)))
        .isSameInstanceAs(ErrorTransienceValue.KEY);
  }

  @Test
  public void fileMetadataPreservesAbsenceDigestProxyAndSymlinkWithoutReads() throws Exception {
    var proxy = new FileContentsProxy(101, 202, 303);
    for (FileStateValue value :
        List.of(
            FileStateValue.NONEXISTENT_FILE_STATE_NODE,
            FileStateValue.DIRECTORY_FILE_STATE_NODE,
            new FileStateValue.RegularFileStateValueWithDigest(17, new byte[] {3, 2, 1}),
            new FileStateValue.RegularFileStateValueWithContentsProxy(19, proxy),
            new FileStateValue.SpecialFileStateValue(proxy),
            new FileStateValue.SymlinkFileStateValue(PathFragment.create("../elsewhere")))) {
      FileStateValue restored = (FileStateValue) codec.decodeValue(codec.encodeValue(value, 4096));
      assertThat(restored).isEqualTo(value);
      assertThat(restored.getClass()).isSameInstanceAs(value.getClass());
      assertThat(restored.getValueFingerprint()).isEqualTo(value.getValueFingerprint());
    }
    assertThat(codec.decodeValue(codec.encodeValue(ErrorTransienceValue.INSTANCE, 256)))
        .isSameInstanceAs(ErrorTransienceValue.INSTANCE);
  }

  @Test
  public void directoryObservationsPreserveTypesOrderingAndResolvedRoot() throws Exception {
    DirectoryListingStateValue listing =
        DirectoryListingStateValue.create(
            List.of(
                new Dirent("z", Dirent.Type.SYMLINK),
                new Dirent("b", Dirent.Type.DIRECTORY),
                new Dirent("a", Dirent.Type.FILE)));
    for (SkyValue value :
        List.of(
            listing,
            new DirectoryListingValue.RegularDirectoryListingValue(listing),
            new DirectoryListingValue.DifferentRealPathDirectoryListingValue(
                RootedPath.toRootedPath(root, PathFragment.create("resolved")), listing))) {
      assertThat(codec.decodeValue(codec.encodeValue(value, 4096))).isEqualTo(value);
    }
  }

  @Test
  public void allNativeFileResolutionVariantsPreserveExactObservationAndType() throws Exception {
    RootedPath initial = RootedPath.toRootedPath(root, PathFragment.create("alias/input"));
    RootedPath resolved = RootedPath.toRootedPath(root, PathFragment.create("real/input"));
    var chain = ImmutableList.of(initial, resolved);
    var pathToCycle = ImmutableList.of(initial);
    var cycle = ImmutableList.of(initial, resolved, initial);
    var link = PathFragment.create("../real/input");
    var file = new FileStateValue.RegularFileStateValueWithDigest(4, new byte[] {1, 2, 3, 4});
    var directory = FileStateValue.DIRECTORY_FILE_STATE_NODE;
    for (FileValue value :
        List.of(
            new FileValue.DifferentRealPathFileValueWithoutStoredChain(resolved, file),
            new FileValue.SymlinkFileValueWithoutStoredChain(resolved, file, link),
            new FileValue.DifferentRealPathFileValueWithStoredChain(resolved, directory, chain),
            new FileValue.SymlinkFileValueWithStoredChain(resolved, directory, chain, link),
            new FileValue.DifferentRealPathFileValueWithUnboundedAncestorExpansion(
                resolved, directory, chain, pathToCycle, cycle),
            new FileValue.SymlinkFileValueWithUnboundedAncestorExpansion(
                resolved, directory, chain, link, pathToCycle, cycle))) {
      byte[] bytes = codec.encodeValue(value, 4096);
      FileValue restored = (FileValue) codec.decodeValue(bytes);
      assertThat(restored.getClass()).isSameInstanceAs(value.getClass());
      assertThat(restored).isEqualTo(value);
      assertThat(restored.realRootedPath(initial)).isEqualTo(resolved);
      assertThat(restored.realFileStateValue()).isEqualTo(value.realFileStateValue());
      assertThat(restored.isSymlink()).isEqualTo(value.isSymlink());
      assertThat(restored.pathToUnboundedAncestorSymlinkExpansionChain())
          .isEqualTo(value.pathToUnboundedAncestorSymlinkExpansionChain());
      assertThat(restored.unboundedAncestorSymlinkExpansionChain())
          .isEqualTo(value.unboundedAncestorSymlinkExpansionChain());
      if (value.isDirectory()) {
        assertThat(restored.logicalChainDuringResolution(initial)).isEqualTo(chain);
      } else {
        assertThrows(
            IllegalStateException.class, () -> restored.logicalChainDuringResolution(initial));
      }
      if (value.isSymlink()) {
        assertThat(restored.getUnresolvedLinkTarget()).isEqualTo(link);
      }
      assertThat(codec.encodeValue(restored, 4096)).isEqualTo(bytes);
      assertThrows(IOException.class, () -> codec.encodeValue(value, bytes.length - 1));
      for (int length = 0; length < bytes.length; length++) {
        byte[] truncated = Arrays.copyOf(bytes, length);
        assertThrows(IOException.class, () -> codec.decodeValue(truncated));
      }
    }
    var unresolved =
        new FileValue.SymlinkFileValueWithoutStoredChain(
            resolved, new FileStateValue.SymlinkFileStateValue(link), link);
    assertThrows(IOException.class, () -> codec.encodeValue(unresolved, 4096));
    var unknown = new FileValue.DifferentRealPathFileValueWithoutStoredChain(resolved, file) {};
    assertThrows(IOException.class, () -> codec.encodeValue(unknown, 4096));
  }

  @Test
  public void nativeFileFunctionsResolveAndInvalidateSymlinksWithColdGraphRows() throws Exception {
    root.asPath().getRelative("real").createDirectoryAndParents();
    root.asPath().getRelative("other").createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(root.asPath().getRelative("real/input"), "old");
    FileSystemUtils.writeContentAsLatin1(root.asPath().getRelative("other/input"), "replacement");
    root.asPath().getRelative("alias").createSymbolicLink(PathFragment.create("real"));
    root.asPath().getRelative("link").createSymbolicLink(PathFragment.create("real/input"));
    var output = fs.getPath("/output");
    var locator =
        new AtomicReference<>(
            new PathPackageLocator(
                output,
                ImmutableList.of(root),
                ImmutableList.of(BuildFileName.BUILD_DOT_BAZEL, BuildFileName.BUILD)));
    var directories =
        new BlazeDirectories(
            new ServerDirectories(fs.getPath("/install"), output, output), root.asPath(), "bazel");
    var external =
        ExternalFilesHelper.createForTesting(
            locator,
            ExternalFilesHelper.ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS,
            directories);
    var stateFunction = new FileStateFunction(() -> null, SyscallCache.NO_CACHE, external);
    var fileFunction = new FileFunction(locator, directories);
    var directoryFunction = new DirectoryListingFunction();
    var directoryState = new DirectoryListingStateFunction(external, SyscallCache.NO_CACHE);
    var calls = new AtomicInteger();
    var observed = new AtomicReference<WeakReference<SkyValue>>();
    RootedPath alias = RootedPath.toRootedPath(root, PathFragment.create("alias"));
    RootedPath aliasInput = RootedPath.toRootedPath(root, PathFragment.create("alias/input"));
    RootedPath realInput = RootedPath.toRootedPath(root, PathFragment.create("real/input"));
    RootedPath link = RootedPath.toRootedPath(root, PathFragment.create("link"));
    SkyKey aliasKey = FileValue.key(aliasInput);
    SkyKey linkKey = FileValue.key(link);
    SkyKey listingKey = DirectoryListingValue.key(alias);
    var functions =
        ImmutableMap.<com.google.devtools.build.skyframe.SkyFunctionName, SkyFunction>builder()
            .put(alias.functionName(), stateFunction)
            .put(
                SkyFunctions.FILE,
                (key, env) -> {
                  calls.incrementAndGet();
                  FileValue value = fileFunction.compute(key, env);
                  if (key.equals(aliasKey) && value != null && observed.get() == null) {
                    observed.set(new WeakReference<>(value));
                  }
                  return value;
                })
            .put(SkyFunctions.DIRECTORY_LISTING, directoryFunction)
            .put(SkyFunctions.DIRECTORY_LISTING_STATE, directoryState)
            .buildOrThrow();
    var changes = new SequencedRecordingDifferencer();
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
    try (var disk =
        new DiskBackedProcessableGraph(
            temporary.getRoot().toPath().resolve("functions.sqlite"),
            codec,
            new DiskBackedProcessableGraph.Limits(8L << 20, 65536, 4096))) {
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
      var context =
          EvaluationContext.newBuilder()
              .setParallelism(2)
              .setEventHandler(new StoredEventHandler())
              .build();
      assertFile(evaluator, context, aliasKey, realInput, 3, false);
      assertFile(evaluator, context, linkKey, realInput, 3, true);
      assertListing(evaluator, context, listingKey, "input");
      GcFinalization.awaitClear(observed.get());
      int firstCalls = calls.get();
      assertFile(evaluator, context, aliasKey, realInput, 3, false);
      assertFile(evaluator, context, linkKey, realInput, 3, true);
      assertListing(evaluator, context, listingKey, "input");
      assertThat(calls.get()).isEqualTo(firstCalls);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);

      alias.asPath().delete();
      alias.asPath().createSymbolicLink(PathFragment.create("other"));
      FileSystemUtils.writeContentAsLatin1(realInput.asPath(), "changed");
      FileSystemUtils.writeContentAsLatin1(root.asPath().getRelative("other/added"), "new");
      changes.invalidate(List.of(alias, realInput));
      assertFile(
          evaluator,
          context,
          aliasKey,
          RootedPath.toRootedPath(root, PathFragment.create("other/input")),
          11,
          false);
      assertFile(evaluator, context, linkKey, realInput, 7, true);
      assertListing(evaluator, context, listingKey, "added", "input");
      assertThat(calls.get()).isGreaterThan(firstCalls);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    }
  }

  private static void assertFile(
      InMemoryMemoizingEvaluator evaluator,
      EvaluationContext context,
      SkyKey key,
      RootedPath real,
      long size,
      boolean symlink)
      throws Exception {
    var result = evaluator.<FileValue>evaluate(List.of(key), context);
    assertThat(result.hasError()).isFalse();
    FileValue value = result.get(key);
    assertThat(value.realRootedPath((RootedPath) key.argument())).isEqualTo(real);
    assertThat(value.getSize()).isEqualTo(size);
    assertThat(value.isSymlink()).isEqualTo(symlink);
  }

  @Test
  public void versionIdentityPreservesNativeOrdering() throws Exception {
    for (Version version :
        List.of(
            Version.minimal(),
            Version.constant(),
            IntVersion.of(-1),
            IntVersion.of(Long.MAX_VALUE))) {
      Version restored = codec.decodeVersion(codec.encodeVersion(version, 256));
      assertThat(restored).isEqualTo(version);
      assertThat(restored.atMost(version)).isTrue();
      assertThat(version.atMost(restored)).isTrue();
    }
  }

  @Test
  public void rejectsForeignEpochFilesystemKindOversizeAndDamagedRecords() throws Exception {
    RootedPath key = RootedPath.toRootedPath(root, PathFragment.create("input"));
    byte[] encoded = codec.encodeKey(key, 4096);
    assertThrows(
        IOException.class,
        () -> new NativeGraphMetadataCodec(fs, UUID.randomUUID(), 65536).decodeKey(encoded));
    assertThrows(IOException.class, () -> codec.decodeValue(encoded));
    assertThrows(IOException.class, () -> codec.encodeKey(key, 22));
    assertThrows(
        IOException.class, () -> codec.decodeKey(Arrays.copyOf(encoded, encoded.length + 1)));
    for (int length = 0; length < encoded.length; length++) {
      byte[] truncated = Arrays.copyOf(encoded, length);
      assertThrows(IOException.class, () -> codec.decodeKey(truncated));
    }
    var foreign = new InMemoryFileSystem(DigestHashFunction.SHA256);
    assertThrows(
        IOException.class,
        () ->
            codec.encodeKey(
                RootedPath.toRootedPath(Root.absoluteRoot(foreign), PathFragment.create("/input")),
                4096));
    assertThrows(IOException.class, () -> codec.encodeValue(new SkyValue() {}, 4096));
    var huge = new FileStateValue.RegularFileStateValueWithDigest(0, new byte[4096]);
    assertThrows(IOException.class, () -> codec.encodeValue(huge, 256));
    var bad = new FileStateValue.RegularFileStateValueWithDigest(-1, new byte[1]);
    assertThrows(IOException.class, () -> codec.encodeValue(bad, 256));
  }

  @Test
  public void nativeMetadataDiamondRestoresWithoutEvaluationAndInvalidatesAfterChanges()
      throws Exception {
    root.asPath().createDirectoryAndParents();
    RootedPath input = RootedPath.toRootedPath(root, PathFragment.create("input"));
    RootedPath directory = RootedPath.toRootedPath(root, PathFragment.EMPTY_FRAGMENT);
    FileSystemUtils.writeContentAsLatin1(input.asPath(), "before");
    SkyKey file = FileValue.key(input);
    SkyKey listing = DirectoryListingStateValue.key(directory);
    SkyKey target = DirectoryListingValue.key(directory);
    var fileComputes = new AtomicInteger();
    var listingComputes = new AtomicInteger();
    var targetComputes = new AtomicInteger();
    var original = new AtomicReference<WeakReference<SkyValue>>();
    var functions =
        ImmutableMap.<com.google.devtools.build.skyframe.SkyFunctionName, SkyFunction>builder()
            .put(
                input.functionName(),
                (key, env) -> {
                  try {
                    SkyValue value =
                        FileStateValue.create((RootedPath) key, SyscallCache.NO_CACHE, null);
                    if (fileComputes.incrementAndGet() == 1) {
                      original.set(new WeakReference<>(value));
                    }
                    return value;
                  } catch (IOException e) {
                    throw new MetadataFailure(e);
                  }
                })
            .put(SkyFunctions.FILE, (key, env) -> env.getValue(input))
            .put(
                SkyFunctions.DIRECTORY_LISTING_STATE,
                (key, env) -> {
                  if (env.getValue(input) == null) {
                    return null;
                  }
                  try {
                    listingComputes.incrementAndGet();
                    return DirectoryListingStateValue.create(
                        directory
                            .asPath()
                            .readdir(com.google.devtools.build.lib.vfs.Symlinks.NOFOLLOW));
                  } catch (IOException e) {
                    throw new MetadataFailure(e);
                  }
                })
            .put(
                SkyFunctions.DIRECTORY_LISTING,
                (key, env) -> {
                  var dependencies = env.getValuesAndExceptions(List.of(file, listing));
                  if (env.valuesMissing()) {
                    return null;
                  }
                  targetComputes.incrementAndGet();
                  return new DirectoryListingValue.RegularDirectoryListingValue(
                      (DirectoryListingStateValue) dependencies.get(listing));
                })
            .buildOrThrow();
    var path = temporary.getRoot().toPath().resolve("native-graph.sqlite");
    var limits = new DiskBackedProcessableGraph.Limits(8L << 20, 65536, 4096);
    try (var disk = new DiskBackedProcessableGraph(path, codec, limits)) {
      var changes = new SequencedRecordingDifferencer();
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
      var context =
          EvaluationContext.newBuilder()
              .setParallelism(2)
              .setEventHandler(new StoredEventHandler())
              .build();
      assertListing(evaluator, context, target, "input");
      GcFinalization.awaitClear(original.get());
      assertListing(evaluator, context, target, "input");
      assertThat(fileComputes.get()).isEqualTo(1);
      assertThat(listingComputes.get()).isEqualTo(1);
      assertThat(targetComputes.get()).isEqualTo(1);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
      assertThat(disk.getIfPresent(input).getReverseDepsForDoneEntry())
          .containsExactly(file, listing);

      FileSystemUtils.writeContentAsLatin1(input.asPath(), "changed contents");
      FileSystemUtils.writeContentAsLatin1(root.asPath().getRelative("added"), "new");
      changes.invalidate(List.of(input, listing));
      assertListing(evaluator, context, target, "added", "input");
      assertThat(fileComputes.get()).isEqualTo(2);
      assertThat(listingComputes.get()).isEqualTo(2);
      assertThat(targetComputes.get()).isEqualTo(2);
      input.asPath().delete();
      changes.invalidate(List.of(input, listing));
      assertListing(evaluator, context, target, "added");
      assertThat(disk.getIfPresent(input).getValue())
          .isSameInstanceAs(FileStateValue.NONEXISTENT_FILE_STATE_NODE);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    }
    // Reconstruction returns the recorded absent observation, not the current filesystem state.
    FileSystemUtils.writeContentAsLatin1(input.asPath(), "new but not invalidated");
    try (var reopened =
        new DiskBackedProcessableGraph(
            path, new NativeGraphMetadataCodec(fs, epoch, 65536), limits)) {
      assertThat(reopened.getIfPresent(input).getValue())
          .isSameInstanceAs(FileStateValue.NONEXISTENT_FILE_STATE_NODE);
      assertThat(reopened.getIfPresent(target).getDirectDeps()).containsExactly(file, listing);
      assertThat(reopened.getIfPresent(input).getReverseDepsForDoneEntry())
          .containsExactly(file, listing);
      assertThat(fileComputes.get()).isEqualTo(3);
    }
  }

  private static void assertListing(
      InMemoryMemoizingEvaluator evaluator,
      EvaluationContext context,
      SkyKey target,
      String... expected)
      throws Exception {
    var result = evaluator.<DirectoryListingValue>evaluate(List.of(target), context);
    assertThat(result.hasError()).isFalse();
    assertThat(result.get(target).getDirents().stream().map(Dirent::getName).toList())
        .containsExactlyElementsIn(List.of(expected))
        .inOrder();
  }

  private static final class MetadataFailure extends SkyFunctionException {
    MetadataFailure(IOException cause) {
      super(cause, Transience.PERSISTENT);
    }
  }
}
