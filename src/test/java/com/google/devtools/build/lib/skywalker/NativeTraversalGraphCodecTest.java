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
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.actions.HasDigest;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.NestedSetOwnerScope;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.packages.BuildFileName;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.skyframe.ArtifactFunction.DirectoryArtifactTraversalRequest;
import com.google.devtools.build.lib.skyframe.RecursiveFilesystemTraversalValue.ResolvedFile;
import com.google.devtools.build.lib.skyframe.RecursiveFilesystemTraversalValue.ResolvedFileFactory;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skywalker.NativeActionGraphCodec;
import com.google.devtools.build.lib.skywalker.NativeArtifactGraphCodec;
import com.google.devtools.build.lib.skywalker.NativeGraphMetadataCodec;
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
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyValue;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Typed topology and real native source-directory traversal over cold graph rows. */
@RunWith(JUnit4.class)
public final class NativeTraversalGraphCodecTest {
  private static final int LIMIT = 65536;
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final InMemoryFileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
  private final Root root = Root.fromPath(fs.getPath("/workspace"));
  private final NativeTraversalGraphCodec codec =
      new NativeTraversalGraphCodec(
          new NativeArtifactGraphCodec(
              new NativeActionGraphCodec(
                  new NativeGraphMetadataCodec(fs, UUID.randomUUID(), LIMIT),
                  fs,
                  List.of(CoreOptions.class),
                  "ab".repeat(32),
                  new SerializationLimits(100000, 65536, 128, 65536, 100000, 8L << 20),
                  LIMIT),
              fs,
              LIMIT),
          LIMIT);

  @Test
  public void equalTraversalIdentityPreservesDistinctDiagnosticArtifacts() throws Exception {
    var first = DirectoryArtifactTraversalRequest.forGraph(path("tree"), true, source("first"));
    var second = DirectoryArtifactTraversalRequest.forGraph(path("tree"), true, source("second"));
    assertThat(first).isEqualTo(second);
    assertThat(codec.encodeKeyIdentity(first, LIMIT))
        .isEqualTo(codec.encodeKeyIdentity(second, LIMIT));
    assertThat(codec.encodeKey(first, LIMIT)).isNotEqualTo(codec.encodeKey(second, LIMIT));
    var restored =
        (DirectoryArtifactTraversalRequest) codec.decodeKey(codec.encodeKey(second, LIMIT));
    assertThat(restored).isEqualTo(first);
    assertThat(restored.graphDiagnosticArtifact().getExecPathString()).isEqualTo("second");
    assertThat(codec.encodeKeyIdentity(first, LIMIT))
        .isNotEqualTo(
            codec.encodeKeyIdentity(
                DirectoryArtifactTraversalRequest.forGraph(path("tree"), false, source("first")),
                LIMIT));
    assertThrows(IOException.class, () -> codec.decodeKey(codec.encodeKeyIdentity(first, LIMIT)));
  }

  @Test
  public void mixedHoistedLeavesDiamondAndDistinctEqualOccurrencesPreserveExactTopology()
      throws Exception {
    ResolvedFile equalLeft = file("equal");
    ResolvedFile equalRight = file("equal");
    assertThat(equalLeft).isEqualTo(equalRight);
    assertThat(equalLeft).isNotSameInstanceAs(equalRight);
    NestedSet<ResolvedFile> shared = set(file("shared-a"), file("shared-b"));
    NestedSet<ResolvedFile> left =
        NestedSetBuilder.<ResolvedFile>stableOrder()
            .addTransitive(shared)
            .add(equalLeft)
            .buildUnowned();
    NestedSet<ResolvedFile> right =
        NestedSetBuilder.<ResolvedFile>stableOrder()
            .addTransitive(shared)
            .add(equalRight)
            .add(file("right-only"))
            .buildUnowned();
    NestedSet<ResolvedFile> top =
        NestedSetBuilder.<ResolvedFile>stableOrder()
            .addTransitive(set(file("prefix")))
            .addTransitive(left)
            .addTransitive(set(file("middle")))
            .addTransitive(right)
            .addTransitive(set(file("suffix")))
            .buildUnowned();
    Object[] children = (Object[]) top.getChildren();
    assertThat(children).hasLength(5);
    assertThat(children[0]).isInstanceOf(ResolvedFile.class);
    assertThat(children[1]).isInstanceOf(Object[].class);
    assertThat(children[2]).isInstanceOf(ResolvedFile.class);
    RecursiveFilesystemTraversalValue value =
        RecursiveFilesystemTraversalValue.forGraph(Optional.of(equalLeft), top);
    RecursiveFilesystemTraversalValue restored = roundTrip(value);
    IdentityHashMap<Object, Object> identities =
        assertTopology(top.getChildren(), restored.getTransitiveFiles().getChildren());
    assertThat(restored.getResolvedRoot().get()).isSameInstanceAs(identities.get(equalLeft));
    assertThat(identities.get(equalLeft)).isNotSameInstanceAs(identities.get(equalRight));
    assertThat(restored.getTransitiveFiles().toList())
        .containsExactlyElementsIn(top.toList())
        .inOrder();
    assertThat(codec.encodeValue(restored, LIMIT)).isEqualTo(codec.encodeValue(value, LIMIT));
  }

  private static IdentityHashMap<Object, Object> assertTopology(Object original, Object restored) {
    IdentityHashMap<Object, Object> forward = new IdentityHashMap<>();
    IdentityHashMap<Object, Object> backward = new IdentityHashMap<>();
    ArrayDeque<Object[]> pending = new ArrayDeque<>();
    pending.add(new Object[] {original, restored});
    while (!pending.isEmpty()) {
      Object[] pair = pending.removeFirst();
      if (forward.containsKey(pair[0])) {
        assertThat(pair[1]).isSameInstanceAs(forward.get(pair[0]));
        continue;
      }
      assertThat(backward.containsKey(pair[1])).isFalse();
      forward.put(pair[0], pair[1]);
      backward.put(pair[1], pair[0]);
      if (pair[0] instanceof Object[] before) {
        assertThat(pair[1]).isInstanceOf(Object[].class);
        Object[] after = (Object[]) pair[1];
        assertThat(after).hasLength(before.length);
        for (int child = 0; child < before.length; child++) {
          pending.add(new Object[] {before[child], after[child]});
        }
      } else {
        assertThat(pair[1]).isEqualTo(pair[0]);
      }
    }
    return forward;
  }

  @Test
  public void repeatedPhysicalBranchOccurrenceFailsBeforePublishingUnreadableBytes()
      throws Exception {
    NestedSet<ResolvedFile> branch = set(file("shared-a"), file("shared-b"));
    NestedSet<ResolvedFile> carrier =
        NestedSetBuilder.<ResolvedFile>stableOrder()
            .addTransitive(branch)
            .add(file("carrier"))
            .buildUnowned();
    NestedSet<ResolvedFile> first = carrier.getNonLeaves().getFirst();
    NestedSet<ResolvedFile> second = carrier.getNonLeaves().getFirst();
    assertThat(first).isNotSameInstanceAs(second);
    assertThat(first.getChildren()).isSameInstanceAs(second.getChildren());
    NestedSet<ResolvedFile> repeated =
        NestedSetBuilder.<ResolvedFile>stableOrder()
            .addTransitive(first)
            .addTransitive(second)
            .addTransitive(set(file("third")))
            .buildUnowned();
    Object[] children = (Object[]) repeated.getChildren();
    assertThat(children).hasLength(3);
    assertThat(children[0]).isSameInstanceAs(children[1]);
    RecursiveFilesystemTraversalValue value =
        RecursiveFilesystemTraversalValue.forGraph(Optional.of(file("root")), repeated);
    assertThat(assertThrows(IOException.class, () -> codec.encodeValue(value, LIMIT)))
        .hasMessageThat()
        .contains("Repeated branch occurrence");
  }

  @Test
  public void nativeLeafKindsAndEmptyTraversalRoundTripWithoutFilesystemReads() throws Exception {
    List<ResolvedFile> leaves =
        List.of(
            file("regular"),
            ResolvedFileFactory.directory(path("empty-dir")),
            ResolvedFileFactory.symlinkToFile(
                path("target"),
                path("file-link"),
                PathFragment.create("../target"),
                new FileStateValue.RegularFileStateValueWithDigest(3, new byte[] {1, 2})),
            ResolvedFileFactory.symlinkToDirectory(
                path("target-dir"),
                path("directory-link"),
                PathFragment.create("/workspace/target-dir"),
                new HasDigest.ByteStringDigest(new byte[] {4, 5})),
            ResolvedFileFactory.danglingSymlink(path("dangling"), PathFragment.create("absent")));
    for (ResolvedFile leaf : leaves) {
      RecursiveFilesystemTraversalValue restored =
          roundTrip(RecursiveFilesystemTraversalValue.of(leaf));
      assertThat(restored.getResolvedRoot().get()).isEqualTo(leaf);
      assertThat(restored.getResolvedRoot().get())
          .isSameInstanceAs(restored.getTransitiveFiles().getChildren());
      assertThat(RecursiveFilesystemTraversalValue.graphFile(restored.getResolvedRoot().get()))
          .isEqualTo(RecursiveFilesystemTraversalValue.graphFile(leaf));
    }
    assertThat(roundTrip(RecursiveFilesystemTraversalValue.EMPTY))
        .isSameInstanceAs(RecursiveFilesystemTraversalValue.EMPTY);
  }

  @Test
  public void graphCeilingsAndOwnedNestedSetsFailExplicitly() throws Exception {
    NestedSet<ResolvedFile> nested = set(file("start-a"), file("start-b"));
    for (int i = 0; i < 1030; i++) {
      nested =
          NestedSetBuilder.<ResolvedFile>stableOrder()
              .addTransitive(nested)
              .add(file("depth-" + i))
              .buildUnowned();
    }
    RecursiveFilesystemTraversalValue deep =
        RecursiveFilesystemTraversalValue.forGraph(Optional.of(file("root")), nested);
    assertThat(assertThrows(IOException.class, () -> codec.encodeValue(deep, LIMIT)))
        .hasMessageThat()
        .contains("depth");
    try (var unused = NestedSetOwnerScope.enter("unsupported-owner")) {
      NestedSet<ResolvedFile> owned =
          NestedSetBuilder.<ResolvedFile>stableOrder().add(file("owned")).build();
      assertThrows(
          IOException.class,
          () ->
              codec.encodeValue(
                  RecursiveFilesystemTraversalValue.forGraph(Optional.of(file("root")), owned),
                  LIMIT));
    }
    assertThrows(
        IOException.class,
        () -> codec.encodeValue(RecursiveFilesystemTraversalValue.of(file("tiny")), 16));
  }

  @Test
  public void malformedDagAndPathRecordsFailClosed() throws Exception {
    byte[] empty = codec.encodeValue(RecursiveFilesystemTraversalValue.EMPTY, LIMIT);
    assertThrows(
        IOException.class, () -> codec.decodeValue(Arrays.copyOf(empty, empty.length - 1)));
    assertThrows(
        IOException.class, () -> codec.decodeValue(Arrays.copyOf(empty, empty.length + 1)));
    byte[] count = empty.clone();
    ByteBuffer.wrap(count).putInt(6, Integer.MAX_VALUE);
    assertThrows(IOException.class, () -> codec.decodeValue(count));
    byte[] arity = empty.clone();
    ByteBuffer.wrap(arity).putInt(11, 1);
    assertThrows(IOException.class, () -> codec.decodeValue(arity));
    byte[] badRoot = empty.clone();
    ByteBuffer.wrap(badRoot).putInt(badRoot.length - 8, 1);
    assertThrows(IOException.class, () -> codec.decodeValue(badRoot));
    byte[] cyclic =
        ByteBuffer.allocate(31)
            .put(empty, 0, 6)
            .putInt(1)
            .put((byte) 0)
            .putInt(2)
            .putInt(0)
            .putInt(0)
            .putInt(0)
            .putInt(-1)
            .array();
    assertThrows(IOException.class, () -> codec.decodeValue(cyclic));
    byte[] unreachable =
        ByteBuffer.allocate(28)
            .put(empty, 0, 6)
            .putInt(2)
            .put((byte) 0)
            .putInt(0)
            .put((byte) 0)
            .putInt(0)
            .putInt(0)
            .putInt(-1)
            .array();
    assertThrows(IOException.class, () -> codec.decodeValue(unreachable));
    byte[] dangling =
        codec.encodeValue(
            RecursiveFilesystemTraversalValue.of(
                ResolvedFileFactory.danglingSymlink(path("link"), PathFragment.create("target"))),
            LIMIT);
    // The last metadata byte precedes the two footer references. Its checksum must be recomputed
    // from the exact unresolved link, not accepted merely because its framing is valid.
    dangling[dangling.length - 9] ^= 1;
    assertThrows(IOException.class, () -> codec.decodeValue(dangling));
  }

  @Test(timeout = 60000)
  public void nativeDirectoryArtifactRestoresColdTraversalAndInvalidatesContentsAndMembership()
      throws Exception {
    root.asPath().getRelative("tree/empty").createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(root.asPath().getRelative("tree/file"), "first");
    root.asPath().getRelative("tree/link").createSymbolicLink(PathFragment.create("file"));
    var output = fs.getPath("/output");
    var buildFiles = ImmutableList.of(BuildFileName.BUILD_DOT_BAZEL, BuildFileName.BUILD);
    var locator =
        new AtomicReference<>(new PathPackageLocator(output, ImmutableList.of(root), buildFiles));
    var directories =
        new BlazeDirectories(
            new ServerDirectories(fs.getPath("/install"), output, output), root.asPath(), "bazel");
    var external =
        ExternalFilesHelper.createForTesting(
            locator,
            ExternalFilesHelper.ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS,
            directories);
    var calls = new AtomicInteger();
    var observed = new AtomicReference<WeakReference<SkyValue>>();
    var traversal =
        new RecursiveFilesystemTraversalFunction(
            SyscallCache.NO_CACHE, output.getRelative("external"));
    var artifact =
        new ArtifactFunction(
            () -> true,
            MetadataConsumerForMetrics.NO_OP,
            SyscallCache.NO_CACHE,
            null,
            () -> {
              throw new AssertionError("No remote source evaluation");
            });
    ImmutableMap<SkyFunctionName, SkyFunction> functions =
        ImmutableMap.<SkyFunctionName, SkyFunction>builder()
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
                (key, env) -> {
                  calls.incrementAndGet();
                  SkyValue value = traversal.compute(key, env);
                  if (value != null && observed.get() == null) {
                    observed.set(new WeakReference<>(value));
                  }
                  return value;
                })
            .put(Artifact.ARTIFACT, artifact)
            .buildOrThrow();
    var changes = new SequencedRecordingDifferencer();
    PrecomputedValue.PATH_PACKAGE_LOCATOR.set(changes, locator.get());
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
            temporary.getRoot().toPath().resolve("traversal.sqlite"),
            codec,
            new DiskBackedProcessableGraph.Limits(32L << 20, LIMIT, LIMIT))) {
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
      SourceArtifact tree = source("tree");
      byte[] original = directoryDigest(evaluator, context, tree);
      GcFinalization.awaitClear(observed.get());
      int beforeCold = calls.get();
      assertThat(directoryDigest(evaluator, context, tree)).isEqualTo(original);
      assertThat(calls.get()).isEqualTo(beforeCold);
      var request = DirectoryArtifactTraversalRequest.forGraph(path("tree"), true, tree);
      RecursiveFilesystemTraversalValue restored =
          (RecursiveFilesystemTraversalValue) disk.getIfPresent(request).getValue();
      assertThat(
              restored.getTransitiveFiles().toList().stream()
                  .map(file -> file.getNameInSymlinkTree().getPathString())
                  .toList())
          .containsExactly("tree/file", "tree/link", "tree/empty");
      FileSystemUtils.writeContentAsLatin1(root.asPath().getRelative("tree/file"), "replacement");
      changes.invalidate(List.of(path("tree/file")));
      byte[] changed = directoryDigest(evaluator, context, tree);
      assertThat(changed).isNotEqualTo(original);
      assertThat(calls.get()).isGreaterThan(beforeCold);
      FileSystemUtils.writeContentAsLatin1(root.asPath().getRelative("tree/added"), "new");
      changes.invalidate(List.of(DirectoryListingStateValue.key(path("tree"))));
      assertThat(directoryDigest(evaluator, context, tree)).isNotEqualTo(changed);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    }
  }

  private static byte[] directoryDigest(
      InMemoryMemoizingEvaluator evaluator, EvaluationContext context, SourceArtifact tree)
      throws Exception {
    var result = evaluator.<SkyValue>evaluate(List.of(tree), context);
    assertThat(result.hasError()).isFalse();
    return ((FileArtifactValue) result.get(tree)).getDigest();
  }

  private RecursiveFilesystemTraversalValue roundTrip(RecursiveFilesystemTraversalValue value)
      throws IOException {
    return (RecursiveFilesystemTraversalValue) codec.decodeValue(codec.encodeValue(value, LIMIT));
  }

  private RootedPath path(String relative) {
    return RootedPath.toRootedPath(root, PathFragment.create(relative));
  }

  private SourceArtifact source(String relative) {
    return new SourceArtifact(
        ArtifactRoot.asSourceRoot(root), PathFragment.create(relative), ArtifactOwner.NULL_OWNER);
  }

  private ResolvedFile file(String relative) {
    return ResolvedFileFactory.regularFile(
        path(relative), new FileStateValue.RegularFileStateValueWithDigest(3, new byte[] {1, 2}));
  }

  private static NestedSet<ResolvedFile> set(ResolvedFile... files) {
    return NestedSetBuilder.<ResolvedFile>stableOrder().addAll(Arrays.asList(files)).buildUnowned();
  }
}
