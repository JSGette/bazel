// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.ActionNamespace;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.ActionPublicationOwner;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Descriptor;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.GraphIdentityNamespace;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.GraphPublicationOwner;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.IdentityNamespace;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Kind;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Partition;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Finite standalone adapter checks, including the five unchanged native observer identity gates.
 */
@RunWith(JUnit4.class)
public final class NativeRunfilesIdentityAdapterTest extends NativeRunfilesIdentityObserverTest {
  private static final GraphNamespace NAMESPACE =
      new GraphNamespace(
          UUID.fromString("00000000-0000-0000-0000-000000000001"),
          UUID.fromString("00000000-0000-0000-0000-000000000002"));
  private final ByteBudget budget = new ByteBudget(2L << 30);
  private NativeRunfilesIdentityAdapter adapter;
  private long generation;

  @Before
  public void createAdapter() throws Exception {
    adapter = newAdapter(256, 16, 4 << 20);
  }

  @After
  public void closeAdapter() throws Exception {
    adapter.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  private NativeRunfilesIdentityAdapter newAdapter(int partitions, int pages, int bytes)
      throws IOException {
    return new NativeRunfilesIdentityAdapter(codec(), NAMESPACE, budget, partitions, pages, bytes);
  }

  private GraphOwner nextOwner() {
    return new GraphOwner(NAMESPACE.ownerEpoch(), ++generation, generation);
  }

  @Override
  protected Page encodeValue(ActionLookupData key, ActionExecutionValue value) throws Exception {
    var published = adapter.publish(nextOwner(), key, value);
    return new Page(key, published.bytes(), published.descriptor());
  }

  @Override
  protected ActionExecutionValue reload(Page page) throws Exception {
    var descriptor = descriptor(page);
    return adapter.restore(descriptor.owner(), page.key(), descriptor, page.bytes());
  }

  private Page encode(Produced produced) throws Exception {
    return encodeValue(produced.key(), produced.value());
  }

  private static Descriptor descriptor(Page page) {
    return (Descriptor) page.attachment();
  }

  private static long partition(Descriptor descriptor, Kind kind) {
    return descriptor.partitions().stream()
        .filter(p -> p.kind() == kind)
        .findFirst()
        .orElseThrow()
        .id();
  }

  private record Shape(ActionLookupData key, ActionExecutionValue value, Object[] children) {}

  /** Fresh uninterned arrays and artifacts let the cold test actually release every partition. */
  private Shape shape(
      String name, int depth, Function<ImmutableList<Artifact>, Object[]> childrenFactory) {
    return shape(name, depth, "walk/first", childrenFactory);
  }

  private Shape shape(
      String name,
      int depth,
      String firstPath,
      Function<ImmutableList<Artifact>, Object[]> childrenFactory) {
    var template = produce(name, sharedArtifacts());
    var root = sharedArtifacts().toList().getFirst().getRoot();
    var files =
        ImmutableList.<Artifact>of(
            new SourceArtifact(root, PathFragment.create(firstPath), ArtifactOwner.NULL_OWNER),
            new SourceArtifact(root, PathFragment.create("walk/second"), ArtifactOwner.NULL_OWNER));
    Object[] children = childrenFactory.apply(files);
    var artifacts =
        NestedSet.<Artifact>forDeserialization(Order.COMPILE_ORDER, depth, children, null, 0);
    var cached =
        NestedSet.<Artifact>forDeserialization(Order.STABLE_ORDER, depth, children, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                artifacts,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                cached));
    var treeData =
        ((RunfilesTreeImpl) rich(template.value()).getRunfilesTree()).serializationData();
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                treeData.execPath(),
                runfiles,
                null,
                null,
                false,
                false,
                treeData.runfileSymlinksMode()));
    var rich =
        new RunfilesArtifactValue(
            tree,
            files,
            ImmutableList.of(
                FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1),
                FileArtifactValue.createForNormalFile(new byte[] {2}, null, 2)),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    var output = template.value().getAllFileValues().keySet().iterator().next();
    return new Shape(
        template.key(),
        ActionExecutionValue.create(
            ImmutableMap.of(output, FileArtifactValue.RUNFILES_TREE_MARKER),
            ImmutableMap.of(),
            rich,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER)),
        children);
  }

  private NativeRunfilesValueCodec wideCodec() {
    var profile = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    return new NativeRunfilesValueCodec(
        sharedArtifacts().toList().getFirst().getPath().getFileSystem(),
        ImmutableList.of(CoreOptions.class),
        "ab".repeat(32),
        profile.serializationLimits(),
        profile.maximumRecordBytes(),
        profile);
  }

  private NativeRunfilesIdentityAdapter wideAdapter() throws IOException {
    var profile = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    return new NativeRunfilesIdentityAdapter(
        wideCodec(),
        NAMESPACE,
        budget,
        profile.maximumLivePartitions(),
        profile.maximumPages(),
        profile.maximumRecordBytes(),
        profile);
  }

  private Shape largeShape(String name, int fileCount, int arrayDepth) {
    var template = produce(name, sharedArtifacts());
    var root = sharedArtifacts().toList().getFirst().getRoot();
    var files = ImmutableList.<Artifact>builderWithExpectedSize(fileCount);
    var metadata = ImmutableList.<FileArtifactValue>builderWithExpectedSize(fileCount);
    for (int i = 0; i < fileCount; i++) {
      files.add(
          new SourceArtifact(
              root, PathFragment.create("wide/input" + i), ArtifactOwner.NULL_OWNER));
      metadata.add(
          FileArtifactValue.createForNormalFile(
              new byte[] {(byte) i, (byte) (i >>> 8)}, null, i + 1));
    }
    var inputs = files.build();
    Object[] shared = inputs.toArray();
    Object deep = shared;
    for (int i = 0; i < arrayDepth - 2; i++) {
      deep = new Object[] {deep, inputs.getFirst()};
    }
    Object[] children = {shared, deep};
    var artifacts =
        NestedSet.<Artifact>forDeserialization(
            Order.COMPILE_ORDER, arrayDepth + 1, children, null, 0);
    var cached =
        NestedSet.<Artifact>forDeserialization(
            Order.STABLE_ORDER, arrayDepth + 1, children, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                artifacts,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                cached));
    var treeData =
        ((RunfilesTreeImpl) rich(template.value()).getRunfilesTree()).serializationData();
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                treeData.execPath(),
                runfiles,
                null,
                null,
                false,
                true,
                treeData.runfileSymlinksMode()));
    var rich =
        new RunfilesArtifactValue(
            tree,
            inputs,
            metadata.build(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    return new Shape(
        template.key(),
        ActionExecutionValue.create(
            ImmutableMap.of(
                template.value().getAllFileValues().keySet().iterator().next(),
                FileArtifactValue.RUNFILES_TREE_MARKER),
            ImmutableMap.of(),
            rich,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER)),
        children);
  }

  private record LargePage(
      ActionLookupData key,
      Descriptor descriptor,
      int bytes,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich,
      WeakReference<RunfilesTree> tree,
      WeakReference<Artifact> firstInput,
      WeakReference<Object[]> children) {}

  private LargePage publishLarge(NativeRunfilesIdentityAdapter wide, java.nio.file.Path file)
      throws Exception {
    var shape = largeShape("wide-cold", 1928, 58);
    var original = rich(shape.value());
    var page = wide.publish(nextOwner(), shape.key(), shape.value());
    Files.write(file, page.bytes());
    return new LargePage(
        shape.key(),
        page.descriptor(),
        page.bytes().length,
        new WeakReference<>(shape.value()),
        new WeakReference<>(original),
        new WeakReference<>(original.getRunfilesTree()),
        new WeakReference<>(original.serializationData().files().getFirst()),
        new WeakReference<>(shape.children()));
  }

  @Test
  public void pageCoverageIsMetadataOnlyAndTracksDistinctRestoreAndRetirement() throws Exception {
    var firstOriginal = produce("coverage_first", sharedArtifacts());
    var secondOriginal = produce("coverage_second", sharedArtifacts());
    var first = encode(firstOriginal);
    var second = encode(secondOriginal);
    var firstDescriptor = descriptor(first);
    var secondDescriptor = descriptor(second);
    var before = adapter.measurement();
    var coverage = adapter.pageCoverage();
    assertThat(coverage).hasSize(2);
    assertThat(coverage.get(0).pageId()).isEqualTo(firstDescriptor.pageId());
    assertThat(coverage.get(0).owner()).isEqualTo(firstDescriptor.owner());
    assertThat(coverage.get(0).candidate()).isEqualTo(firstDescriptor.candidate());
    assertThat(coverage.get(0).encodedBytes()).isEqualTo(first.bytes().length);
    assertThat(coverage.get(0).firstRestored()).isFalse();
    assertThat(coverage.get(1).pageId()).isEqualTo(secondDescriptor.pageId());
    assertThat(coverage.get(1).firstRestored()).isFalse();
    assertThat(adapter.measurement()).isEqualTo(before);
    assertThrows(UnsupportedOperationException.class, coverage::clear);

    var restored = reload(second);
    assertThat(adapter.pageCoverage().get(0).firstRestored()).isFalse();
    assertThat(adapter.pageCoverage().get(1).firstRestored()).isTrue();
    assertThat(coverage.get(1).firstRestored()).isFalse(); // An earlier observation is immutable.
    reload(second);
    assertThat(adapter.measurement().firstRestoredPages()).isEqualTo(1);
    adapter.retire(firstDescriptor);
    assertThat(adapter.pageCoverage()).hasSize(1);
    assertThat(adapter.pageCoverage().getFirst().pageId()).isEqualTo(secondDescriptor.pageId());
    adapter.retire(secondDescriptor);
    assertThat(adapter.pageCoverage()).isEmpty();
    Reference.reachabilityFence(restored);
    Reference.reachabilityFence(firstOriginal);
    Reference.reachabilityFence(secondOriginal);
  }

  @Test
  public void widePhysicalRecordRestores1928InputsAndDeepAliasesAfterOriginalGc() throws Exception {
    var file = Files.createTempFile("skywalker-wide-runfiles-", ".record");
    try (var wide = wideAdapter()) {
      var page = publishLarge(wide, file);
      var coverage = wide.pageCoverage();
      assertThat(coverage.getFirst().firstRestored()).isFalse();
      var publication = wide.measurement().lastSuccessfulPublication();
      assertThat(publication.encodedBytes()).isEqualTo(page.bytes());
      assertThat(publication.traversal().nodes()).isGreaterThan(3800);
      assertThat(publication.traversal().examinedEdges()).isGreaterThan(5800);
      assertThat(publication.traversal().maximumDepth()).isEqualTo(62);
      assertThat(publication.serialization().memoReservations()).isGreaterThan(1928);
      assertThat(publication.serialization().dagEdges()).isGreaterThan(1928);
      assertThat(publication.serialization().allocationBytes())
          .isAtMost(RunfilesAdmissionProfile.WIDE_CENSUS_V1.codecWorkBytes());
      GcFinalization.awaitClear(page.envelope());
      GcFinalization.awaitClear(page.rich());
      GcFinalization.awaitClear(page.tree());
      GcFinalization.awaitClear(page.firstInput());
      GcFinalization.awaitClear(page.children());
      wide.collect();
      // Only the fixed page-owned weak mapping cell survives; no original map/artifact closure.
      assertThat(wide.snapshot().livePartitions()).isEqualTo(1);
      byte[] encoded = Files.readAllBytes(file);
      assertThat(encoded).hasLength(page.bytes());
      var restored =
          wide.restore(page.descriptor().owner(), page.key(), page.descriptor(), encoded);
      var data = rich(restored).serializationData();
      assertThat(data.files()).hasSize(1928);
      var tree = (RunfilesTreeImpl) data.runfilesTree();
      var runfiles = tree.serializationData().runfiles().serializationData();
      Object[] root = (Object[]) runfiles.artifacts().getChildren();
      Object deep = root[1];
      for (int i = 0; i < 56; i++) {
        deep = ((Object[]) deep)[0];
      }
      assertThat(deep).isSameInstanceAs(root[0]);
      assertThat(runfiles.cachedAllArtifacts().getChildren()).isSameInstanceAs(root);
      assertThat(((Object[]) deep)[0]).isSameInstanceAs(data.files().getFirst());
      var measurements = wide.measurement();
      assertThat(measurements.profileDigest())
          .isEqualTo(RunfilesAdmissionProfile.WIDE_CENSUS_V1.digest());
      assertThat(measurements.lastSuccessfulRestore().traversal().nodes())
          .isEqualTo(publication.traversal().nodes());
      assertThat(measurements.lastSuccessfulRestore().traversal().examinedEdges())
          .isEqualTo(publication.traversal().examinedEdges());
      assertThat(measurements.lastSuccessfulRestore().traversal().reconstructionPasses())
          .isEqualTo(1);
      assertThat(measurements.current().pageEdges())
          .isEqualTo(publication.traversal().examinedEdges());
      assertThat(measurements.current().slotEdges())
          .isEqualTo(publication.traversal().examinedEdges());
      assertThat(measurements.committedPublications()).isEqualTo(1);
      assertThat(measurements.committedRestores()).isEqualTo(1);
      assertThat(measurements.firstRestoredPages()).isEqualTo(1);
      assertThat(
              wide.restore(page.descriptor().owner(), page.key(), page.descriptor(), encoded)
                  .getRichArtifactData())
          .isSameInstanceAs(restored.getRichArtifactData());
      assertThat(wide.measurement().committedRestores()).isEqualTo(2);
      assertThat(wide.measurement().firstRestoredPages()).isEqualTo(1);
      assertThat(wide.pageCoverage().getFirst().firstRestored()).isTrue();
      Reference.reachabilityFence(
          coverage); // Metadata snapshots did not retain the collected inputs.
      Reference.reachabilityFence(restored);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Test
  public void wideChargesActualPageAndWeakSlotEdgesAndKeepsThemAfterPageRetirement()
      throws Exception {
    var profile = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    var shape = largeShape("wide-charges", 33, 4);
    try (var wide = wideAdapter()) {
      var page = wide.publish(nextOwner(), shape.key(), shape.value());
      int nodes = page.descriptor().partitions().size();
      int edges =
          page.descriptor().partitions().stream().mapToInt(part -> part.children().size()).sum();
      var measured = wide.measurement();
      assertThat(measured.current().pageChargeBytes())
          .isEqualTo(profile.pageCharge(nodes, edges, 1));
      assertThat(measured.current().slotChargeBytes()).isEqualTo(1024L * nodes + 32L * edges);
      assertThat(measured.current().pageEdges()).isEqualTo(edges);
      assertThat(measured.current().slotEdges()).isEqualTo(edges);
      wide.retire(page.descriptor());
      measured = wide.measurement();
      assertThat(measured.current().pages()).isEqualTo(0);
      assertThat(measured.current().pageChargeBytes()).isEqualTo(0);
      assertThat(measured.current().slotChargeBytes()).isEqualTo(1024L * nodes + 32L * edges);
      assertThat(measured.peakPageEdges()).isEqualTo(edges);
      assertThat(measured.peakSlotEdges()).isEqualTo(edges);
      Reference.reachabilityFence(shape);
    }
  }

  @Test
  public void tinyAdmissionStillRejectsWideShapesWithoutAnyRetainedDebt() throws Exception {
    var shape = largeShape("tiny-rejects-wide", 33, 4);
    long before = budget.snapshot().usedBytes();
    assertThrows(IOException.class, () -> adapter.publish(nextOwner(), shape.key(), shape.value()));
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    assertThat(adapter.measurement().lastSuccessfulPublication()).isNull();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(before);
  }

  @Test
  public void profileMismatchCannotReuseCodecBytesDescriptorOrConstructorAdmission()
      throws Exception {
    var produced = produce("profile-binding", sharedArtifacts());
    try (var wide = wideAdapter()) {
      var page = wide.publish(nextOwner(), produced.key(), produced.value());
      assertThrows(SerializationException.class, () -> codec().read(produced.key(), page.bytes()));
      var descriptor = page.descriptor();
      var downgraded =
          new Descriptor(
              descriptor.namespace(),
              descriptor.owner(),
              descriptor.pageId(),
              descriptor.codec(),
              descriptor.candidate(),
              descriptor.certificate(),
              descriptor.encodedBytes(),
              descriptor.partitions());
      assertThrows(
          IOException.class,
          () -> wide.restore(descriptor.owner(), produced.key(), downgraded, page.bytes()));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new NativeRunfilesIdentityAdapter(
                  codec(),
                  NAMESPACE,
                  budget,
                  256,
                  16,
                  4 << 20,
                  RunfilesAdmissionProfile.WIDE_CENSUS_V1));
      assertThat(wide.snapshot().pages()).isEqualTo(1);
      assertThat(wide.snapshot().attempts()).isEqualTo(0);
    }
  }

  @Test
  public void wideDepthAndFileCapsAreExactAndLongPathsStillFailWithoutAdmission() throws Exception {
    var profile = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    assertThat(
            NativeRunfilesIdentityAdapter.inspectGraphForTesting(
                    largeShape("depth64", 2, 60).value(), profile)
                .maximumDepth())
        .isEqualTo(64);
    assertThrows(
        IOException.class,
        () ->
            NativeRunfilesIdentityAdapter.inspectGraphForTesting(
                largeShape("depth65", 2, 61).value(), profile));
    assertThrows(
        IOException.class,
        () ->
            NativeRunfilesIdentityAdapter.inspectGraphForTesting(
                largeShape("files2049", 2049, 2).value(), profile));
    var longPath = shape("wide-long-path", 2, "x".repeat(513), files -> files.toArray());
    try (var wide = wideAdapter()) {
      long before = budget.snapshot().usedBytes();
      assertThrows(
          IOException.class, () -> wide.publish(nextOwner(), longPath.key(), longPath.value()));
      assertThat(wide.snapshot().livePartitions()).isEqualTo(0);
      assertThat(wide.measurement().lastSuccessfulPublication()).isNull();
      assertThat(budget.snapshot().usedBytes()).isEqualTo(before);
    }
  }

  @Test
  public void successfulComponentMaximaSurviveLaterSmallerPublicationWithoutKeepingItsInputs()
      throws Exception {
    try (var wide = wideAdapter()) {
      var larger = largeShape("larger-measured", 33, 4);
      wide.publish(nextOwner(), larger.key(), larger.value());
      var first = wide.measurement().lastSuccessfulPublication();
      var smaller = produce("smaller-measured", sharedArtifacts());
      wide.publish(nextOwner(), smaller.key(), smaller.value());
      var measured = wide.measurement();
      assertThat(measured.lastSuccessfulPublication().traversal().nodes())
          .isLessThan(first.traversal().nodes());
      assertThat(measured.successfulOperationComponentMaxima().traversal().nodes())
          .isEqualTo(first.traversal().nodes());
      assertThat(measured.successfulOperationComponentMaxima().encodedBytes())
          .isAtLeast(first.encodedBytes());
      assertThat(measured.peakPages()).isEqualTo(2);
      Reference.reachabilityFence(larger);
      Reference.reachabilityFence(smaller);
    }
  }

  @Test
  public void postPublicationDiagnosticFailureKeepsInstalledOwnersChargedUntilClose()
      throws Exception {
    var produced = produce("diagnostic-failure", sharedArtifacts());
    long before = budget.snapshot().usedBytes();
    adapter.setFailPublicationMeasurementForTesting(true);
    assertThat(
            assertThrows(
                OutOfMemoryError.class,
                () -> adapter.publish(nextOwner(), produced.key(), produced.value())))
        .hasMessageThat()
        .contains("post-publication diagnostic");
    var measured = adapter.measurement();
    assertThat(adapter.snapshot().pages()).isEqualTo(1);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(measured.current().weakSlots()).isGreaterThan(0);
    assertThat(measured.lastSuccessfulPublication()).isNull();
    assertThat(measured.committedPublications()).isEqualTo(1);
    assertThat(budget.snapshot().usedBytes())
        .isEqualTo(
            before + measured.current().pageChargeBytes() + measured.current().slotChargeBytes());
    adapter.setFailPublicationMeasurementForTesting(false);
    adapter.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    Reference.reachabilityFence(produced);
  }

  @Test(timeout = 60000)
  public void postRestoreSlotInstallationFailureKeepsInstalledOwnerChargedUntilClose()
      throws Exception {
    var orphan = orphan("restore-slot-failure");
    awaitCollection(orphan);
    adapter.collect();
    var before = adapter.measurement();
    long controlBytes =
        budget.snapshot().usedBytes()
            - before.current().pageChargeBytes()
            - before.current().slotChargeBytes();
    adapter.setFailRestoreSlotInstallationForTesting(true);
    assertThat(assertThrows(OutOfMemoryError.class, () -> reload(orphan.page())))
        .hasMessageThat()
        .contains("post-restore-slot installation");
    var after = adapter.measurement();
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(after.committedRestores()).isEqualTo(0);
    assertThat(after.lastSuccessfulRestore()).isNull();
    assertThat(budget.snapshot().usedBytes())
        .isEqualTo(
            controlBytes + after.current().pageChargeBytes() + after.current().slotChargeBytes());
    adapter.setFailRestoreSlotInstallationForTesting(false);
    var restored = reload(orphan.page());
    assertThat(adapter.measurement().committedRestores()).isEqualTo(1);
    adapter.close();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    Reference.reachabilityFence(restored);
  }

  @Test
  public void iterativeWalkCountsSharedEdgesAndKeepsPreorderPartitions() throws Exception {
    var shape =
        shape(
            "walk-diamond",
            3,
            files -> {
              Object[] shared = files.toArray();
              return new Object[] {shared, shared};
            });
    var stats = NativeRunfilesIdentityAdapter.inspectGraphForTesting(shape.value());
    assertThat(stats.nodes()).isEqualTo(13);
    assertThat(stats.examinedEdges()).isEqualTo(19);
    assertThat(stats.maximumDepth()).isEqualTo(6);
    int outputChars =
        shape.value().getAllFileValues().keySet().iterator().next().getExecPathString().length();
    assertThat(stats.pathCharacters())
        .isEqualTo(2 * outputChars + "walk/first".length() + "walk/second".length());
    var page = encodeValue(shape.key(), shape.value());
    var partitions = descriptor(page).partitions();
    assertThat(partitions.stream().map(Partition::kind).toList())
        .containsExactly(
            Kind.ARTIFACT,
            Kind.RICH,
            Kind.TREE,
            Kind.RUNFILES,
            Kind.SET,
            Kind.ARRAY,
            Kind.ARRAY,
            Kind.ARTIFACT,
            Kind.ARTIFACT,
            Kind.SET,
            Kind.METADATA,
            Kind.METADATA,
            Kind.PROXY)
        .inOrder();
    assertThat(partitions.get(5).children()).containsExactly(6, 6).inOrder();
    assertThat(partitions.get(6).children()).containsExactly(7, 8).inOrder();
    assertThat(partitions.get(9).children()).containsExactly(5);
    assertThat(stats.examinedEdges())
        .isEqualTo(partitions.stream().mapToInt(p -> p.children().size()).sum());
    try (var attempt = adapter.newAttempt()) {
      var restored =
          adapter.restore(
              descriptor(page).owner(), page.key(), descriptor(page), page.bytes(), attempt);
      assertThat(rich(restored).getRunfilesTree())
          .isSameInstanceAs(rich(shape.value()).getRunfilesTree());
      var work = attempt.traversalForTesting();
      assertThat(work.reconstructionPasses()).isEqualTo(1);
      assertThat(work.rebuildNodeVisits()).isEqualTo(13);
      // Only TREE validates its children when all other canonical native aliases remain live.
      assertThat(work.rebuildEdgeVisits()).isEqualTo(3);
    }
    Reference.reachabilityFence(shape);
  }

  @Test
  public void iterativeWalkKeepsEqualDistinctArraysAndRejectsGrayCycle() throws Exception {
    var shape = shape("walk-distinct", 3, files -> new Object[] {files.toArray(), files.toArray()});
    var page = encodeValue(shape.key(), shape.value());
    var partitions = descriptor(page).partitions();
    assertThat(NativeRunfilesIdentityAdapter.inspectGraphForTesting(shape.value()).nodes())
        .isEqualTo(14);
    assertThat(partitions.get(5).children()).containsExactly(6, 9).inOrder();
    long used = budget.snapshot().usedBytes();
    Object detachedChild = shape.children()[0];
    shape.children()[0] = shape.children();
    var failure =
        assertThrows(
            IOException.class,
            () -> NativeRunfilesIdentityAdapter.inspectGraphForTesting(shape.value()));
    assertThat(failure).hasMessageThat().contains("Cyclic runfiles identity graph");
    // Production still lets the strict codec reject this malformed producer first.
    assertThrows(IOException.class, () -> encodeValue(shape.key(), shape.value()));
    assertThat(adapter.snapshot().pages()).isEqualTo(1);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(shape);
    Reference.reachabilityFence(detachedChild);
  }

  private static Object[] chain(ImmutableList<Artifact> files, int arrays) {
    Object[] children = files.toArray();
    for (int i = 1; i < arrays; i++) {
      children = new Object[] {children, files.getFirst()};
    }
    return children;
  }

  @Test
  public void iterativeWalkPreservesExactDepthBoundary() throws Exception {
    var allowed = shape("walk-depth", 29, files -> chain(files, 28));
    assertThat(NativeRunfilesIdentityAdapter.inspectGraphForTesting(allowed.value()).maximumDepth())
        .isEqualTo(32);
    var page = encodeValue(allowed.key(), allowed.value());
    assertThat(rich(reload(page)).getRunfilesTree())
        .isSameInstanceAs(rich(allowed.value()).getRunfilesTree());
    var denied = shape("walk-depth-overflow", 30, files -> chain(files, 29));
    long used = budget.snapshot().usedBytes();
    assertThat(
            assertThrows(
                IOException.class,
                () -> NativeRunfilesIdentityAdapter.inspectGraphForTesting(denied.value())))
        .hasMessageThat()
        .contains("too deep");
    assertThrows(IOException.class, () -> encodeValue(denied.key(), denied.value()));
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(allowed);
  }

  private static Object[] deeperSharedAlias(ImmutableList<Artifact> files, int extraDepth) {
    Object[] shared = chain(files, 14);
    Object[] deeper = shared;
    for (int i = 0; i < extraDepth; i++) {
      deeper = new Object[] {deeper, files.getFirst()};
    }
    return new Object[] {shared, deeper};
  }

  @Test
  public void laterDeeperSharedAliasIncludesItsEntireSubtreeAtExactDepthBoundary()
      throws Exception {
    var shape = shape("walk-deeper-alias", 29, files -> deeperSharedAlias(files, 13));
    var work = NativeRunfilesIdentityAdapter.inspectGraphForTesting(shape.value());
    assertThat(work.maximumDepth()).isEqualTo(32);
    assertThat(work.nodes()).isEqualTo(39);
    var page = encodeValue(shape.key(), shape.value());
    assertThat(work.examinedEdges())
        .isEqualTo(descriptor(page).partitions().stream().mapToInt(p -> p.children().size()).sum());
    var restored = reload(page);
    assertThat(rich(restored)).isSameInstanceAs(rich(shape.value()));
    Reference.reachabilityFence(shape);
  }

  @Test
  public void laterDeeperSharedAliasOverDepthLimitFailsBeforeIdentityAdmission() throws Exception {
    var shape = shape("walk-deeper-alias-overflow", 30, files -> deeperSharedAlias(files, 14));
    long before = budget.snapshot().usedBytes();
    assertThat(
            assertThrows(
                IOException.class,
                () -> NativeRunfilesIdentityAdapter.inspectGraphForTesting(shape.value())))
        .hasMessageThat()
        .contains("too deep");
    assertThat(assertThrows(IOException.class, () -> encodeValue(shape.key(), shape.value())))
        .hasMessageThat()
        .contains("too deep");
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(before);
  }

  private static Object[] denseEdges(ImmutableList<Artifact> files, int finalWidth) {
    Object[] branches = new Object[8];
    for (int i = 0; i < branches.length; i++) {
      Object[] branch = new Object[i == 7 ? finalWidth : 32];
      for (int j = 0; j < branch.length; j++) {
        branch[j] = files.get(j % 2);
      }
      branches[i] = branch;
    }
    return branches;
  }

  @Test
  public void iterativeWalkChargesRepeatedLeafEdgesAtExactEdgeBoundary() throws Exception {
    var allowed = shape("walk-edges", 3, files -> denseEdges(files, 9));
    var stats = NativeRunfilesIdentityAdapter.inspectGraphForTesting(allowed.value());
    assertThat(stats.examinedEdges()).isEqualTo(256);
    var page = encodeValue(allowed.key(), allowed.value());
    assertThat(descriptor(page).partitions().size()).isEqualTo(stats.nodes());
    var denied = shape("walk-edges-overflow", 3, files -> denseEdges(files, 10));
    long used = budget.snapshot().usedBytes();
    assertThat(
            assertThrows(
                IOException.class,
                () -> NativeRunfilesIdentityAdapter.inspectGraphForTesting(denied.value())))
        .hasMessageThat()
        .contains("edge limit");
    assertThrows(IOException.class, () -> encodeValue(denied.key(), denied.value()));
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(allowed);
  }

  @Test
  public void iterativeWalkRejectsWideArraysAndBoundedPathsWithoutAdmission() throws Exception {
    var wide =
        shape(
            "walk-wide",
            2,
            files -> {
              Object[] result = new Object[33];
              Arrays.fill(result, files.getFirst());
              result[32] = files.get(1);
              return result;
            });
    long used = budget.snapshot().usedBytes();
    assertThat(
            assertThrows(
                IOException.class,
                () -> NativeRunfilesIdentityAdapter.inspectGraphForTesting(wide.value())))
        .hasMessageThat()
        .contains("too wide");
    assertThrows(IOException.class, () -> encodeValue(wide.key(), wide.value()));
    for (String path : ImmutableList.of("x".repeat(257), "a/".repeat(16) + "x")) {
      var shape = shape("walk-path", 2, path, ImmutableList::toArray);
      assertThrows(
          IOException.class,
          () -> NativeRunfilesIdentityAdapter.inspectGraphForTesting(shape.value()));
      assertThrows(IOException.class, () -> encodeValue(shape.key(), shape.value()));
    }
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
  }

  private record ColdShape(Page page, ImmutableList<WeakReference<Object>> originals) {}

  private ColdShape coldShape() throws Exception {
    var shape =
        shape(
            "walk-cold",
            3,
            files -> {
              Object[] shared = files.toArray();
              return new Object[] {shared, shared};
            });
    var original = rich(shape.value());
    var tree = (RunfilesTreeImpl) original.getRunfilesTree();
    var runfiles = tree.serializationData().runfiles();
    var data = original.serializationData();
    var objects =
        ImmutableList.<Object>of(
            shape.value(),
            shape.value().getAllFileValues().keySet().iterator().next(),
            original,
            original.getMetadata(),
            tree,
            runfiles,
            runfiles.serializationData().artifacts(),
            runfiles.serializationData().cachedAllArtifacts(),
            shape.children(),
            shape.children()[0],
            data.files().get(0),
            data.files().get(1),
            data.fileValues().get(0),
            data.fileValues().get(1));
    return new ColdShape(
        encodeValue(shape.key(), shape.value()),
        objects.stream().map(WeakReference<Object>::new).collect(ImmutableList.toImmutableList()));
  }

  @Test(timeout = 60000)
  public void iterativePostorderRebuildsEntireColdClosureWithLinearStructuralWork()
      throws Exception {
    var cold = coldShape();
    for (var original : cold.originals()) {
      GcFinalization.awaitClear(original);
    }
    adapter.collect();
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    var page = cold.page();
    try (var attempt = adapter.newAttempt()) {
      var restored =
          adapter.restore(
              descriptor(page).owner(), page.key(), descriptor(page), page.bytes(), attempt);
      var runfiles =
          ((RunfilesTreeImpl) rich(restored).getRunfilesTree())
              .serializationData()
              .runfiles()
              .serializationData();
      Object[] children = (Object[]) runfiles.artifacts().getChildren();
      assertThat(children[0]).isSameInstanceAs(children[1]);
      assertThat(runfiles.cachedAllArtifacts().getChildren()).isSameInstanceAs(children);
      assertThat(((Object[]) children[0])[0])
          .isSameInstanceAs(rich(restored).serializationData().files().get(0));
      assertThat(((Object[]) children[0])[1])
          .isSameInstanceAs(rich(restored).serializationData().files().get(1));
      var stats = attempt.traversalForTesting();
      assertThat(stats.nodes()).isEqualTo(13);
      assertThat(stats.examinedEdges()).isEqualTo(19);
      assertThat(stats.reconstructionPasses()).isEqualTo(1);
      assertThat(stats.rebuildNodeVisits()).isEqualTo(13);
      assertThat(stats.rebuildEdgeVisits()).isEqualTo(19);
      assertThat(adapter.snapshot().livePartitions()).isEqualTo(13);
      Reference.reachabilityFence(restored);
    }
  }

  @Test(timeout = 60000)
  public void coldCanonicalAdmissionRefundsPartialStagingAndTransfersOnlyCommittedCharges()
      throws Exception {
    var cold = coldShape();
    for (var original : cold.originals()) {
      GcFinalization.awaitClear(original);
    }
    adapter.collect();
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    long retained = budget.snapshot().usedBytes();
    var page = cold.page();
    int partitions = descriptor(page).partitions().size();
    // The operation and attempt fit; exactly five of thirteen new slot charges fit. Failure
    // therefore exercises partially staged canonical admission, not the earlier workspace guard.
    long available = adapter.operationBytes() + 256 + 5 * 1024;
    try (var occupied = budget.tryAcquire(budget.snapshot().limitBytes() - retained - available)) {
      long before = budget.snapshot().usedBytes();
      var refundOutsideMonitor = new AtomicReference<Boolean>();
      budget
          .whenAvailable(budget.snapshot().limitBytes())
          .addListener(() -> refundOutsideMonitor.set(!Thread.holdsLock(adapter)), Runnable::run);
      assertThat(assertThrows(IOException.class, () -> reload(page)))
          .hasMessageThat()
          .contains("capacity exhausted");
      assertThat(refundOutsideMonitor.get()).isTrue();
      assertThat(adapter.snapshot().pages()).isEqualTo(1);
      assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(before);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(retained);
    var restored = reload(page);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(partitions);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(retained + 1024L * partitions);
    assertThat(rich(reload(page))).isSameInstanceAs(rich(restored));
    assertThat(budget.snapshot().usedBytes()).isEqualTo(retained + 1024L * partitions);
    adapter.retire(descriptor(page));
    // Page ownership ends, but each live raw canonical alias keeps its own slot charge.
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(partitions);
    assertThat(budget.snapshot().usedBytes())
        .isEqualTo(retained + 1024L * partitions - (1024L + 1024L * partitions));
    Reference.reachabilityFence(restored);
  }

  @Test
  public void equalButDistinctNativeObjectsStayDifferentPartitions() throws Exception {
    var first = produce("equal", sharedArtifacts());
    var second = produce("equal", sharedArtifacts());
    assertThat(rich(first.value())).isEqualTo(rich(second.value()));
    assertThat(first.producer().getRunfilesTree())
        .isNotSameInstanceAs(second.producer().getRunfilesTree());
    var a = encode(first);
    var b = encode(second);
    assertThat(partition(descriptor(a), Kind.TREE))
        .isNotEqualTo(partition(descriptor(b), Kind.TREE));
    assertThat(partition(descriptor(a), Kind.RICH))
        .isNotEqualTo(partition(descriptor(b), Kind.RICH));
    assertThat(partition(descriptor(a), Kind.PROXY))
        .isNotEqualTo(partition(descriptor(b), Kind.PROXY));
    assertThat(rich(reload(a)).getRunfilesTree())
        .isSameInstanceAs(first.producer().getRunfilesTree());
    assertThat(rich(reload(b)).getRunfilesTree())
        .isSameInstanceAs(second.producer().getRunfilesTree());
    assertThat(rich(reload(a)).getMetadata()).isSameInstanceAs(rich(first.value()).getMetadata());
    assertThat(rich(reload(b)).getMetadata()).isSameInstanceAs(rich(second.value()).getMetadata());
  }

  @Test
  public void publicationIndexVisitsSlotsAndNodesOnceWithoutCoalescingEqualNativeObjects()
      throws Exception {
    var shared = sharedArtifacts();
    var retained = new ArrayList<Produced>();
    var encoded = new ArrayList<Page>();
    var knownIds = new HashSet<Long>();
    for (int i = 0; i < 10; i++) {
      var produced = produce("indexed-" + i, shared);
      retained.add(produced);
      var page = encode(produced);
      encoded.add(page);
      descriptor(page).partitions().forEach(partition -> knownIds.add(partition.id()));
    }
    int slots = adapter.snapshot().livePartitions();
    assertThat(slots).isGreaterThan(64);
    assertThat(slots).isEqualTo(knownIds.size());
    var first = retained.getFirst();
    var originalDescriptor = descriptor(encoded.getFirst());
    var same = adapter.inspectPublicationMatchesForTesting(first.value());
    assertThat(same.slotsExamined()).isEqualTo(slots);
    assertThat(same.indexedIdentities()).isEqualTo(slots);
    assertThat(same.nodeLookups()).isEqualTo(originalDescriptor.partitions().size());
    assertThat(same.matches()).isEqualTo(same.nodeLookups());
    var repeated = descriptor(encode(first));
    assertThat(repeated.partitions()).isEqualTo(originalDescriptor.partitions());
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(slots);

    var equalButDistinct = produce("indexed-0", shared);
    assertThat(rich(equalButDistinct.value())).isEqualTo(rich(first.value()));
    assertThat(rich(equalButDistinct.value())).isNotSameInstanceAs(rich(first.value()));
    var mixed = adapter.inspectPublicationMatchesForTesting(equalButDistinct.value());
    assertThat(mixed.slotsExamined()).isEqualTo(slots);
    assertThat(mixed.indexedIdentities()).isEqualTo(slots);
    assertThat(mixed.matches()).isGreaterThan(0);
    assertThat(mixed.matches()).isLessThan(mixed.nodeLookups());
    var distinct = descriptor(encode(equalButDistinct));
    assertThat(mixed.nodeLookups()).isEqualTo(distinct.partitions().size());
    assertThat(distinct.partitions().stream().filter(p -> knownIds.contains(p.id())).count())
        .isEqualTo(mixed.matches());
    assertThat(partition(distinct, Kind.TREE)).isNotEqualTo(partition(repeated, Kind.TREE));
    assertThat(partition(distinct, Kind.RICH)).isNotEqualTo(partition(repeated, Kind.RICH));
    assertThat(partition(distinct, Kind.PROXY)).isNotEqualTo(partition(repeated, Kind.PROXY));
    // Inspection neither consumes IDs nor installs hidden identities.
    long lastKnownId = knownIds.stream().mapToLong(Long::longValue).max().orElseThrow();
    assertThat(
            distinct.partitions().stream()
                .filter(p -> !knownIds.contains(p.id()))
                .mapToLong(Partition::id)
                .min()
                .orElseThrow())
        .isEqualTo(lastKnownId + 1);
    Reference.reachabilityFence(retained);
    Reference.reachabilityFence(equalButDistinct);
  }

  private record RetainedOrphan(Orphan weak, AtomicReference<Produced> owner) {}

  private RetainedOrphan retainedOrphan(String name) throws Exception {
    var produced = produce(name, sharedArtifacts());
    return new RetainedOrphan(
        new Orphan(
            encode(produced),
            new WeakReference<>(produced.value()),
            new WeakReference<>(rich(produced.value())),
            new WeakReference<>(produced.producer().getRunfilesTree()),
            new WeakReference<>(rich(produced.value()).getMetadata())),
        new AtomicReference<>(produced));
  }

  @Test(timeout = 60000)
  public void publicationIndexReleasesUnrelatedAliasesBeforeWorkspaceRefundCallbacks()
      throws Exception {
    var unrelated = retainedOrphan("indexed-unrelated");
    var produced = produce("indexed-callback", sharedArtifacts());
    var callbacks = new AtomicInteger();
    var callbackFailure = new AtomicReference<Throwable>();
    adapter.setBeforePublishCommitForTesting(
        () -> {
          assertThat(unrelated.owner().get()).isNotNull();
          // Notification fires when publication closes its workspace, before publish returns. The
          // unrelated original stays live while matching runs, then only this callback releases it.
          budget
              .whenAvailable(budget.snapshot().limitBytes())
              .addListener(
                  () -> {
                    try {
                      unrelated.owner().set(null);
                      awaitCollection(unrelated.weak());
                      adapter.collect();
                      callbacks.incrementAndGet();
                    } catch (Throwable failure) {
                      callbackFailure.set(failure);
                    }
                  },
                  Runnable::run);
        });
    var page = encode(produced);
    adapter.setBeforePublishCommitForTesting(() -> {});
    assertThat(callbackFailure.get()).isNull();
    assertThat(callbacks.get()).isEqualTo(1);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(adapter.snapshot().pages()).isEqualTo(2);
    assertThat(rich(reload(page))).isSameInstanceAs(rich(produced.value()));
    // The page remains authenticated after all of its original envelope/tree/proxy aliases die.
    assertThat(reload(unrelated.weak().page())).isNotNull();
    Reference.reachabilityFence(produced);
  }

  private static ActionExecutionValue cachedMappingValue(
      ActionExecutionValue original, Runfiles runfiles, boolean emptyInputs) {
    var data = ((RunfilesTreeImpl) rich(original).getRunfilesTree()).serializationData();
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                data.execPath(), runfiles, null, null, false, true, data.runfileSymlinksMode()));
    var rich =
        emptyInputs
            ? new RunfilesArtifactValue(
                tree,
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of())
            : rich(original).withOverriddenRunfilesTree(tree);
    return ActionExecutionValue.create(
        original.getAllFileValues(),
        ImmutableMap.of(),
        rich,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  @Test
  public void orderedMappingValidationPreservesNativeNullAndRejectsSameSizePathChange()
      throws Exception {
    var produced = produce("ordered-null", sharedArtifacts());
    var empty =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                NestedSetBuilder.emptySet(Order.COMPILE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER)));
    var value = cachedMappingValue(produced.value(), empty, true);
    var tree = (RunfilesTreeImpl) rich(value).getRunfilesTree();
    var mapping = tree.getMapping();
    var placeholder = PathFragment.create("workspace/.runfile");
    assertThat(mapping).containsExactly(placeholder, null);
    var page = encodeValue(produced.key(), value);
    assertThat(rich(reload(page)).getRunfilesTree().getMapping()).isSameInstanceAs(mapping);
    long used = budget.snapshot().usedBytes();
    mapping.put(placeholder, rich(produced.value()).serializationData().files().getFirst());
    assertThrows(IOException.class, () -> reload(page));
    mapping.put(placeholder, null);
    assertThat(rich(reload(page)).getRunfilesTree().getMapping()).isSameInstanceAs(mapping);
    mapping.remove(placeholder);
    mapping.put(PathFragment.create("workspace/.different"), null);
    assertThat(mapping).hasSize(1);
    assertThrows(IOException.class, () -> reload(page));
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(value);
    Reference.reachabilityFence(mapping);
    Reference.reachabilityFence(produced);
  }

  @Test
  public void orderedMappingValidationRejectsEqualButNoncanonicalArtifact() throws Exception {
    var produced = produce("ordered-artifact", sharedArtifacts());
    var runfiles =
        ((RunfilesTreeImpl) rich(produced.value()).getRunfilesTree())
            .serializationData()
            .runfiles();
    var value = cachedMappingValue(produced.value(), runfiles, false);
    var mapping = rich(value).getRunfilesTree().getMapping();
    var page = encodeValue(produced.key(), value);
    var first = mapping.entrySet().iterator().next();
    Artifact canonical = first.getValue();
    var equal =
        new SourceArtifact(canonical.getRoot(), canonical.getExecPath(), ArtifactOwner.NULL_OWNER);
    assertThat(equal).isEqualTo(canonical);
    assertThat(equal).isNotSameInstanceAs(canonical);
    long used = budget.snapshot().usedBytes();
    first.setValue(equal);
    assertThrows(IOException.class, () -> reload(page));
    first.setValue(canonical);
    assertThat(rich(reload(page)).getRunfilesTree().getMapping()).isSameInstanceAs(mapping);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(value);
    Reference.reachabilityFence(mapping);
    Reference.reachabilityFence(produced);
  }

  @Test
  public void nativeMetadataCopyRequiresExactComputedProxyAndKeepsImmutableFields() {
    var produced = produce("proxy-copy", sharedArtifacts());
    var original = rich(produced.value());
    var originalProxy = original.getMetadata();
    var canonical = FileArtifactValue.createSymlinkTreeProxy(originalProxy.getDigest().clone());
    var copy = original.withCanonicalMetadataForSerialization(canonical);
    assertThat(copy).isEqualTo(original);
    assertThat(copy).isNotSameInstanceAs(original);
    assertThat(copy.getMetadata()).isSameInstanceAs(canonical);
    assertThat(original.getMetadata()).isSameInstanceAs(originalProxy);
    assertThat(copy.getRunfilesTree()).isSameInstanceAs(original.getRunfilesTree());
    assertThat(copy.serializationData().files())
        .isSameInstanceAs(original.serializationData().files());
    assertThat(copy.serializationData().fileValues())
        .isSameInstanceAs(original.serializationData().fileValues());
    assertThat(copy.withCanonicalMetadataForSerialization(canonical)).isSameInstanceAs(copy);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            original.withCanonicalMetadataForSerialization(
                FileArtifactValue.createSymlinkTreeProxy(new byte[] {0})));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            original.withCanonicalMetadataForSerialization(
                FileArtifactValue.createForNormalFile(originalProxy.getDigest(), null, 0)));
  }

  @Test
  public void nativeGeneratedCodecStillUsesOriginalConstructorAndWireFields() throws Exception {
    var produced = produce("native-serialization", sharedArtifacts());
    var original = rich(produced.value());
    var canonical =
        FileArtifactValue.createSymlinkTreeProxy(original.getMetadata().getDigest().clone());
    var copy = original.withCanonicalMetadataForSerialization(canonical);
    var data = original.serializationData();
    // Isolate the generated RunfilesArtifactValue codec. Its existing native child values are
    // reference constants here; this checks constructor selection and wire fields, not graph
    // paging.
    var registry =
        AutoRegistry.get()
            .getBuilder()
            .addReferenceConstant(data.runfilesTree())
            .addReferenceConstant(data.files())
            .addReferenceConstant(data.fileValues())
            .build();
    var nativeCodecs = new ObjectCodecs(registry);
    var originalBytes = nativeCodecs.serializeMemoized(original);
    var copyBytes = nativeCodecs.serializeMemoized(copy);
    assertThat(copyBytes).isEqualTo(originalBytes);
    var restored = (RunfilesArtifactValue) nativeCodecs.deserializeMemoized(copyBytes);
    assertThat(restored).isEqualTo(original);
    assertThat(restored.getRunfilesTree()).isSameInstanceAs(data.runfilesTree());
    assertThat(restored.getMetadata()).isEqualTo(original.getMetadata());
    assertThat(restored.getMetadata()).isNotSameInstanceAs(canonical);
    assertThat(restored.getMetadata().getClass()).isEqualTo(canonical.getClass());
  }

  @Test
  public void nativeMetadataCopyDoesNotRepeatMappingOrDigestComputation() {
    var produced = produce("no-proxy-recompute", sharedArtifacts());
    var data = rich(produced.value()).serializationData();
    var treeData = ((RunfilesTreeImpl) data.runfilesTree()).serializationData();
    var mappingCalls = new AtomicInteger();
    // This observes only the native immutable-copy seam. The adapter still rejects custom trees.
    var observedTree =
        new RunfilesTreeImpl(treeData.execPath(), treeData.runfiles()) {
          @Override
          public SortedMap<PathFragment, Artifact> getMapping() {
            assertThat(mappingCalls.incrementAndGet()).isEqualTo(1);
            return super.getMapping();
          }
        };
    var nativeValue =
        new RunfilesArtifactValue(
            observedTree,
            data.files(),
            data.fileValues(),
            data.trees(),
            data.treeValues(),
            data.filesets(),
            data.filesetValues());
    var canonical =
        FileArtifactValue.createSymlinkTreeProxy(nativeValue.getMetadata().getDigest().clone());
    var copy = nativeValue.withCanonicalMetadataForSerialization(canonical);
    assertThat(copy.getMetadata()).isSameInstanceAs(canonical);
    assertThat(copy.getRunfilesTree()).isSameInstanceAs(observedTree);
    assertThat(mappingCalls.get()).isEqualTo(1);
  }

  @Test
  public void inconsistentOriginalProxyIsRejectedBeforePublicationAndRefundsAdmission()
      throws Exception {
    var produced = produce("proxy-before-publication", sharedArtifacts());
    byte[] digest = rich(produced.value()).getMetadata().getDigest();
    long before = budget.snapshot().usedBytes();
    digest[0] ^= 1;
    try {
      var failure = assertThrows(IOException.class, () -> encode(produced));
      assertThat(failure).hasMessageThat().contains("original metadata proxy is inconsistent");
      assertThat(adapter.snapshot().pages()).isEqualTo(0);
      assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(before);
    } finally {
      digest[0] ^= 1;
    }
    var page = encode(produced);
    assertThat(rich(reload(page)).getMetadata())
        .isSameInstanceAs(rich(produced.value()).getMetadata());
  }

  @Test
  public void alteredLiveProxyRejectsRestoreEvenWithRetainedRichShortcut() throws Exception {
    var produced = produce("proxy-mutation", sharedArtifacts());
    var page = encode(produced);
    byte[] digest = rich(produced.value()).getMetadata().getDigest();
    // Deliberate native contract violation to prove malformed live canonical state fails closed.
    digest[0] ^= 1;
    try {
      var failure = assertThrows(IOException.class, () -> reload(page));
      assertThat(failure).hasMessageThat().contains("metadata proxy changed");
    } finally {
      digest[0] ^= 1;
    }
    assertThat(rich(reload(page)).getMetadata())
        .isSameInstanceAs(rich(produced.value()).getMetadata());
  }

  @Test(timeout = 60000)
  public void sharedPartitionUsesEachPagesDistinctIndicesAndChildPositions() throws Exception {
    var fixture = shiftedPages();
    Descriptor first = descriptor(fixture.first().page());
    Descriptor second = descriptor(fixture.second().page());
    int firstSharedIndex = artifactArray(first).children().get(0);
    int secondParentIndex = artifactArray(second).children().get(0);
    int secondSharedIndex = second.partitions().get(secondParentIndex).children().get(1);
    Partition firstShared = first.partitions().get(firstSharedIndex);
    Partition secondShared = second.partitions().get(secondSharedIndex);
    assertThat(firstShared.kind()).isEqualTo(Kind.ARRAY);
    assertThat(secondShared.kind()).isEqualTo(Kind.ARRAY);
    assertThat(firstShared.id()).isEqualTo(secondShared.id());
    assertThat(firstSharedIndex).isNotEqualTo(secondSharedIndex);
    assertThat(firstShared.children()).isNotEqualTo(secondShared.children());
    // The shared array is child zero in the first page, but child one of an extra parent in
    // the second. Neither the array's index nor its leaf indices are global partition IDs.
    assertThat(artifactArray(first).children().indexOf(firstSharedIndex)).isEqualTo(0);
    assertThat(second.partitions().get(secondParentIndex).children().indexOf(secondSharedIndex))
        .isEqualTo(1);

    awaitCollection(fixture.first());
    awaitCollection(fixture.second());
    adapter.collect();
    // Force reconstruction of both tree/rich wrappers; only their shared native array survives.
    var restoredFirst = reload(fixture.first().page());
    var restoredSecond = reload(fixture.second().page());
    Object[] firstRoot =
        (Object[])
            rich(restoredFirst)
                .getRunfilesTree()
                .getArtifactsAtCanonicalLocationsForLogging()
                .getChildren();
    Object[] secondRoot =
        (Object[])
            rich(restoredSecond)
                .getRunfilesTree()
                .getArtifactsAtCanonicalLocationsForLogging()
                .getChildren();
    assertThat(firstRoot[0]).isSameInstanceAs(fixture.shared());
    assertThat(((Object[]) secondRoot[0])[1]).isSameInstanceAs(fixture.shared());
    Reference.reachabilityFence(restoredFirst);
    Reference.reachabilityFence(restoredSecond);
  }

  private static Partition artifactArray(Descriptor descriptor) {
    Partition runfiles =
        descriptor.partitions().stream()
            .filter(p -> p.kind() == Kind.RUNFILES)
            .findFirst()
            .orElseThrow();
    Partition artifacts = descriptor.partitions().get(runfiles.children().get(0));
    assertThat(artifacts.kind()).isEqualTo(Kind.SET);
    Partition array = descriptor.partitions().get(artifacts.children().get(0));
    assertThat(array.kind()).isEqualTo(Kind.ARRAY);
    return array;
  }

  private record ShiftedPages(Orphan first, Orphan second, Object[] shared) {}

  private ShiftedPages shiftedPages() throws Exception {
    var shared = sharedArtifacts();
    Object[] rawShared = (Object[]) shared.getChildren();
    Artifact prefix =
        new SourceArtifact(
            shared.getLeaves().get(0).getRoot(),
            PathFragment.create("shifted/prefix"),
            ArtifactOwner.NULL_OWNER);
    var shifted =
        NestedSet.<Artifact>forDeserialization(
            Order.COMPILE_ORDER, 3, new Object[] {prefix, rawShared}, null, 0);
    var first = produce("index-first", shared);
    var second = produce("index-second", shifted);
    return new ShiftedPages(
        new Orphan(
            encode(first),
            new WeakReference<>(first.value()),
            new WeakReference<>(rich(first.value())),
            new WeakReference<>(first.producer().getRunfilesTree()),
            new WeakReference<>(rich(first.value()).getMetadata())),
        new Orphan(
            encode(second),
            new WeakReference<>(second.value()),
            new WeakReference<>(rich(second.value())),
            new WeakReference<>(second.producer().getRunfilesTree()),
            new WeakReference<>(rich(second.value()).getMetadata())),
        rawShared);
  }

  private static Descriptor altered(
      Descriptor d,
      IdentityNamespace namespace,
      String codec,
      Digest candidate,
      ImmutableList<Partition> partitions) {
    return new Descriptor(
        namespace,
        d.owner(),
        d.pageId(),
        codec,
        candidate,
        d.certificate(),
        d.encodedBytes(),
        partitions);
  }

  @Test
  public void graphGenerationZeroRemainsRejected() throws Exception {
    var produced = produce("zero-generation", sharedArtifacts());
    long before = budget.snapshot().usedBytes();
    assertThrows(
        IOException.class,
        () ->
            adapter.publish(
                new GraphOwner(NAMESPACE.ownerEpoch(), 1, 0), produced.key(), produced.value()));
    assertThat(budget.snapshot().usedBytes()).isEqualTo(before);
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
  }

  @Test
  public void actionOwnerIsDistinctAndWorkspaceMustBelongToAccountedRoot() throws Exception {
    var produced = produce("typed-action", sharedArtifacts());
    var root = new ByteBudget(192L << 20);
    try (var retained = root.tryAcquire(2L << 20)) {
      var namespace = new ActionNamespace(UUID.randomUUID(), UUID.randomUUID());
      try (var action =
          new NativeRunfilesIdentityAdapter(
              codec(), namespace, retained.subBudget(2L << 20), 256, 16, 4 << 20)) {
        var owner =
            new ActionPublicationOwner(namespace.ownerEpoch(), 1, new Digest("ab".repeat(32)));
        assertThrows(
            IOException.class,
            () ->
                action.publish(
                    owner,
                    produced.key(),
                    produced.value(),
                    new ByteBudget(action.operationBytes())));
        try (var work = root.tryAcquire(action.operationBytes())) {
          var workspace = work.subBudget(action.operationBytes());
          var published = action.publish(owner, produced.key(), produced.value(), workspace);
          assertThat(published.descriptor().owner()).isEqualTo(owner);
          assertThat(published.descriptor().namespace()).isEqualTo(namespace);
          try (var attempt = action.newAttempt()) {
            assertThat(
                    assertThrows(
                        IOException.class,
                        () ->
                            action.restore(
                                new GraphPublicationOwner(
                                    new GraphOwner(namespace.ownerEpoch(), 1, 1)),
                                produced.key(),
                                published.descriptor(),
                                published.bytes(),
                                attempt,
                                workspace)))
                .hasMessageThat()
                .contains("binding mismatch");
          }
          action.retire(published.descriptor());
        }
      }
    }
    assertThat(root.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void wrongOwnerNamespaceCodecCandidateKindAndPartitionAreRejected() throws Exception {
    var produced = produce("bindings", sharedArtifacts());
    var page = encode(produced);
    var d = descriptor(page);
    long used = budget.snapshot().usedBytes();
    assertThrows(
        IOException.class, () -> adapter.restore(nextOwner(), page.key(), d, page.bytes()));
    var other = produce("other-key", sharedArtifacts());
    assertThrows(IOException.class, () -> adapter.restore(d.owner(), other.key(), d, page.bytes()));
    var first = d.partitions().get(0);
    var kinds =
        ImmutableList.<Partition>builder()
            .add(new Partition(Kind.RICH, first.id(), first.nativeClass(), first.children()))
            .addAll(d.partitions().subList(1, d.partitions().size()))
            .build();
    var ids =
        ImmutableList.<Partition>builder()
            .add(new Partition(first.kind(), Long.MAX_VALUE, first.nativeClass(), first.children()))
            .addAll(d.partitions().subList(1, d.partitions().size()))
            .build();
    for (Descriptor bad :
        ImmutableList.of(
            altered(
                d,
                new GraphIdentityNamespace(
                    new GraphNamespace(UUID.randomUUID(), UUID.randomUUID())),
                d.codec(),
                d.candidate(),
                d.partitions()),
            altered(d, d.namespace(), "wrong-codec", d.candidate(), d.partitions()),
            altered(d, d.namespace(), d.codec(), new Digest("00".repeat(32)), d.partitions()),
            altered(d, d.namespace(), d.codec(), d.candidate(), kinds),
            altered(d, d.namespace(), d.codec(), d.candidate(), ids))) {
      assertThrows(
          IOException.class, () -> adapter.restore(d.owner(), page.key(), bad, page.bytes()));
    }
    byte[] corrupt = page.bytes().clone();
    corrupt[corrupt.length - 1] ^= 1;
    assertThrows(IOException.class, () -> adapter.restore(d.owner(), page.key(), d, corrupt));
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(produced);
  }

  @Test
  public void independentAuthoritiesCannotExchangeEqualPayloadDescriptors() throws Exception {
    var first = produce("authority", sharedArtifacts());
    var second = produce("authority", sharedArtifacts());
    GraphOwner owner = nextOwner();
    var a = adapter.publish(owner, first.key(), first.value());
    try (var another = newAdapter(256, 16, 4 << 20)) {
      var b = another.publish(owner, second.key(), second.value());
      assertThat(a.bytes()).isEqualTo(b.bytes());
      assertThat(a.descriptor().certificate()).isNotEqualTo(b.descriptor().certificate());
      assertThrows(
          IOException.class, () -> another.restore(owner, second.key(), a.descriptor(), a.bytes()));
      assertThrows(
          IOException.class, () -> adapter.restore(owner, first.key(), b.descriptor(), b.bytes()));
    }
  }

  @Test
  public void livePartitionSaturationRejectsAdmissionEvenAfterPageRetirement() throws Exception {
    var first = produce("full", sharedArtifacts());
    var initial = encode(first);
    int capacity = descriptor(initial).partitions().size();
    adapter.close();
    adapter = newAdapter(capacity, 16, 4 << 20);
    var page = encode(first);
    var second = produce("does-not-fit", sharedArtifacts());
    long used = budget.snapshot().usedBytes();
    assertThrows(IOException.class, () -> encode(second));
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(capacity);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    assertThat(rich(reload(page)).getRunfilesTree())
        .isSameInstanceAs(first.producer().getRunfilesTree());
    adapter.retire(descriptor(page));
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(capacity);
    assertThrows(IOException.class, () -> encode(second));
    assertThrows(IOException.class, () -> reload(page));
    Reference.reachabilityFence(first);
  }

  @Test
  public void pageAndAttemptCapsAreIndependentAndRefundFailedAdmissions() throws Exception {
    adapter.close();
    adapter = newAdapter(256, 1, 4 << 20);
    var produced = produce("one-page", sharedArtifacts());
    encode(produced);
    long used = budget.snapshot().usedBytes();
    assertThrows(IOException.class, () -> encode(produce("another-page", sharedArtifacts())));
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    try (var a = adapter.newAttempt();
        var b = adapter.newAttempt();
        var c = adapter.newAttempt();
        var d = adapter.newAttempt()) {
      assertThrows(IOException.class, adapter::newAttempt);
      assertThat(adapter.snapshot().attempts()).isEqualTo(4);
    }
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(produced);
  }

  @Test
  public void adapterRecordLimitRejectsBeforeOuterBufferGrowsPastIt() throws Exception {
    adapter.close();
    adapter = newAdapter(256, 16, 256); // The strict codec itself permits four MiB.
    var produced = produce("record-bound", sharedArtifacts());
    long used = budget.snapshot().usedBytes();
    var failure = assertThrows(IOException.class, () -> encode(produced));
    Throwable cause = failure;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    assertThat(cause).isInstanceOf(IOException.class);
    assertThat(cause).hasMessageThat().contains("record exceeds limit");
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
  }

  @Test
  public void insufficientWorkingBudgetAdmitsNoDescriptor() throws Exception {
    var tiny = new ByteBudget(1L << 20);
    var produced = produce("budget", sharedArtifacts());
    try (var bounded =
        new NativeRunfilesIdentityAdapter(codec(), NAMESPACE, tiny, 256, 16, 4 << 20)) {
      assertThrows(
          IOException.class, () -> bounded.publish(nextOwner(), produced.key(), produced.value()));
      assertThat(bounded.snapshot().pages()).isEqualTo(0);
      assertThat(bounded.snapshot().livePartitions()).isEqualTo(0);
    }
    assertThat(tiny.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void legalNativePolicyMutationRejectsOldGenerationEvenThroughLiveTree() throws Exception {
    var produced = produce("mutable-policy", sharedArtifacts());
    var page = encode(produced);
    var runfiles =
        ((RunfilesTreeImpl) produced.producer().getRunfilesTree()).serializationData().runfiles();
    var changed =
        runfiles.serializationData().conflictPolicy() == Runfiles.ConflictPolicy.WARN
            ? Runfiles.ConflictPolicy.ERROR
            : Runfiles.ConflictPolicy.WARN;
    runfiles.setConflictPolicy(changed);
    var newer = encode(produced);
    var failure = assertThrows(IOException.class, () -> reload(page));
    assertThat(failure).hasMessageThat().contains("conflict policy changed");
    assertThat(rich(reload(newer)).getRunfilesTree())
        .isSameInstanceAs(produced.producer().getRunfilesTree());
  }

  @Test
  public void mutationAtPrecommitHookIsDetectedWithoutInstallingResult() throws Exception {
    var produced = produce("mutable-commit", sharedArtifacts());
    var page = encode(produced);
    var runfiles =
        ((RunfilesTreeImpl) produced.producer().getRunfilesTree()).serializationData().runfiles();
    var changed =
        runfiles.serializationData().conflictPolicy() == Runfiles.ConflictPolicy.WARN
            ? Runfiles.ConflictPolicy.ERROR
            : Runfiles.ConflictPolicy.WARN;
    long used = budget.snapshot().usedBytes();
    adapter.setBeforeRestoreCommitForTesting(() -> runfiles.setConflictPolicy(changed));
    assertThrows(IOException.class, () -> reload(page));
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
  }

  private record Orphan(
      Page page,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich,
      WeakReference<RunfilesTree> tree,
      WeakReference<FileArtifactValue> proxy) {}

  private Orphan orphan(String name) throws Exception {
    var produced = produce(name, sharedArtifacts());
    return new Orphan(
        encode(produced),
        new WeakReference<>(produced.value()),
        new WeakReference<>(rich(produced.value())),
        new WeakReference<>(produced.producer().getRunfilesTree()),
        new WeakReference<>(rich(produced.value()).getMetadata()));
  }

  private static void awaitCollection(Orphan orphan) {
    GcFinalization.awaitClear(orphan.envelope());
    GcFinalization.awaitClear(orphan.rich());
    GcFinalization.awaitClear(orphan.tree());
    GcFinalization.awaitClear(orphan.proxy());
  }

  @Test(timeout = 60000)
  public void noStrongOriginalRetentionAndDeadRefundOccursOnce() throws Exception {
    var orphan = orphan("collect");
    int admitted = descriptor(orphan.page()).partitions().size();
    awaitCollection(orphan);
    var after = adapter.snapshot();
    assertThat(after.livePartitions()).isLessThan(admitted);
    long used = budget.snapshot().usedBytes();
    adapter.collect();
    adapter.collect();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    var restored = reload(orphan.page());
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(admitted);
    assertThat(rich(reload(orphan.page()))).isSameInstanceAs(rich(restored));
    Reference.reachabilityFence(restored);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static void shutdown(ExecutorService executor) throws InterruptedException {
    executor.shutdownNow();
    assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
  }

  private static void assertRestoreFailed(Future<?> future) {
    var failure = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
    assertThat(failure).hasCauseThat().isInstanceOf(IOException.class);
  }

  @Test(timeout = 60000)
  public void concurrentRestoreCommitsOneCanonicalNativeClosure() throws Exception {
    var orphan = orphan("race");
    awaitCollection(orphan);
    var barrier = new CyclicBarrier(2);
    adapter.setBeforeRestoreCommitForTesting(
        () -> {
          try {
            barrier.await(10, TimeUnit.SECONDS);
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });
    var executor = Executors.newFixedThreadPool(2);
    try {
      var a = executor.submit(() -> reload(orphan.page()));
      var b = executor.submit(() -> reload(orphan.page()));
      var first = a.get(20, TimeUnit.SECONDS);
      var second = b.get(20, TimeUnit.SECONDS);
      assertThat(rich(first)).isSameInstanceAs(rich(second));
      assertThat(rich(first).getRunfilesTree()).isSameInstanceAs(rich(second).getRunfilesTree());
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
      assertThat(adapter.snapshot().livePartitions())
          .isEqualTo(descriptor(orphan.page()).partitions().size());
    } finally {
      adapter.setBeforeRestoreCommitForTesting(() -> {});
      shutdown(executor);
    }
  }

  @Test
  public void cancellingBeforeStartRefundsAndCannotRestore() throws Exception {
    var produced = produce("pre-cancel", sharedArtifacts());
    var page = encode(produced);
    var d = descriptor(page);
    long used = budget.snapshot().usedBytes();
    var attempt = adapter.newAttempt();
    attempt.cancel();
    attempt.cancel();
    assertThrows(
        IOException.class, () -> adapter.restore(d.owner(), page.key(), d, page.bytes(), attempt));
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(produced);
  }

  @Test
  public void cancellationBeforeCommitCannotExposeResultOrLeakAttempt() throws Exception {
    var produced = produce("cancel", sharedArtifacts());
    var page = encode(produced);
    var d = descriptor(page);
    long used = budget.snapshot().usedBytes();
    var reached = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    adapter.setBeforeRestoreCommitForTesting(
        () -> {
          reached.countDown();
          await(release);
        });
    var executor = Executors.newSingleThreadExecutor();
    try (var attempt = adapter.newAttempt()) {
      var future =
          executor.submit(() -> adapter.restore(d.owner(), page.key(), d, page.bytes(), attempt));
      await(reached);
      attempt.cancel();
      release.countDown();
      assertRestoreFailed(future);
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    } finally {
      release.countDown();
      shutdown(executor);
    }
    Reference.reachabilityFence(produced);
  }

  @Test
  public void pageRetirementBeforeCommitRejectsPendingRestore() throws Exception {
    var produced = produce("retire", sharedArtifacts());
    var page = encode(produced);
    var reached = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    adapter.setBeforeRestoreCommitForTesting(
        () -> {
          reached.countDown();
          await(release);
        });
    var executor = Executors.newSingleThreadExecutor();
    try {
      var future = executor.submit(() -> reload(page));
      await(reached);
      adapter.retire(descriptor(page));
      release.countDown();
      assertRestoreFailed(future);
      assertThat(adapter.snapshot().pages()).isEqualTo(0);
      assertThat(adapter.snapshot().livePartitions())
          .isEqualTo(descriptor(page).partitions().size());
    } finally {
      release.countDown();
      shutdown(executor);
    }
    Reference.reachabilityFence(produced);
  }

  @Test
  public void closeKeepsOwnershipUntilCancelledRunningRestoreRetires() throws Exception {
    var produced = produce("close", sharedArtifacts());
    var page = encode(produced);
    var reached = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    adapter.setBeforeRestoreCommitForTesting(
        () -> {
          reached.countDown();
          await(release);
        });
    var executor = Executors.newSingleThreadExecutor();
    try {
      var future = executor.submit(() -> reload(page));
      await(reached);
      assertThrows(IOException.class, adapter::close);
      assertThat(adapter.snapshot().closed()).isTrue();
      assertThat(adapter.snapshot().attempts()).isEqualTo(1);
      assertThat(budget.snapshot().usedBytes()).isGreaterThan(0);
      assertThrows(IOException.class, adapter::newAttempt);
      release.countDown();
      assertRestoreFailed(future);
      adapter.close();
      adapter.close();
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    } finally {
      release.countDown();
      shutdown(executor);
    }
    Reference.reachabilityFence(produced);
  }

  @Test
  public void closeKeepsOwnershipUntilCancelledPublicationRetires() throws Exception {
    var prior = produce("publish-close-prior", sharedArtifacts());
    encode(prior);
    assertThat(adapter.snapshot().pages()).isEqualTo(1);
    int priorPartitions = adapter.snapshot().livePartitions();
    long priorBytes = budget.snapshot().usedBytes();
    var produced = produce("publish-close", sharedArtifacts());
    var reached = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    adapter.setBeforePublishCommitForTesting(
        () -> {
          reached.countDown();
          await(release);
        });
    var executor = Executors.newSingleThreadExecutor();
    try {
      var future = executor.submit(() -> encode(produced));
      await(reached);
      long pendingBytes = budget.snapshot().usedBytes();
      assertThat(assertThrows(IOException.class, adapter::close))
          .hasMessageThat()
          .contains("operations still retiring");
      // Failed close cancels the publication but retains every existing owner until that attempt
      // settles. No new page has committed, and none of the prior page's charges can be refunded.
      assertThat(adapter.snapshot().closed()).isTrue();
      assertThat(adapter.snapshot().pages()).isEqualTo(1);
      assertThat(adapter.snapshot().livePartitions()).isEqualTo(priorPartitions);
      assertThat(adapter.snapshot().attempts()).isEqualTo(1);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(pendingBytes);
      release.countDown();
      assertRestoreFailed(future);
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
      assertThat(adapter.snapshot().pages()).isEqualTo(1);
      assertThat(adapter.snapshot().livePartitions()).isEqualTo(priorPartitions);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(priorBytes);
      adapter.close();
      assertThat(adapter.snapshot().pages()).isEqualTo(0);
      assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    } finally {
      release.countDown();
      shutdown(executor);
    }
    Reference.reachabilityFence(prior);
    Reference.reachabilityFence(produced);
  }
}
