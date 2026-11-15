// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionInputMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.actions.RunfilesTreeAction;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl.MappingCache;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ActionInputMetadataProvider;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Descriptor;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Kind;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Finite cache-enabled native aliases; no pager or workload coverage is implied. */
@RunWith(JUnit4.class)
public final class NativeRunfilesMappingIdentityTest extends NativeRunfilesIdentityObserverTest {
  private static final GraphNamespace NAMESPACE =
      new GraphNamespace(
          UUID.fromString("00000000-0000-0000-0000-000000000041"),
          UUID.fromString("00000000-0000-0000-0000-000000000042"));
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
  protected Produced produce(String name, NestedSet<Artifact> shared) {
    var original = super.produce(name, shared);
    var data = ((RunfilesTreeImpl) original.producer().getRunfilesTree()).serializationData();
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                data.execPath(),
                data.runfiles(),
                data.repoMappingManifest(),
                data.originatingTargetRoot(),
                data.buildRunfileLinks(),
                true,
                data.runfileSymlinksMode()));
    var producer =
        new RunfilesTreeAction(
            ActionsTestUtil.NULL_ACTION_OWNER,
            tree,
            tree.getArtifacts(),
            ImmutableSet.copyOf(original.value().getAllFileValues().keySet()));
    var inputs = new ActionInputMap(4);
    rich(original.value()).forEachFile(inputs::put);
    var reconstructed =
        (RunfilesArtifactValue)
            producer.reconstructRichDataOnActionCacheHit(new ActionInputMetadataProvider(inputs));
    assertThat(reconstructed.getRunfilesTree()).isSameInstanceAs(tree);
    return new Produced(original.key(), producer, envelope(original.value(), reconstructed));
  }

  private static ActionExecutionValue envelope(
      ActionExecutionValue original, RunfilesArtifactValue rich) {
    return ActionExecutionValue.create(
        original.getAllFileValues(),
        ImmutableMap.of(),
        rich,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  @Override
  protected Page encodeValue(ActionLookupData key, ActionExecutionValue value) throws Exception {
    var owner = new GraphOwner(NAMESPACE.ownerEpoch(), ++generation, generation);
    var published = adapter.publish(owner, key, value);
    return new Page(key, published.bytes(), published.descriptor());
  }

  private Page encode(Produced produced) throws Exception {
    return encodeValue(produced.key(), produced.value());
  }

  private static Descriptor descriptor(Page page) {
    return (Descriptor) page.attachment();
  }

  @Override
  protected ActionExecutionValue reload(Page page) throws Exception {
    var descriptor = descriptor(page);
    return adapter.restore(descriptor.owner(), page.key(), descriptor, page.bytes());
  }

  private record MappingAlias(
      Page page,
      SortedMap<PathFragment, Artifact> mapping,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich,
      WeakReference<RunfilesTree> tree,
      WeakReference<MappingCache> cell) {}

  private MappingAlias retainOnlyMapping(String name, boolean replaceAfterPublication)
      throws Exception {
    var produced = produce(name, sharedArtifacts());
    var tree = (RunfilesTreeImpl) produced.producer().getRunfilesTree();
    // Retain the first alias through publication in the ordinary case. The replacement case
    // deliberately keeps only a weak reference until the old map has actually been collected.
    SortedMap<PathFragment, Artifact> mapping = replaceAfterPublication ? null : tree.getMapping();
    var originalMap = new WeakReference<>(tree.getMapping());
    var page = encode(produced);
    if (replaceAfterPublication) {
      GcFinalization.awaitClear(originalMap);
      assertThat(tree.mappingCacheForSerialization().peek()).isNull();
      mapping = tree.getMapping();
    }
    return new MappingAlias(
        page,
        mapping,
        new WeakReference<>(produced.value()),
        new WeakReference<>(rich(produced.value())),
        new WeakReference<>(tree),
        new WeakReference<>(tree.mappingCacheForSerialization()));
  }

  private static void awaitOriginalCollection(MappingAlias alias) {
    GcFinalization.awaitClear(alias.envelope());
    GcFinalization.awaitClear(alias.rich());
    GcFinalization.awaitClear(alias.tree());
    Reference.reachabilityFence(alias.mapping());
  }

  private void assertRestoredMapping(MappingAlias alias) throws Exception {
    var restored = (RunfilesTreeImpl) rich(reload(alias.page())).getRunfilesTree();
    assertThat(restored.isMappingCached()).isTrue();
    assertThat(restored.mappingCacheForSerialization()).isSameInstanceAs(alias.cell().get());
    assertThat(restored.getMapping()).isSameInstanceAs(alias.mapping());
    assertThat(alias.mapping()).hasSize(3);
  }

  @Test(timeout = 60000)
  public void rawMappingAliasSurvivesEnvelopeRichAndTreeCollection() throws Exception {
    var alias = retainOnlyMapping("mapping-alias", false);
    awaitOriginalCollection(alias);
    assertThat(
            descriptor(alias.page()).partitions().stream()
                .filter(partition -> partition.kind() == Kind.CACHE_CELL)
                .count())
        .isEqualTo(1);
    assertRestoredMapping(alias);
  }

  @Test(timeout = 60000)
  public void replacementComputedAfterPublicationSurvivesOriginalTreeCollection() throws Exception {
    var alias = retainOnlyMapping("late-mapping", true);
    awaitOriginalCollection(alias);
    assertRestoredMapping(alias);
  }

  private record OrphanedPages(
      Page first,
      Page second,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich,
      WeakReference<RunfilesTree> tree,
      WeakReference<SortedMap<PathFragment, Artifact>> mapping,
      WeakReference<MappingCache> cell,
      List<WeakReference<Artifact>> files) {}

  private OrphanedPages orphanedPages() throws Exception {
    // Use the template only for its filesystem roots/output/key. None of its interned source
    // artifacts, arrays or runfiles enter this cold graph. Native NestedSetBuilder interning can
    // otherwise keep the very artifact identities this fixture needs to collect alive globally.
    var template = super.produce("page-cell-lifetime", sharedArtifacts());
    var root = rich(template.value()).serializationData().files().get(0).getRoot();
    Artifact a = new SourceArtifact(root, PathFragment.create("cold/a"), ArtifactOwner.NULL_OWNER);
    Artifact b = new SourceArtifact(root, PathFragment.create("cold/b"), ArtifactOwner.NULL_OWNER);
    Artifact c = new SourceArtifact(root, PathFragment.create("cold/c"), ArtifactOwner.NULL_OWNER);
    Object[] children = {a, b, c};
    var artifacts =
        NestedSet.<Artifact>forDeserialization(Order.COMPILE_ORDER, 2, children, null, 0);
    var union = NestedSet.<Artifact>forDeserialization(Order.STABLE_ORDER, 2, children, null, 0);
    var templateData =
        ((RunfilesTreeImpl) template.producer().getRunfilesTree()).serializationData();
    var originalRunfiles = templateData.runfiles().serializationData();
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                artifacts,
                originalRunfiles.symlinks(),
                originalRunfiles.rootSymlinks(),
                originalRunfiles.conflictPolicy(),
                union));
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                templateData.execPath(),
                runfiles,
                null,
                null,
                false,
                true,
                templateData.runfileSymlinksMode()));
    var producer =
        new RunfilesTreeAction(
            ActionsTestUtil.NULL_ACTION_OWNER,
            tree,
            union,
            ImmutableSet.copyOf(template.value().getAllFileValues().keySet()));
    var inputs = new ActionInputMap(3);
    for (Artifact artifact : List.of(a, b, c)) {
      inputs.put(artifact, FileArtifactValue.createForNormalFile(new byte[] {1, 2, 3}, null, 17));
    }
    var reconstructed =
        (RunfilesArtifactValue)
            producer.reconstructRichDataOnActionCacheHit(new ActionInputMetadataProvider(inputs));
    var produced =
        new Produced(template.key(), producer, envelope(template.value(), reconstructed));
    return new OrphanedPages(
        encode(produced),
        encode(produced),
        new WeakReference<>(produced.value()),
        new WeakReference<>(rich(produced.value())),
        new WeakReference<>(tree),
        new WeakReference<>(tree.getMapping()),
        new WeakReference<>(tree.mappingCacheForSerialization()),
        List.of(new WeakReference<>(a), new WeakReference<>(b), new WeakReference<>(c)));
  }

  private static void assertCellAliveAndMapAbsent(WeakReference<MappingCache> reference) {
    var cell = reference.get();
    assertThat(cell).isNotNull();
    assertThat(cell.peek()).isNull();
  }

  private void awaitOnlyPageOwnedCell(OrphanedPages orphan) {
    GcFinalization.awaitClear(orphan.envelope());
    GcFinalization.awaitClear(orphan.rich());
    GcFinalization.awaitClear(orphan.tree());
    GcFinalization.awaitClear(orphan.mapping());
    for (var file : orphan.files()) {
      GcFinalization.awaitClear(file);
    }
    adapter.collect();
    assertCellAliveAndMapAbsent(orphan.cell());
    // In particular, no original artifact identity can make either cold-restore test pass.
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void pagesRetainOnlyWeakMappingCellUntilLastRetirementAndRefundAllDebt() throws Exception {
    long emptyBudget = budget.snapshot().usedBytes();
    var orphan = orphanedPages();
    awaitOnlyPageOwnedCell(orphan);
    assertThat(adapter.snapshot().pages()).isEqualTo(2);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(1);
    long beforeRetirement = budget.snapshot().usedBytes();
    // Each authenticated page declares its own fixed cache-cell owner charge. The one remaining
    // weak partition is charged separately; neither charge includes any strong map contents.
    long pageCharge = 1024L + 1024L * descriptor(orphan.first()).partitions().size() + 256L;
    assertThat(beforeRetirement).isEqualTo(emptyBudget + 2 * pageCharge + 1024L);

    adapter.retire(descriptor(orphan.first()));
    assertThrows(IOException.class, () -> reload(orphan.first()));
    assertCellAliveAndMapAbsent(orphan.cell());
    assertThat(adapter.snapshot().pages()).isEqualTo(1);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(beforeRetirement - pageCharge);

    adapter.retire(descriptor(orphan.second()));
    GcFinalization.awaitClear(orphan.cell());
    adapter.collect();
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(emptyBudget);
    adapter.collect();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(emptyBudget);
  }

  private static Artifact equalButDistinct(Artifact artifact) {
    assertThat(artifact).isInstanceOf(SourceArtifact.class);
    var duplicate =
        new SourceArtifact(artifact.getRoot(), artifact.getExecPath(), ArtifactOwner.NULL_OWNER);
    assertThat(duplicate).isEqualTo(artifact);
    assertThat(duplicate).isNotSameInstanceAs(artifact);
    return duplicate;
  }

  @Test
  public void liveTreeShortcutRejectsPutRemoveEntryAndEqualArtifactMutations() throws Exception {
    var retained = new ArrayList<Produced>();
    for (String mutation : List.of("put", "remove", "entry", "equal-artifact")) {
      var produced = produce("mutated-" + mutation, sharedArtifacts());
      retained.add(produced);
      var page = encode(produced);
      var mapping = produced.producer().getRunfilesTree().getMapping();
      var first = mapping.entrySet().iterator().next();
      switch (mutation) {
        case "put" -> mapping.put(PathFragment.create("workspace/injected"), first.getValue());
        case "remove" -> mapping.remove(first.getKey());
        case "entry" -> first.setValue(null);
        case "equal-artifact" -> first.setValue(equalButDistinct(first.getValue()));
        default -> throw new AssertionError(mutation);
      }
      long used = budget.snapshot().usedBytes();
      int partitions = adapter.snapshot().livePartitions();
      assertThrows(IOException.class, () -> reload(page));
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
      assertThat(adapter.snapshot().livePartitions()).isEqualTo(partitions);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
      Reference.reachabilityFence(mapping);
    }
    Reference.reachabilityFence(retained);
  }

  @Test(timeout = 60000)
  public void mappingOnlyAliasRejectsEqualButNoncanonicalArtifactBeforeRebuildingRichValue()
      throws Exception {
    var alias = retainOnlyMapping("equal-artifact-alias", false);
    awaitOriginalCollection(alias);
    adapter.collect();
    var first = alias.mapping().entrySet().iterator().next();
    Artifact canonical = first.getValue();
    first.setValue(equalButDistinct(canonical));
    long used = budget.snapshot().usedBytes();
    assertThrows(IOException.class, () -> reload(alias.page()));
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(canonical);
    Reference.reachabilityFence(alias.mapping());
  }

  @Test
  public void mutationAtRestoreCommitRejectsWithoutInstallingResult() throws Exception {
    var produced = produce("commit-mapping", sharedArtifacts());
    var page = encode(produced);
    var mapping = produced.producer().getRunfilesTree().getMapping();
    long used = budget.snapshot().usedBytes();
    int partitions = adapter.snapshot().livePartitions();
    adapter.setBeforeRestoreCommitForTesting(() -> mapping.remove(mapping.firstKey()));
    assertThrows(IOException.class, () -> reload(page));
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(partitions);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(produced);
  }

  @Test
  public void matchingRecomputedProxyCannotAuthenticateCorruptOriginalMapping() throws Exception {
    var produced = produce("corrupt-original-map", sharedArtifacts());
    var tree = produced.producer().getRunfilesTree();
    var mapping = tree.getMapping();
    mapping.put(PathFragment.create("workspace/injected"), mapping.get(mapping.firstKey()));
    var recomputed = rich(produced.value()).withOverriddenRunfilesTree(tree);
    assertThat(recomputed.getMetadata()).isNotEqualTo(rich(produced.value()).getMetadata());
    var changed = envelope(produced.value(), recomputed);
    long used = budget.snapshot().usedBytes();
    assertThrows(IOException.class, () -> encodeValue(produced.key(), changed));
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(mapping);
  }

  @Test
  public void oversizedLiveMapRejectsAtShapeGuardWithoutAdmittingPartitions() throws Exception {
    var produced = produce("oversized-live-map", sharedArtifacts());
    var mapping = produced.producer().getRunfilesTree().getMapping();
    Artifact file = mapping.get(mapping.firstKey());
    for (int i = mapping.size(); i <= 258; i++) {
      mapping.put(PathFragment.create("workspace/extra-" + i), file);
    }
    assertThat(mapping).hasSize(259);
    long used = budget.snapshot().usedBytes();
    var failure = assertThrows(IOException.class, () -> encode(produced));
    assertThat(failure).hasMessageThat().contains("live mapping exceeds its native finite shape");
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(mapping);
  }

  @Test
  public void oversizedLiveKeyRejectsAtPathGuardBeforeSemanticMapComparison() throws Exception {
    var produced = produce("oversized-live-key", sharedArtifacts());
    var page = encode(produced);
    var mapping = produced.producer().getRunfilesTree().getMapping();
    mapping.put(
        PathFragment.create("workspace/" + "x".repeat(385)), mapping.get(mapping.firstKey()));
    long used = budget.snapshot().usedBytes();
    int partitions = adapter.snapshot().livePartitions();
    var failure = assertThrows(IOException.class, () -> reload(page));
    assertThat(failure).hasMessageThat().contains("live mapping path exceeds its finite bound");
    assertThat(adapter.snapshot().pages()).isEqualTo(1);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(partitions);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(used);
    Reference.reachabilityFence(produced);
    Reference.reachabilityFence(mapping);
  }

  @Test(timeout = 60000)
  public void concurrentRestorationsShareOriginalCellAndEscapedMapping() throws Exception {
    var alias = retainOnlyMapping("parallel-mapping", false);
    awaitOriginalCollection(alias);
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
      var first = executor.submit(() -> reload(alias.page()));
      var second = executor.submit(() -> reload(alias.page()));
      var a = (RunfilesTreeImpl) rich(first.get(15, TimeUnit.SECONDS)).getRunfilesTree();
      var b = (RunfilesTreeImpl) rich(second.get(15, TimeUnit.SECONDS)).getRunfilesTree();
      assertThat(a).isSameInstanceAs(b);
      assertThat(a.mappingCacheForSerialization()).isSameInstanceAs(alias.cell().get());
      assertThat(a.getMapping()).isSameInstanceAs(alias.mapping());
      assertThat(b.getMapping()).isSameInstanceAs(alias.mapping());
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test(timeout = 60000)
  public void cancelledColdRestoreKeepsIdentitiesAlreadyPublishedThroughEscapedMap()
      throws Exception {
    var orphan = orphanedPages();
    awaitOnlyPageOwnedCell(orphan);
    var cell = orphan.cell().get();
    var escaped = new AtomicReference<SortedMap<PathFragment, Artifact>>();
    try (var attempt = adapter.newAttempt()) {
      adapter.setBeforeRestoreCommitForTesting(
          () -> {
            var mapping = cell.peek();
            assertThat(mapping).isNotNull();
            escaped.set(mapping);
            // The cell already exposed this native map although the rich/tree result has not
            // committed. Cancelling this attempt cannot revoke its escaped artifact identities.
            attempt.cancel();
          });
      var page = orphan.first();
      var d = descriptor(page);
      assertThrows(
          IOException.class,
          () -> adapter.restore(d.owner(), page.key(), d, page.bytes(), attempt));
    }
    adapter.setBeforeRestoreCommitForTesting(() -> {});
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    assertThat(escaped.get()).isNotNull();
    var restored = rich(reload(orphan.first()));
    assertThat(restored.getRunfilesTree().getMapping()).isSameInstanceAs(escaped.get());
    for (Artifact artifact : escaped.get().values()) {
      assertThat(restored.serializationData().files().stream().anyMatch(file -> file == artifact))
          .isTrue();
    }
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    Reference.reachabilityFence(escaped.get());
  }

  @Test(timeout = 60000)
  public void concurrentColdRestorationsAgreeBeforeNativeMapBecomesVisible() throws Exception {
    var orphan = orphanedPages();
    awaitOnlyPageOwnedCell(orphan);
    var cell = orphan.cell().get();
    var publishedMappings = new AtomicReference<SortedMap<PathFragment, Artifact>>();
    var barrier = new CyclicBarrier(2);
    adapter.setBeforeRestoreCommitForTesting(
        () -> {
          var mapping = cell.peek();
          assertThat(mapping).isNotNull();
          if (!publishedMappings.compareAndSet(null, mapping)) {
            assertThat(mapping).isSameInstanceAs(publishedMappings.get());
          }
          try {
            barrier.await(10, TimeUnit.SECONDS);
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first = executor.submit(() -> reload(orphan.first()));
      var second = executor.submit(() -> reload(orphan.first()));
      var a = (RunfilesTreeImpl) rich(first.get(15, TimeUnit.SECONDS)).getRunfilesTree();
      var b = (RunfilesTreeImpl) rich(second.get(15, TimeUnit.SECONDS)).getRunfilesTree();
      assertThat(a).isSameInstanceAs(b);
      assertThat(a.mappingCacheForSerialization()).isSameInstanceAs(cell);
      assertThat(a.getMapping()).isSameInstanceAs(publishedMappings.get());
      assertThat(b.getMapping()).isSameInstanceAs(publishedMappings.get());
      assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test(timeout = 60000)
  public void retiredColdRestoreLeavesEscapedMapUsableByAnotherOwningPage() throws Exception {
    var orphan = orphanedPages();
    awaitOnlyPageOwnedCell(orphan);
    var cell = orphan.cell().get();
    var escaped = new AtomicReference<SortedMap<PathFragment, Artifact>>();
    adapter.setBeforeRestoreCommitForTesting(
        () -> {
          escaped.set(cell.peek());
          assertThat(escaped.get()).isNotNull();
          try {
            adapter.retire(descriptor(orphan.first()));
          } catch (IOException failure) {
            throw new AssertionError(failure);
          }
        });
    assertThrows(IOException.class, () -> reload(orphan.first()));
    adapter.setBeforeRestoreCommitForTesting(() -> {});
    assertThat(adapter.snapshot().pages()).isEqualTo(1);
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    var restored = rich(reload(orphan.second()));
    assertThat(restored.getRunfilesTree().getMapping()).isSameInstanceAs(escaped.get());
    for (Artifact artifact : escaped.get().values()) {
      assertThat(restored.serializationData().files().stream().anyMatch(file -> file == artifact))
          .isTrue();
    }
    Reference.reachabilityFence(escaped.get());
  }

  @Test(timeout = 60000)
  public void closeDuringColdRestoreFencesCommitAndRefundsOnlyAfterAttemptRetires()
      throws Exception {
    var orphan = orphanedPages();
    awaitOnlyPageOwnedCell(orphan);
    var cell = orphan.cell().get();
    var escaped = new AtomicReference<SortedMap<PathFragment, Artifact>>();
    adapter.setBeforeRestoreCommitForTesting(
        () -> {
          escaped.set(cell.peek());
          assertThat(escaped.get()).isNotNull();
          var failure = assertThrows(IOException.class, adapter::close);
          assertThat(failure).hasMessageThat().contains("operations still retiring");
          assertThat(budget.snapshot().usedBytes()).isGreaterThan(0);
        });
    assertThrows(IOException.class, () -> reload(orphan.first()));
    adapter.setBeforeRestoreCommitForTesting(() -> {});
    assertThat(adapter.snapshot().closed()).isTrue();
    assertThat(adapter.snapshot().attempts()).isEqualTo(0);
    adapter.close();
    assertThat(adapter.snapshot().pages()).isEqualTo(0);
    assertThat(adapter.snapshot().livePartitions()).isEqualTo(0);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    assertThat(escaped.get()).hasSize(3);
    for (Artifact artifact : escaped.get().values()) {
      assertThat(artifact.getExecPath().getPathString()).startsWith("cold/");
    }
    assertThrows(IOException.class, () -> reload(orphan.second()));
    Reference.reachabilityFence(escaped.get());
  }
}
