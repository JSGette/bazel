// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;

import com.github.luben.zstd.ZstdInputStream;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionInputMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.RunfilesArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.DelegatingPairInputMetadataProvider;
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
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.compress.CompressionServiceImpl;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.exec.CompactSpawnLogContext;
import com.google.devtools.build.lib.exec.Protos.ExecLogEntry;
import com.google.devtools.build.lib.exec.Protos.SpawnExec;
import com.google.devtools.build.lib.exec.SpawnLogReconstructor;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ActionInputMetadataProvider;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Manual, expected-gap diagnostic for a future runfiles ownership adapter.
 *
 * <p>SETUP assertions establish native baselines and semantic equivalence. IDENTITY GATE assertions
 * express the desired alias/observer contract and intentionally fail with independent codec-only
 * reconstruction. This target is not passing milestone evidence and enables no production paging.
 * Compact logs allow repeated noncanonical entries; lost sharing alone is not a log-schema defect.
 */
@RunWith(JUnit4.class)
public class NativeRunfilesIdentityObserverTest {
  private static final String WORKSPACE = "workspace";
  private static final SerializationLimits LIMITS =
      new SerializationLimits(200000, 100000, 128, 65536, 2000000, 64L << 20);
  private final NoIoFileSystem fs = new NoIoFileSystem();
  private final ArtifactRoot sourceRoot =
      ArtifactRoot.asSourceRoot(Root.fromPath(fs.getPath("/execroot")));
  private final ArtifactRoot outputRoot =
      ArtifactRoot.asDerivedRoot(fs.getPath("/execroot"), RootType.OUTPUT, "out");

  protected NativeRunfilesValueCodec codec() {
    return new NativeRunfilesValueCodec(
        fs, ImmutableList.of(CoreOptions.class), "ab".repeat(32), LIMITS, 4 << 20);
  }

  private SourceArtifact source(String path) {
    return new SourceArtifact(sourceRoot, PathFragment.create(path), ArtifactOwner.NULL_OWNER);
  }

  protected NestedSet<Artifact> sharedArtifacts() {
    return NestedSetBuilder.<Artifact>compileOrder()
        .add(source("shared/a"))
        .add(source("shared/b"))
        .build();
  }

  protected record Produced(
      ActionLookupData key, RunfilesTreeAction producer, ActionExecutionValue value) {}

  protected Produced produce(String name, NestedSet<Artifact> shared) {
    var key =
        ActionLookupData.createUnshareable(
            ConfiguredTargetKey.builder()
                .setLabel(Label.parseCanonicalUnchecked("//observer:" + name))
                .build(),
            0);
    var output =
        RunfilesArtifact.create(
            outputRoot,
            outputRoot.getExecPath().getRelative(name + ".runfiles"),
            key.getActionLookupKey());
    output.setGeneratingActionKey(key);
    var runfiles =
        new Runfiles.Builder(WORKSPACE)
            .addTransitiveArtifacts(shared)
            .addArtifact(source("unique/" + name))
            .build();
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
    var inputs = new ActionInputMap(3);
    for (Artifact input : producer.getInputs().toList()) {
      inputs.put(input, FileArtifactValue.createForNormalFile(new byte[] {1, 2, 3}, null, 17));
    }
    var rich =
        (RunfilesArtifactValue)
            producer.reconstructRichDataOnActionCacheHit(new ActionInputMetadataProvider(inputs));
    assertWithMessage("SETUP: native producer exposes its original tree")
        .that(rich.getRunfilesTree())
        .isSameInstanceAs(producer.getRunfilesTree());
    return new Produced(
        key,
        producer,
        ActionExecutionValue.create(
            ImmutableMap.of(output, FileArtifactValue.RUNFILES_TREE_MARKER),
            ImmutableMap.of(),
            rich,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER)));
  }

  protected record Page(ActionLookupData key, byte[] bytes, Object attachment) {}

  private Page encode(Produced produced) throws Exception {
    return encodeValue(produced.key(), produced.value());
  }

  protected Page encodeValue(ActionLookupData key, ActionExecutionValue value) throws Exception {
    var bytes = new ByteArrayOutputStream();
    codec().write(key, value, bytes);
    return new Page(key, bytes.toByteArray(), null);
  }

  protected ActionExecutionValue reload(Page page) throws Exception {
    return codec().read(page.key(), page.bytes());
  }

  protected static RunfilesArtifactValue rich(ActionExecutionValue value) {
    return (RunfilesArtifactValue) value.getRichArtifactData();
  }

  private static Artifact output(ActionExecutionValue value) {
    return value.getAllFileValues().keySet().iterator().next();
  }

  private static ActionInputMetadataProvider provider(ActionExecutionValue value) {
    var map = new ActionInputMap(4);
    rich(value).forEachFile(map::put);
    map.putRunfilesMetadata(output(value), rich(value));
    return new ActionInputMetadataProvider(map);
  }

  private static NestedSet<Artifact> onlyChild(RunfilesTree tree) {
    var children = tree.getArtifactsAtCanonicalLocationsForLogging().getNonLeaves();
    assertWithMessage("SETUP: unique leaf prevents collapse of the shared two-leaf child")
        .that(children)
        .hasSize(1);
    assertThat(children.get(0).getLeaves()).hasSize(2);
    assertThat(children.get(0).getNonLeaves()).isEmpty();
    return children.get(0);
  }

  @Test
  public void reloadKeepsTheTreeStillHeldByNativeProducer() throws Exception {
    var produced = produce("producer", sharedArtifacts());
    var originalTree = produced.producer().getRunfilesTree();
    var originalProvider = provider(produced.value());
    assertWithMessage("SETUP: ActionInputMap exports the producer tree alias")
        .that(originalProvider.getRunfilesTrees())
        .containsExactly(originalTree);
    var restored = reload(encode(produced));
    assertWithMessage("SETUP: decoded rich contents equal the native result")
        .that(rich(restored))
        .isEqualTo(rich(produced.value()));

    assertWithMessage("IDENTITY GATE: reload must reuse the still-live producer tree")
        .that(rich(restored).getRunfilesTree())
        .isSameInstanceAs(originalTree);
  }

  @Test
  public void overlappingNativeProvidersRetainOneTreeAfterReload() throws Exception {
    var produced = produce("overlap", sharedArtifacts());
    var first = provider(produced.value());
    var baseline = new DelegatingPairInputMetadataProvider(first, provider(produced.value()));
    assertWithMessage("SETUP: native overlap deduplicates the same tree")
        .that(baseline.getRunfilesTrees())
        .hasSize(1);
    var restored = reload(encode(produced));
    var reloadedProvider = provider(restored);
    assertWithMessage("SETUP: overlapping metadata still describes the same rich value")
        .that(reloadedProvider.getRunfilesMetadata(output(produced.value())))
        .isEqualTo(first.getRunfilesMetadata(output(produced.value())));
    var overlapping = new DelegatingPairInputMetadataProvider(first, reloadedProvider);

    assertWithMessage("IDENTITY GATE: reloading an overlapping provider must not add a second tree")
        .that(overlapping.getRunfilesTrees())
        .hasSize(baseline.getRunfilesTrees().size());
  }

  private record LogObservation(
      ImmutableList<ExecLogEntry> entries, ImmutableList<SpawnExec> spawns) {}

  private LogObservation log(ActionExecutionValue first, ActionExecutionValue second)
      throws Exception {
    var bytes = new ByteArrayOutputStream();
    var context =
        new CompactSpawnLogContext(
            new BufferedOutputStream(bytes),
            "runfiles-identity-observer",
            PathFragment.create("/execroot"),
            WORKSPACE,
            null,
            DigestHashFunction.SHA256,
            SyscallCache.NO_CACHE,
            new CompressionServiceImpl(),
            new UUID(0, 0),
            new StoredEventHandler(),
            spawn -> true,
            false);
    try {
      for (var value : ImmutableList.of(first, second)) {
        context.logSpawn(
            new SpawnBuilder("observer").withInput(output(value)).build(),
            provider(value),
            () -> {
              throw new AssertionError("Compact log must observe native nested sets directly");
            },
            fs,
            Duration.ZERO,
            new SpawnResult.Builder()
                .setRunnerName("observer")
                .setStatus(SpawnResult.Status.SUCCESS)
                .build());
      }
    } finally {
      context.close();
    }
    var entries = ImmutableList.<ExecLogEntry>builder();
    try (var in = new ZstdInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      for (ExecLogEntry entry; (entry = ExecLogEntry.parseDelimitedFrom(in)) != null; ) {
        entries.add(entry);
      }
    }
    var spawns = ImmutableList.<SpawnExec>builder();
    try (var in = new SpawnLogReconstructor(new ByteArrayInputStream(bytes.toByteArray()))) {
      for (SpawnExec spawn; (spawn = in.read()) != null; ) {
        spawns.add(spawn);
      }
    }
    return new LogObservation(entries.build(), spawns.build());
  }

  private static ImmutableList<Integer> loggedSharedChildIds(LogObservation log) {
    var byId = ImmutableMap.<Integer, ExecLogEntry>builder();
    var trees = ImmutableList.<ExecLogEntry.RunfilesTree>builder();
    for (var entry : log.entries()) {
      if (entry.getId() != 0) {
        byId.put(entry.getId(), entry);
      }
      if (entry.hasRunfilesTree()) {
        trees.add(entry.getRunfilesTree());
      }
    }
    var nativeTrees = trees.build();
    assertWithMessage("SETUP: distinct runfiles paths prevent path-level log deduplication")
        .that(nativeTrees)
        .hasSize(2);
    assertThat(nativeTrees.get(0).getPath()).isNotEqualTo(nativeTrees.get(1).getPath());
    var entries = byId.buildOrThrow();
    var sharedIds = ImmutableList.<Integer>builder();
    for (var tree : nativeTrees) {
      var canonical = entries.get(tree.getInputSetId()).getInputSet();
      assertWithMessage("SETUP: native log retains the common non-collapsible child")
          .that(canonical.getTransitiveSetIdsList())
          .hasSize(1);
      int childId = canonical.getTransitiveSetIds(0);
      assertThat(entries.get(childId).getInputSet().getInputIdsList()).hasSize(2);
      sharedIds.add(childId);
    }
    return sharedIds.build();
  }

  @Test
  public void independentPagesKeepSharedChildReuseInActualCompactSpawnLog() throws Exception {
    var shared = sharedArtifacts();
    var first = produce("first", shared);
    var second = produce("second", shared);
    assertWithMessage("SETUP: distinct native trees share the same child array")
        .that(onlyChild(first.producer().getRunfilesTree()).getChildren())
        .isSameInstanceAs(onlyChild(second.producer().getRunfilesTree()).getChildren());
    var baseline = log(first.value(), second.value());
    var baselineIds = loggedSharedChildIds(baseline);
    assertWithMessage("SETUP: native compact log emits the common child once")
        .that(baselineIds.get(0))
        .isEqualTo(baselineIds.get(1));
    var restoredFirst = reload(encode(first));
    var restoredSecond = reload(encode(second));
    var observed = log(restoredFirst, restoredSecond);
    assertWithMessage("SETUP: independently decoded logs reconstruct the same spawn semantics")
        .that(observed.spawns())
        .containsExactlyElementsIn(baseline.spawns())
        .inOrder();
    var observedIds = loggedSharedChildIds(observed);

    assertWithMessage(
            "IDENTITY GATE: two decoded pages must preserve native shared-child log reuse")
        .that(observedIds.get(0))
        .isEqualTo(observedIds.get(1));
  }

  private record RetainedTree(
      Page page,
      RunfilesTree tree,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich) {}

  private RetainedTree retainOnlyTree() throws Exception {
    var produced = produce("tree-gc", sharedArtifacts());
    return new RetainedTree(
        encode(produced),
        produced.producer().getRunfilesTree(),
        new WeakReference<>(produced.value()),
        new WeakReference<>(rich(produced.value())));
  }

  @Test(timeout = 60000)
  public void treeAliasSurvivesEnvelopeCollectionAndRemainsCanonicalOnReload() throws Exception {
    var retained = retainOnlyTree();
    GcFinalization.awaitClear(retained.envelope());
    GcFinalization.awaitClear(retained.rich());
    var restored = reload(retained.page());
    assertWithMessage("SETUP: retained tree and decoded tree have equal mappings")
        .that(rich(restored).getRunfilesTree().getMapping())
        .isEqualTo(retained.tree().getMapping());

    assertWithMessage("IDENTITY GATE: a weak envelope cannot account for a surviving tree alias")
        .that(rich(restored).getRunfilesTree())
        .isSameInstanceAs(retained.tree());
  }

  private record RetainedChild(
      Page page,
      Object children,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich,
      WeakReference<RunfilesTree> tree) {}

  private RetainedChild retainOnlyChild() throws Exception {
    var produced = produce("child-gc", sharedArtifacts());
    var tree = produced.producer().getRunfilesTree();
    return new RetainedChild(
        encode(produced),
        onlyChild(tree).getChildren(),
        new WeakReference<>(produced.value()),
        new WeakReference<>(rich(produced.value())),
        new WeakReference<>(tree));
  }

  @Test(timeout = 60000)
  public void childAliasSurvivesTreeCollectionAndRemainsCanonicalOnReload() throws Exception {
    var retained = retainOnlyChild();
    GcFinalization.awaitClear(retained.envelope());
    GcFinalization.awaitClear(retained.rich());
    GcFinalization.awaitClear(retained.tree());
    var restored = reload(retained.page());
    var child = onlyChild(rich(restored).getRunfilesTree()).getChildren();
    assertWithMessage(
            "SETUP: retained and reconstructed child arrays contain equal native artifacts")
        .that((Object[]) child)
        .asList()
        .containsExactlyElementsIn(ImmutableList.copyOf((Object[]) retained.children()))
        .inOrder();

    assertWithMessage("IDENTITY GATE: a weak tree cannot account for a surviving child-array alias")
        .that(child)
        .isSameInstanceAs(retained.children());
  }

  private static final class NoIoFileSystem extends InMemoryFileSystem {
    NoIoFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public FileStatus stat(PathFragment path, boolean followSymlinks) {
      throw new AssertionError("Unexpected filesystem stat in identity observer");
    }

    @Override
    public InputStream getInputStream(PathFragment path) {
      throw new AssertionError("Unexpected filesystem read in identity observer");
    }

    @Override
    public PathFragment readSymbolicLink(PathFragment path) {
      throw new AssertionError("Unexpected readlink in identity observer");
    }
  }
}
