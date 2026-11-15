// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.FilesetArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FilesetOutputTree;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.skyframe.rewinding.ActionRewindStrategy;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SkyWalkerRunfilesShapeSurveyTest {
  private static final SkyWalkerRunfilesShapeSurvey.SurveyLimits LIMITS =
      SkyWalkerRunfilesShapeSurvey.LIMITS;
  private static final long RESERVED_WORKSPACE_BYTES =
      SkyWalkerRunfilesShapeSurvey.RESERVED_WORKSPACE_BYTES;
  private static final Artifact OUTPUT =
      new SourceArtifact(
          ArtifactRoot.asSourceRoot(
              Root.fromPath(new InMemoryFileSystem(DigestHashFunction.SHA256).getPath("/output"))),
          PathFragment.create("result.runfiles"),
          ArtifactOwner.NULL_OWNER);

  private record Shape(RunfilesArtifactValue rich, Object[] children) {}

  private static Shape shape(
      int files, int depth, Function<ImmutableList<Artifact>, Object[]> factory) throws Exception {
    var scratch = new Scratch();
    var root = ArtifactRoot.asSourceRoot(Root.fromPath(scratch.resolve("/source")));
    var artifacts = ImmutableList.<Artifact>builder();
    var metadata = ImmutableList.<FileArtifactValue>builder();
    for (int i = 0; i < files; i++) {
      artifacts.add(
          new SourceArtifact(root, PathFragment.create("pkg/file" + i), ArtifactOwner.NULL_OWNER));
      metadata.add(FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1));
    }
    var inputs = artifacts.build();
    Object[] children = factory.apply(inputs);
    var nested =
        NestedSet.<Artifact>forDeserialization(Order.STABLE_ORDER, depth, children, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                nested,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                nested));
    return new Shape(
        new RunfilesArtifactValue(
            new RunfilesTreeImpl(PathFragment.create("out/result.runfiles"), runfiles),
            inputs,
            metadata.build(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of()),
        children);
  }

  private static Object[] chain(ImmutableList<Artifact> files, int depth) {
    Object[] children = files.toArray();
    for (int i = 1; i < depth; i++) {
      children = new Object[] {children, files.getFirst()};
    }
    return children;
  }

  private static ActionLookupData key(String label) {
    ActionLookupKey owner = mock(ActionLookupKey.class);
    when(owner.getLabel()).thenReturn(Label.parseCanonicalUnchecked(label));
    when(owner.functionName()).thenReturn(SkyFunctionName.FOR_TESTING);
    return ActionLookupData.create(owner, 0);
  }

  private static ActionExecutionValue value(RunfilesArtifactValue rich) {
    return ActionExecutionValue.create(
        ImmutableMap.of(OUTPUT, FileArtifactValue.RUNFILES_TREE_MARKER),
        ImmutableMap.of(),
        rich,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private static RunfilesArtifactValue emptyRich(RunfilesTreeImpl tree) {
    return new RunfilesArtifactValue(
        tree,
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of());
  }

  private static JsonObject json(Event event) {
    assertThat(event.getMessage()).startsWith(SkyWalkerRunfilesShapeSurvey.PREFIX);
    assertThat(event.getMessage().length()).isAtMost(LIMITS.recordCharacters());
    return JsonParser.parseString(
            event.getMessage().substring(SkyWalkerRunfilesShapeSurvey.PREFIX.length()))
        .getAsJsonObject();
  }

  private static SkyWalkerRunfilesShapeSurvey.SurveyLimits limits(
      int objects, int edges, int depth, int entries, int paths, int classes) {
    return new SkyWalkerRunfilesShapeSurvey.SurveyLimits(
        objects,
        edges,
        depth,
        entries,
        paths,
        classes,
        LIMITS.recordCharacters(),
        LIMITS.workspaceBytes());
  }

  @Test
  public void defaultOffDoesNotAllocateOrInstallAnObserver() {
    EventHandler reporter = mock(EventHandler.class);
    var budget = new ByteBudget(1);
    assertThat(SkyWalkerRunfilesShapeSurvey.create(false, reporter, budget)).isNull();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    verifyNoInteractions(reporter);
  }

  @Test
  public void twoThousandFilesAndDepthFiftyEightHaveCompleteMetadataAndActualDepth()
      throws Exception {
    var shape = shape(2000, 59, files -> chain(files, 58));
    var result = SkyWalkerRunfilesShapeSurvey.inspect(shape.rich(), LIMITS);
    assertThat(result.complete()).isTrue();
    assertThat(result.filesTotal()).isEqualTo(2000);
    assertThat(result.filesVisited()).isEqualTo(2000);
    assertThat(result.maximumDepth()).isEqualTo(62);
    assertThat(result.maximumArrayWidth()).isEqualTo(2000);
    assertThat(
            result.classes().stream()
                .mapToInt(SkyWalkerRunfilesShapeSurvey.ClassCount::metadataEntries)
                .sum())
        .isEqualTo(2000);
    var metadata =
        result.classes().stream().filter(c -> c.metadataEntries() != 0).findFirst().orElseThrow();
    assertThat(metadata.uniqueObjects()).isEqualTo(2000);
    assertThat(metadata.metadataEntries()).isEqualTo(2000);
    assertThat(result.uniqueObjects()).isAtLeast(4000);
  }

  @Test
  public void sharedSubgraphHeightIncludesLaterDeeperAliasInsteadOfFirstVisitDepth()
      throws Exception {
    var shape =
        shape(
            2,
            7,
            files -> {
              Object[] shared = chain(files, 4);
              return new Object[] {shared, new Object[] {shared, files.getFirst()}};
            });
    var result = SkyWalkerRunfilesShapeSurvey.inspect(shape.rich(), LIMITS);
    assertThat(result.complete()).isTrue();
    assertThat(result.maximumDepth()).isEqualTo(10);
    var bounded =
        SkyWalkerRunfilesShapeSurvey.inspect(
            shape.rich(), limits(16384, 131072, 9, 8192, 2 << 20, 64));
    assertThat(bounded.complete()).isFalse();
    assertThat(bounded.stop()).isEqualTo("depth");
    var both =
        SkyWalkerRunfilesShapeSurvey.inspect(shape.rich(), limits(16384, 131072, 9, 8192, 4, 64));
    assertThat(both.pathsComplete()).isFalse();
    assertThat(both.maximumDepth()).isEqualTo(10);
    assertThat(both.stop()).isEqualTo("depth");
  }

  @Test
  public void equalDistinctArraysAndMetadataStayDistinctWhileEveryAliasEdgeIsCharged()
      throws Exception {
    var shared =
        shape(
            2,
            4,
            files -> {
              Object[] child = files.toArray();
              return new Object[] {child, child};
            });
    var distinct = shape(2, 4, files -> new Object[] {files.toArray(), files.toArray()});
    var first = SkyWalkerRunfilesShapeSurvey.inspect(shared.rich(), LIMITS);
    var second = SkyWalkerRunfilesShapeSurvey.inspect(distinct.rich(), LIMITS);
    assertThat(first.complete()).isTrue();
    assertThat(second.complete()).isTrue();
    assertThat(second.uniqueObjects()).isEqualTo(first.uniqueObjects() + 1);
    assertThat(second.examinedEdges()).isEqualTo(first.examinedEdges() + 2);
    var limited =
        SkyWalkerRunfilesShapeSurvey.inspect(
            shared.rich(), limits(16384, first.examinedEdges() - 1, 256, 8192, 2 << 20, 64));
    assertThat(limited.stop()).isEqualTo("edges");
    assertThat(limited.examinedEdges()).isEqualTo(first.examinedEdges() - 1);
  }

  @Test
  public void objectEntryAndClassQuotasReportPartialEvidenceWithoutAdmissionChanges()
      throws Exception {
    var shape = shape(12, 2, ImmutableList::toArray);
    var nodes =
        SkyWalkerRunfilesShapeSurvey.inspect(
            shape.rich(), limits(4, 131072, 256, 8192, 2 << 20, 64));
    assertThat(nodes.uniqueObjects()).isEqualTo(4);
    assertThat(nodes.stop()).isEqualTo("objects");
    assertThat(nodes.topologyComplete()).isFalse();
    var entries =
        SkyWalkerRunfilesShapeSurvey.inspect(
            shape.rich(), limits(16384, 131072, 256, 9, 2 << 20, 64));
    assertThat(entries.filesTotal()).isEqualTo(12);
    assertThat(entries.filesVisited()).isEqualTo(9);
    assertThat(entries.entryCensusComplete()).isFalse();
    assertThat(entries.stop()).isEqualTo("entries");
    var classes =
        SkyWalkerRunfilesShapeSurvey.inspect(
            shape.rich(), limits(16384, 131072, 256, 8192, 2 << 20, 1));
    assertThat(classes.entryCensusComplete()).isTrue();
    assertThat(classes.classCensusComplete()).isFalse();
    assertThat(classes.classes()).hasSize(1);
    assertThat(LIMITS.objects()).isEqualTo(16384);
  }

  @Test
  public void pathCharacterQuotaDoesNotStopCompleteClassEnumerationOrPrintPaths() throws Exception {
    var shape = shape(12, 2, ImmutableList::toArray);
    var result =
        SkyWalkerRunfilesShapeSurvey.inspect(shape.rich(), limits(16384, 131072, 256, 8192, 4, 64));
    assertThat(result.entryCensusComplete()).isTrue();
    assertThat(result.classCensusComplete()).isTrue();
    assertThat(result.pathsComplete()).isFalse();
    assertThat(result.pathCharacters()).isAtMost(4);
    assertThat(result.maximumPathCharacters()).isAtLeast("out/result.runfiles".length());
    assertThat(result.stop()).isEqualTo("path_characters");
  }

  @Test
  public void unknownMetadataAfterEighthEntryIsCountedWithoutInvokingAnyGetter() throws Exception {
    var shape = shape(12, 2, ImmutableList::toArray);
    var original = shape.rich().serializationData();
    var unknown = mock(FileArtifactValue.class);
    var metadata = new ArrayList<>(original.fileValues());
    metadata.set(11, unknown);
    var rich =
        new RunfilesArtifactValue(
            original.runfilesTree(),
            original.files(),
            ImmutableList.copyOf(metadata),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    clearInvocations(unknown);
    var result = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    verifyNoInteractions(unknown);
    assertThat(result.entryCensusComplete()).isTrue();
    assertThat(result.filesVisited()).isEqualTo(12);
    assertThat(
            result.classes().stream()
                .filter(c -> c.name().equals(unknown.getClass().getName()))
                .findFirst()
                .orElseThrow()
                .metadataEntries())
        .isEqualTo(1);
    assertThat(result.opaqueBoundaries()).isEqualTo(1);
    assertThat(result.complete()).isFalse();
  }

  @Test
  public void treesAndFilesetsHaveCompleteOuterClassCountsButExplicitOpaqueContents()
      throws Exception {
    var data = shape(2, 2, ImmutableList::toArray).rich().serializationData();
    var root =
        ArtifactRoot.asDerivedRoot(
            new Scratch().resolve("/exec"), ArtifactRoot.RootType.OUTPUT, "out");
    var key = key("//p:groups");
    var tree = TreeArtifact.create(root, PathFragment.create("out/tree"), key.getActionLookupKey());
    tree.setGeneratingActionKey(key);
    var fileset =
        FilesetArtifact.create(root, PathFragment.create("out/fileset"), key.getActionLookupKey());
    fileset.setGeneratingActionKey(key);
    var rich =
        new RunfilesArtifactValue(
            data.runfilesTree(),
            data.files(),
            data.fileValues(),
            ImmutableList.of(tree),
            ImmutableList.of(TreeArtifactValue.empty()),
            ImmutableList.of(fileset),
            ImmutableList.of(FilesetOutputTree.EMPTY));
    var result = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    assertThat(result.entryCensusComplete()).isTrue();
    assertThat(result.filesVisited()).isEqualTo(2);
    assertThat(result.treesVisited()).isEqualTo(1);
    assertThat(result.filesetsVisited()).isEqualTo(1);
    assertThat(
            result.classes().stream()
                .mapToInt(SkyWalkerRunfilesShapeSurvey.ClassCount::metadataEntries)
                .sum())
        .isEqualTo(4);
    assertThat(result.opaqueBoundaries()).isEqualTo(2);
    assertThat(result.topologyComplete()).isFalse();
    assertThat(result.pathsComplete()).isFalse();
    result = SkyWalkerRunfilesShapeSurvey.inspect(rich, limits(16384, 131072, 256, 3, 2 << 20, 64));
    assertThat(result.treesVisited()).isEqualTo(1);
    assertThat(result.filesetsVisited()).isEqualTo(0);
    assertThat(result.stop()).isEqualTo("entries");
  }

  @Test
  public void customTreeAndEmptyFileSupplierNeverRunDuringSurvey() throws Exception {
    var calls = new AtomicInteger();
    var tree =
        new RunfilesTreeImpl(PathFragment.create("out/custom.runfiles"), Runfiles.EMPTY) {
          @Override
          public java.util.SortedMap<PathFragment, Artifact> getMapping() {
            calls.incrementAndGet();
            return super.getMapping();
          }

          @Override
          public SerializationData serializationData() {
            throw new AssertionError("foreign accessor");
          }
        };
    var rich = emptyRich(tree);
    calls.set(0);
    var result = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    assertThat(calls.get()).isEqualTo(0);
    assertThat(result.opaqueBoundaries()).isEqualTo(1);
    var supplier =
        new Runfiles.EmptyFilesSupplier() {
          @Override
          public Iterable<PathFragment> getExtraPaths(Set<PathFragment> paths) {
            calls.incrementAndGet();
            return ImmutableList.of();
          }

          @Override
          public void fingerprint(Fingerprint fingerprint) {
            throw new AssertionError("foreign fingerprint");
          }
        };
    var runfiles = new Runfiles.Builder("workspace").setEmptyFilesSupplier(supplier).build();
    rich = emptyRich(new RunfilesTreeImpl(PathFragment.create("out/custom.runfiles"), runfiles));
    calls.set(0);
    result = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    assertThat(calls.get()).isEqualTo(0);
    assertThat(result.customSuppliers()).isEqualTo(1);
    assertThat(result.topologyComplete()).isFalse();
  }

  @Test
  public void resolvedRegularDelegateAddsExactlyOneChargedNodeAndEdge() throws Exception {
    var original = shape(2, 2, ImmutableList::toArray).rich();
    var metadata = original.serializationData().fileValues();
    var resolved =
        FileArtifactValue.createFromExistingWithResolvedPath(
            metadata.get(0), PathFragment.create("/real/resolved/path"));
    var rich = withMetadata(original, ImmutableList.of(resolved, metadata.get(1)));
    var before = SkyWalkerRunfilesShapeSurvey.inspect(original, LIMITS);
    var after = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    assertThat(after.complete()).isTrue();
    assertThat(after.opaqueBoundaries()).isEqualTo(0);
    assertThat(after.uniqueObjects()).isEqualTo(before.uniqueObjects() + 1);
    assertThat(after.examinedEdges()).isEqualTo(before.examinedEdges() + 1);
    assertThat(after.filesVisited()).isEqualTo(2);
    assertThat(after.classes().stream().mapToInt(c -> c.metadataEntries()).sum()).isEqualTo(2);
    assertThat(after.classes().stream().mapToInt(c -> c.uniqueObjects()).sum())
        .isEqualTo(after.uniqueObjects());

    var bounded =
        SkyWalkerRunfilesShapeSurvey.inspect(
            rich, limits(16384, after.examinedEdges() - 1, 256, 8192, 2 << 20, 64));
    assertThat(bounded.complete()).isFalse();
    assertThat(bounded.stop()).isEqualTo("edges");
    assertThat(bounded.examinedEdges()).isEqualTo(after.examinedEdges() - 1);
  }

  private static RunfilesArtifactValue withMetadata(
      RunfilesArtifactValue original, ImmutableList<FileArtifactValue> metadata) {
    var data = original.serializationData();
    return new RunfilesArtifactValue(
        data.runfilesTree(),
        data.files(),
        metadata,
        data.trees(),
        data.treeValues(),
        data.filesets(),
        data.filesetValues());
  }

  @Test
  public void resolvedDelegatesPreserveSharedAndEqualButDistinctCensusIdentities()
      throws Exception {
    var original = shape(2, 2, ImmutableList::toArray).rich();
    var first = FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1);
    var equal = FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1);
    var path = PathFragment.create("/shared/file");
    var wrapped = FileArtifactValue.createFromExistingWithResolvedPath(first, path);
    var shared =
        withMetadata(
            original,
            ImmutableList.of(
                wrapped, FileArtifactValue.createFromExistingWithResolvedPath(first, path)));
    var distinct =
        withMetadata(
            original,
            ImmutableList.of(
                wrapped, FileArtifactValue.createFromExistingWithResolvedPath(equal, path)));
    var sharedResult = SkyWalkerRunfilesShapeSurvey.inspect(shared, LIMITS);
    var distinctResult = SkyWalkerRunfilesShapeSurvey.inspect(distinct, LIMITS);
    assertThat(sharedResult.complete()).isTrue();
    assertThat(distinctResult.complete()).isTrue();
    assertThat(distinctResult.uniqueObjects()).isEqualTo(sharedResult.uniqueObjects() + 1);
    assertThat(distinctResult.examinedEdges()).isEqualTo(sharedResult.examinedEdges());
    assertThat(sharedResult.filesVisited()).isEqualTo(2);
    var repeated =
        SkyWalkerRunfilesShapeSurvey.inspect(
            withMetadata(original, ImmutableList.of(wrapped, wrapped)), LIMITS);
    assertThat(repeated.uniqueObjects()).isEqualTo(sharedResult.uniqueObjects() - 1);
    assertThat(repeated.examinedEdges()).isEqualTo(sharedResult.examinedEdges() - 1);
    assertThat(repeated.filesVisited()).isEqualTo(2);
  }

  @Test
  public void resolvedDelegateUsesDepthBudgetAndNativeNestedWrappersStayFlattened()
      throws Exception {
    var original = shape(2, 2, ImmutableList::toArray).rich();
    var metadata = original.serializationData().fileValues();
    var path = PathFragment.create("/real/file");
    FileArtifactValue nested = metadata.get(0);
    for (int i = 0; i < 100; i++) {
      nested = FileArtifactValue.createFromExistingWithResolvedPath(nested, path);
    }
    var rich = withMetadata(original, ImmutableList.of(nested, metadata.get(1)));
    var normal = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    assertThat(normal.complete()).isTrue();
    var bounded =
        SkyWalkerRunfilesShapeSurvey.inspect(rich, limits(16384, 131072, 1, 8192, 2 << 20, 64));
    assertThat(bounded.stop()).isEqualTo("depth");
    assertThat(bounded.maximumDepth()).isEqualTo(1); // The depth-two child was not admitted.
    assertThat(bounded.filesVisited()).isEqualTo(1);
    assertThat(bounded.examinedEdges()).isEqualTo(3);
    assertThat(nested.getResolvedSymlinkDelegateForSerialization())
        .isSameInstanceAs(metadata.get(0));
  }

  @Test
  public void resolvedUnknownNativeDelegateRemainsAnExplicitBoundary() throws Exception {
    var original = shape(2, 2, ImmutableList::toArray).rich();
    var delegate = FileArtifactValue.createForDirectoryWithMtime(1);
    var wrapped =
        FileArtifactValue.createFromExistingWithResolvedPath(
            delegate, PathFragment.create("/unknown/directory"));
    var result =
        SkyWalkerRunfilesShapeSurvey.inspect(
            withMetadata(
                original,
                ImmutableList.of(wrapped, original.serializationData().fileValues().get(1))),
            LIMITS);
    assertThat(result.complete()).isFalse();
    assertThat(result.entryCensusComplete()).isTrue();
    assertThat(result.opaqueBoundaries()).isEqualTo(1);
    assertThat(
            result.classes().stream()
                .filter(c -> c.name().equals(delegate.getClass().getName()))
                .mapToInt(c -> c.uniqueObjects())
                .sum())
        .isEqualTo(1);
  }

  @Test
  public void resolvedWrapperInspectsOwnPathButNeverInvokesItsForeignDelegate() throws Exception {
    var original = shape(2, 2, ImmutableList::toArray).rich().serializationData();
    var foreign = mock(FileArtifactValue.class);
    var resolved =
        FileArtifactValue.createFromExistingWithResolvedPath(
            foreign, PathFragment.create("/real/resolved/path"));
    var rich =
        new RunfilesArtifactValue(
            original.runfilesTree(),
            original.files(),
            ImmutableList.of(resolved, original.fileValues().get(1)),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    clearInvocations(foreign);
    var result = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    verifyNoInteractions(foreign);
    assertThat(result.entryCensusComplete()).isTrue();
    assertThat(result.opaqueBoundaries()).isEqualTo(1);
    assertThat(result.pathsComplete()).isFalse();
    assertThat(result.maximumPathCharacters()).isAtLeast("/real/resolved/path".length());
    assertThat(
            result.classes().stream()
                .filter(c -> c.name().equals(foreign.getClass().getName()))
                .mapToInt(c -> c.uniqueObjects())
                .sum())
        .isEqualTo(1);
  }

  @Test
  public void existingNativeMappingIsSurveyedWithoutReplacingItsRawIdentity() throws Exception {
    var original = shape(2, 2, ImmutableList::toArray).rich().serializationData();
    var state = ((RunfilesTreeImpl) original.runfilesTree()).serializationData();
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                state.execPath(),
                state.runfiles(),
                state.repoMappingManifest(),
                state.originatingTargetRoot(),
                state.buildRunfileLinks(),
                true,
                state.runfileSymlinksMode()));
    var rich =
        new RunfilesArtifactValue(
            tree,
            original.files(),
            original.fileValues(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    var mapping = tree.getMapping(); // Fixture preparation only; the survey must use peek().
    var result = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    assertThat(result.complete()).isTrue();
    assertThat(result.maximumMappingEntries()).isEqualTo(mapping.size());
    assertThat(tree.mappingCacheForSerialization().peek()).isSameInstanceAs(mapping);
  }

  @Test
  @SuppressWarnings("unchecked")
  public void storedSetIsAnExplicitBoundaryWithoutAnyFutureOperation() throws Exception {
    // This sentinel fails immediately instead of hanging if the survey touches stored contents.
    ListenableFuture<Object[]> future =
        new ListenableFuture<>() {
          @Override
          public void addListener(Runnable listener, Executor executor) {
            throw new AssertionError("Stored-set listener registration is forbidden");
          }

          @Override
          public boolean cancel(boolean mayInterruptIfRunning) {
            throw new AssertionError("Stored-set cancellation is forbidden");
          }

          @Override
          public boolean isCancelled() {
            throw new AssertionError("Stored-set cancellation inspection is forbidden");
          }

          @Override
          public boolean isDone() {
            throw new AssertionError("Stored-set readiness inspection is forbidden");
          }

          @Override
          public Object[] get() {
            throw new AssertionError("Stored-set hydration is forbidden");
          }

          @Override
          public Object[] get(long timeout, TimeUnit unit) {
            throw new AssertionError("Stored-set timed hydration is forbidden");
          }
        };
    var factory =
        NestedSet.class.getDeclaredMethod(
            "withFuture", Order.class, int.class, ListenableFuture.class);
    factory.setAccessible(true);
    var stored = (NestedSet<Artifact>) factory.invoke(null, Order.STABLE_ORDER, 2, future);
    var data = Runfiles.EMPTY.serializationData();
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                data.artifacts(),
                data.symlinks(),
                data.rootSymlinks(),
                data.conflictPolicy(),
                stored));
    var rich =
        emptyRich(new RunfilesTreeImpl(PathFragment.create("out/stored.runfiles"), runfiles));
    var result = SkyWalkerRunfilesShapeSurvey.inspect(rich, LIMITS);
    assertThat(result.storedSets()).isEqualTo(1);
    assertThat(result.complete()).isFalse();
  }

  @Test
  public void grayCycleStopsWithoutRecursionAndInterruptionRemainsSet() throws Exception {
    var shape = shape(2, 3, files -> new Object[] {files.toArray(), files.getFirst()});
    shape.children()[0] = shape.children();
    var result = SkyWalkerRunfilesShapeSurvey.inspect(shape.rich(), LIMITS);
    assertThat(result.cycles()).isEqualTo(1);
    assertThat(result.stop()).isEqualTo("cycle");
    Thread.currentThread().interrupt();
    try {
      result = SkyWalkerRunfilesShapeSurvey.inspect(shape.rich(), LIMITS);
      assertThat(result.stop()).isEqualTo("interrupted");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void sharedAdmissionRejectsWithoutInspectingGraphAndSummarizesSkippedWork()
      throws Exception {
    var calls = new AtomicInteger();
    var tree =
        new RunfilesTreeImpl(PathFragment.create("out/custom.runfiles"), Runfiles.EMPTY) {
          @Override
          public SerializationData serializationData() {
            calls.incrementAndGet();
            return super.serializationData();
          }
        };
    var rich = emptyRich(tree);
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES);
    List<Event> events = new ArrayList<>();
    SkyWalkerRunfilesShapeSurvey survey;
    try (var occupied = budget.tryAcquire(1)) {
      survey = SkyWalkerRunfilesShapeSurvey.create(true, events::add, budget);
      survey.observe(key("//p:t"), value(rich));
      assertThat(events).isEmpty();
      assertThat(calls.get()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(1);
    }
    // Returning global capacity does not opportunistically admit a previously rejected observer.
    survey.observe(key("//p:t"), value(rich));
    assertThat(calls.get()).isEqualTo(0);
    survey.finish();
    assertThat(json(events.getFirst()).get("budget_skipped").getAsInt()).isEqualTo(2);
    assertThat(json(events.getFirst()).get("records").getAsInt()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void emittedRecordsAndSummaryHaveExactCountsBoundedTextAndNoNativeRetention()
      throws Exception {
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES);
    List<Event> events = new ArrayList<>();
    var survey = SkyWalkerRunfilesShapeSurvey.create(true, events::add, budget);
    WeakReference<RunfilesArtifactValue> weak = observeCollectible(survey);
    survey.finish();
    survey.finish();
    GcFinalization.awaitClear(weak);
    assertThat(events).hasSize(2);
    var record = json(events.getFirst());
    assertThat(record.get("files_total").getAsInt()).isEqualTo(12);
    assertThat(record.get("files_visited").getAsInt()).isEqualTo(12);
    assertThat(record.get("truncated").getAsBoolean()).isFalse();
    assertThat(events.getFirst().getMessage()).doesNotContain("pkg/file");
    var summary = json(events.getLast());
    assertThat(summary.get("eligible").getAsInt()).isEqualTo(1);
    assertThat(summary.get("records").getAsInt()).isEqualTo(1);
    assertThat(summary.get("complete").getAsInt()).isEqualTo(1);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  private static WeakReference<RunfilesArtifactValue> observeCollectible(
      SkyWalkerRunfilesShapeSurvey survey) throws Exception {
    var shape = shape(12, 2, ImmutableList::toArray);
    survey.observe(key("//p:target"), value(shape.rich()));
    return new WeakReference<>(shape.rich());
  }

  @Test
  public void quotaTruncatedIdentityIsNotCountedAsACompleteRecord() throws Exception {
    List<Event> events = new ArrayList<>();
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES);
    var survey = SkyWalkerRunfilesShapeSurvey.create(true, events::add, budget);
    survey.observe(
        key("//p:" + "x".repeat(10000)), value(shape(2, 2, ImmutableList::toArray).rich()));
    survey.finish();
    assertThat(json(events.getFirst()).get("text_truncated").getAsBoolean()).isTrue();
    assertThat(json(events.getFirst()).get("truncated").getAsBoolean()).isTrue();
    assertThat(json(events.getLast()).get("complete").getAsInt()).isEqualTo(0);
    assertThat(json(events.getLast()).get("truncated").getAsInt()).isEqualTo(1);
  }

  @Test
  public void concurrentAndRecordCapsNeverQueuePayloadsAndReleaseEveryReservation()
      throws Exception {
    var budget = new ByteBudget(8 * LIMITS.workspaceBytes());
    var entered = new CountDownLatch(4);
    var release = new CountDownLatch(1);
    var events = new java.util.concurrent.ConcurrentLinkedQueue<Event>();
    var survey =
        SkyWalkerRunfilesShapeSurvey.create(
            true,
            event -> {
              events.add(event);
              if (event.getMessage().contains("\"type\":\"record\"")) {
                entered.countDown();
                try {
                  assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
              }
            },
            budget);
    var shape = shape(2, 2, ImmutableList::toArray);
    var key = key("//p:t");
    assertThat(budget.snapshot().usedBytes()).isEqualTo(RESERVED_WORKSPACE_BYTES);
    // This models pager traffic taking every remaining root byte after the survey was admitted.
    try (var competingPager = budget.tryAcquire(RESERVED_WORKSPACE_BYTES);
        var workers = Executors.newFixedThreadPool(4)) {
      assertThat(competingPager).isNotNull();
      var tasks = new ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 4; i++) {
        tasks.add(workers.submit(() -> survey.observe(key, value(shape.rich()))));
      }
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        survey.observe(key, value(shape.rich()));
        assertThrows(IllegalStateException.class, survey::finish);
        assertThat(budget.snapshot().usedBytes()).isEqualTo(2 * RESERVED_WORKSPACE_BYTES);
      } finally {
        release.countDown();
      }
      for (var task : tasks) {
        task.get(10, TimeUnit.SECONDS);
      }
    }
    for (int i = 0; i < 61; i++) {
      survey.observe(key, value(shape.rich()));
    }
    survey.finish();
    var summary = json(new ArrayList<>(events).getLast());
    assertThat(summary.get("eligible").getAsInt()).isEqualTo(66);
    assertThat(summary.get("records").getAsInt()).isEqualTo(64);
    assertThat(summary.get("concurrency_skipped").getAsInt()).isEqualTo(1);
    assertThat(summary.get("budget_skipped").getAsInt()).isEqualTo(0);
    assertThat(summary.get("record_limit_skipped").getAsInt()).isEqualTo(1);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void tooSmallRootIsExplicitlyUnadmittedWithoutAllocation() throws Exception {
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES - 1);
    List<Event> events = new ArrayList<>();
    var survey = SkyWalkerRunfilesShapeSurvey.create(true, events::add, budget);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    survey.observe(key("//p:t"), value(shape(2, 2, ImmutableList::toArray).rich()));
    survey.finish();
    assertThat(events).hasSize(1);
    assertThat(json(events.getFirst()).get("eligible").getAsInt()).isEqualTo(1);
    assertThat(json(events.getFirst()).get("budget_skipped").getAsInt()).isEqualTo(1);
    assertThat(json(events.getFirst()).get("records").getAsInt()).isEqualTo(0);
    assertThat(budget.snapshot().peakBytes()).isEqualTo(0);
  }

  @Test
  public void recordReporterFailureReleasesBorrowedWorkspaceAndFinishRefundsParent()
      throws Exception {
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES);
    var expected = new IllegalStateException("record reporter failed");
    List<Event> events = new ArrayList<>();
    var survey =
        SkyWalkerRunfilesShapeSurvey.create(
            true,
            event -> {
              if (json(event).get("type").getAsString().equals("record")) {
                throw expected;
              }
              events.add(event);
            },
            budget);
    var shape = shape(2, 2, ImmutableList::toArray);
    assertThat(
            assertThrows(
                IllegalStateException.class,
                () -> survey.observe(key("//p:t"), value(shape.rich()))))
        .isSameInstanceAs(expected);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(RESERVED_WORKSPACE_BYTES);
    survey.finish();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    assertThat(json(events.getFirst()).get("complete").getAsInt()).isEqualTo(0);
  }

  @Test
  public void summaryReporterFailureStillRefundsOutsideMonitorWithReentrantListener() {
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES);
    var expected = new IllegalStateException("summary reporter failed");
    var survey =
        SkyWalkerRunfilesShapeSurvey.create(
            true,
            unused -> {
              throw expected;
            },
            budget);
    var callback = new AtomicReference<Boolean>();
    budget
        .whenAvailable(RESERVED_WORKSPACE_BYTES)
        .addListener(
            () -> {
              callback.set(!Thread.holdsLock(survey));
              survey.close();
              survey.finish();
              try (var reclaimed = budget.tryAcquire(RESERVED_WORKSPACE_BYTES)) {
                assertThat(reclaimed).isNotNull();
              }
            },
            Runnable::run);
    assertThat(assertThrows(IllegalStateException.class, survey::finish))
        .isSameInstanceAs(expected);
    assertThat(callback.get()).isTrue();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    survey.close();
    survey.finish();
  }

  @Test
  public void cancellationDefersWholeReservationUntilActiveObservationsClear() throws Exception {
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES);
    var entered = new CountDownLatch(4);
    var release = new CountDownLatch(1);
    var events = new java.util.concurrent.ConcurrentLinkedQueue<Event>();
    var survey =
        SkyWalkerRunfilesShapeSurvey.create(
            true,
            event -> {
              events.add(event);
              entered.countDown();
              try {
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
              } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
              }
            },
            budget);
    var shape = shape(2, 2, ImmutableList::toArray);
    var key = key("//p:t");
    try (var workers = Executors.newFixedThreadPool(4)) {
      var tasks = new ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 4; i++) {
        tasks.add(workers.submit(() -> survey.observe(key, value(shape.rich()))));
      }
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        survey.close();
        survey.close();
        survey.observe(key, value(shape.rich()));
        assertThat(events).hasSize(4);
        assertThat(budget.snapshot().usedBytes()).isEqualTo(RESERVED_WORKSPACE_BYTES);
      } finally {
        release.countDown();
      }
      for (var task : tasks) {
        task.get(10, TimeUnit.SECONDS);
      }
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    survey.finish();
    assertThat(events).hasSize(4); // Cancellation does not certify a completed census.
  }

  @Test
  public void executorReplacementAndDisableRetireOnlyThePreviousReservation() {
    // Only the actual observer setter is exercised; unrelated executor services are unused.
    var executor = mock(SkyframeActionExecutor.class, CALLS_REAL_METHODS);
    var budget = new ByteBudget(2 * RESERVED_WORKSPACE_BYTES);
    var first = SkyWalkerRunfilesShapeSurvey.create(true, unused -> {}, budget);
    var second = SkyWalkerRunfilesShapeSurvey.create(true, unused -> {}, budget);
    executor.setRunfilesShapeSurvey(first);
    executor.setRunfilesShapeSurvey(first);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(2 * RESERVED_WORKSPACE_BYTES);
    executor.setRunfilesShapeSurvey(second);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(RESERVED_WORKSPACE_BYTES);
    executor.setRunfilesShapeSurvey(null);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void earlierExecutorCleanupFailureStillRetiresSurveyAndPreservesPrimaryError() {
    // An unprepared executor has no concurrency meter: its real cleanup fails before the survey
    // finalizer. This exercises the outer finally without constructing unrelated native services.
    var executor = mock(SkyframeActionExecutor.class, CALLS_REAL_METHODS);
    var budget = new ByteBudget(RESERVED_WORKSPACE_BYTES);
    var summaryFailure = new IllegalStateException("summary reporter failed");
    executor.setRunfilesShapeSurvey(
        SkyWalkerRunfilesShapeSurvey.create(
            true,
            unused -> {
              throw summaryFailure;
            },
            budget));
    var primary = assertThrows(NullPointerException.class, executor::executionOver);
    assertThat(primary.getSuppressed()).asList().containsExactly(summaryFailure);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    executor.setRunfilesShapeSurvey(null);
  }

  private record CleanupFixture(
      SkyframeExecutor executor, ActionRewindStrategy rewind, SkyframeActionExecutor actions) {
    static CleanupFixture create() throws Exception {
      var executor = mock(SkyframeExecutor.class, CALLS_REAL_METHODS);
      // Exercise the real public cleanup path without preparing unrelated native services. The
      // collaborator fields are injected only in this test; no production test hook is needed.
      doNothing().when(executor).setExecutionProgressReceiver(null);
      var rewind = mock(ActionRewindStrategy.class);
      var actions = mock(SkyframeActionExecutor.class);
      var rewindField = SkyframeExecutor.class.getDeclaredField("actionRewindStrategy");
      rewindField.setAccessible(true);
      rewindField.set(executor, rewind);
      var actionsField = SkyframeExecutor.class.getDeclaredField("skyframeActionExecutor");
      actionsField.setAccessible(true);
      actionsField.set(executor, actions);
      return new CleanupFixture(executor, rewind, actions);
    }

    void verifyCleanupOrder() {
      var order = inOrder(rewind, actions);
      order.verify(rewind).reset(null);
      order.verify(actions).executionOver();
      order.verifyNoMoreInteractions();
    }
  }

  @Test
  public void rewindResetFailureRemainsPrimaryWhenExecutionCleanupAlsoFails() throws Exception {
    var fixture = CleanupFixture.create();
    var resetFailure = new IllegalStateException("rewind reset failed");
    var cleanupFailure = new AssertionError("execution cleanup failed");
    doThrow(resetFailure).when(fixture.rewind()).reset(null);
    doThrow(cleanupFailure).when(fixture.actions()).executionOver();

    assertThat(
            assertThrows(
                IllegalStateException.class,
                () -> fixture.executor().clearExecutionStatesSkymeld(null)))
        .isSameInstanceAs(resetFailure);
    assertThat(resetFailure.getSuppressed()).asList().containsExactly(cleanupFailure);
    fixture.verifyCleanupOrder();
  }

  @Test
  public void sameRewindResetAndExecutionCleanupFailureIsNotSelfSuppressed() throws Exception {
    var fixture = CleanupFixture.create();
    var failure = new AssertionError("shared reset and cleanup failure");
    doThrow(failure).when(fixture.rewind()).reset(null);
    doThrow(failure).when(fixture.actions()).executionOver();

    assertThat(
            assertThrows(
                AssertionError.class, () -> fixture.executor().clearExecutionStatesSkymeld(null)))
        .isSameInstanceAs(failure);
    assertThat(failure.getSuppressed()).isEmpty();
    fixture.verifyCleanupOrder();
  }

  @Test
  public void executionCleanupFailurePropagatesWhenRewindResetSucceeds() throws Exception {
    var fixture = CleanupFixture.create();
    var failure = new IllegalArgumentException("execution cleanup failed");
    doThrow(failure).when(fixture.actions()).executionOver();

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () -> fixture.executor().clearExecutionStatesSkymeld(null)))
        .isSameInstanceAs(failure);
    assertThat(failure.getSuppressed()).isEmpty();
    fixture.verifyCleanupOrder();
  }
}
