// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.Action;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.ActionOwner;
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
import com.google.devtools.build.lib.actions.FilesetOutputTree;
import com.google.devtools.build.lib.actions.RichArtifactData;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SkyWalkerActionPayloadDiagnosticsTest {
  @Test
  public void disabledDoesNotInstallReporter() {
    EventHandler reporter = mock(EventHandler.class);
    assertThat(SkyWalkerActionPayloadDiagnostics.create(false, reporter)).isNull();
    verifyNoInteractions(reporter);
  }

  @Test
  public void residentDescriptionInspectsClassesWithoutReadingPayloadsOrMetadata()
      throws Exception {
    List<Event> events = new ArrayList<>();
    var diagnostics = SkyWalkerActionPayloadDiagnostics.create(true, events::add);
    Action action = mock(Action.class);
    ActionOwner owner = mock(ActionOwner.class);
    when(owner.getConfigurationChecksum()).thenReturn("configuration-123");
    when(owner.getLabel()).thenReturn(Label.parseCanonical("//pkg:target"));
    when(action.getOwner()).thenReturn(owner);
    when(action.getMnemonic()).thenReturn("A\"quoted\n\ud83d\ude00\\mnemonic");
    var artifact = mock(DerivedArtifact.class);
    var metadata = mock(FileArtifactValue.class);
    var rich = mock(RichArtifactData.class);
    var value = value(ImmutableMap.of(artifact, metadata), ImmutableMap.of());
    when(value.getRichArtifactData()).thenReturn(rich);

    diagnostics.rejected(key("//pkg:target", "TEST_FUNCTION", 7), action, value);
    diagnostics.finish();
    JsonObject record = json(events.get(0));
    assertThat(record.get("key_label").getAsString()).isEqualTo("//pkg:target");
    assertThat(record.get("action_label").getAsString()).isEqualTo("//pkg:target");
    assertThat(record.get("configuration").getAsString()).isEqualTo("configuration-123");
    assertThat(record.get("action_index").getAsInt()).isEqualTo(7);
    assertThat(record.get("mnemonic").getAsString()).isEqualTo("A\"quoted\n\ud83d\ude00\\mnemonic");
    assertThat(record.get("value_class").getAsString()).isEqualTo(value.getClass().getName());
    assertThat(record.get("rich_class").getAsString()).isEqualTo(rich.getClass().getName());
    assertThat(record.getAsJsonArray("samples")).hasSize(1);
    assertThat(record.get("truncated").getAsBoolean()).isFalse();
    assertThat(json(events.get(1)).get("omitted").getAsLong()).isEqualTo(0);
    // Even metadata accessors such as digest/size, artifact paths and rich-data traversals are
    // forbidden here. getClass() supplies the diagnostic without any such call.
    verifyNoInteractions(artifact, metadata, rich);
  }

  @Test
  public void missingActionOwnerAndKeyLabelAreExplicitNulls() {
    List<Event> events = new ArrayList<>();
    var diagnostics = SkyWalkerActionPayloadDiagnostics.create(true, events::add);
    Action action = mock(Action.class);
    when(action.getMnemonic()).thenReturn("WorkspaceStatus");
    diagnostics.rejected(
        key(null, "STATUS", 0), action, value(ImmutableMap.of(), ImmutableMap.of()));
    JsonObject record = json(events.get(0));
    assertThat(record.get("action_label").isJsonNull()).isTrue();
    assertThat(record.get("key_label").isJsonNull()).isTrue();
    assertThat(record.get("configuration").isJsonNull()).isTrue();
  }

  @Test
  public void oversizedFieldsAndManyOutputsProduceBoundedValidJson() throws Exception {
    List<Event> events = new ArrayList<>();
    var diagnostics = SkyWalkerActionPayloadDiagnostics.create(true, events::add);
    Action action = mock(Action.class);
    ActionOwner owner = mock(ActionOwner.class);
    when(owner.getConfigurationChecksum()).thenReturn("\ud83d\ude00\n\\\"".repeat(2000));
    String longLabel = "//pkg:" + "x".repeat(10000);
    when(owner.getLabel()).thenReturn(Label.parseCanonical(longLabel));
    when(action.getOwner()).thenReturn(owner);
    when(action.getMnemonic()).thenReturn("\ud83d\ude00\n\\\"".repeat(2000));
    var files = ImmutableMap.<Artifact, FileArtifactValue>builder();
    for (int i = 0; i < 9; i++) {
      files.put(mock(DerivedArtifact.class), mock(FileArtifactValue.class));
    }
    var trees =
        ImmutableMap.<Artifact, TreeArtifactValue>of(
            mock(TreeArtifact.class), mock(TreeArtifactValue.class));
    diagnostics.rejected(
        key(longLabel, "FUNCTION".repeat(2000), Integer.MAX_VALUE),
        action,
        value(files.buildOrThrow(), trees));

    String text = events.get(0).getMessage();
    assertThat(text.length()).isAtMost(SkyWalkerActionPayloadDiagnostics.MAX_RECORD_CHARS);
    assertThat(text.chars().allMatch(character -> character >= 32 && character <= 126)).isTrue();
    JsonObject record = json(events.get(0));
    assertThat(record.get("truncated").getAsBoolean()).isTrue();
    assertThat(record.get("file_outputs").getAsInt()).isEqualTo(9);
    assertThat(record.get("tree_outputs").getAsInt()).isEqualTo(1);
    assertThat(record.getAsJsonArray("samples"))
        .hasSize(SkyWalkerActionPayloadDiagnostics.MAX_SAMPLES);
  }

  @Test
  public void labelComponentsShareOneQuotaWithoutConstructingTheFullLabel() {
    String hugeRepository = "r".repeat(10000);
    String hugePackage = "p".repeat(10000);
    String hugeTarget = "t".repeat(10000);
    var repositoryLimited = new SkyWalkerActionPayloadDiagnostics.RecordBuilder(1);
    repositoryLimited.labelComponents("label", hugeRepository, hugePackage, hugeTarget, true);
    JsonObject record = json(Event.info(repositoryLimited.finish()));
    assertThat(record.get("label").getAsString()).isEqualTo("@@" + "r".repeat(190));
    assertThat(record.get("truncated").getAsBoolean()).isTrue();

    var packageLimited = new SkyWalkerActionPayloadDiagnostics.RecordBuilder(2);
    packageLimited.labelComponents("label", "repo", hugePackage, hugeTarget, true);
    record = json(Event.info(packageLimited.finish()));
    assertThat(record.get("label").getAsString()).isEqualTo("@@repo//" + "p".repeat(184));
    assertThat(record.get("truncated").getAsBoolean()).isTrue();

    var targetLimited = new SkyWalkerActionPayloadDiagnostics.RecordBuilder(3);
    targetLimited.labelComponents("label", "repo", "pkg", hugeTarget, true);
    record = json(Event.info(targetLimited.finish()));
    assertThat(record.get("label").getAsString()).isEqualTo("@@repo//pkg:" + "t".repeat(180));
    assertThat(record.get("truncated").getAsBoolean()).isTrue();

    var ordinary = new SkyWalkerActionPayloadDiagnostics.RecordBuilder(4);
    ordinary.labelComponents("label", "repo", "pkg", "target", true);
    record = json(Event.info(ordinary.finish()));
    assertThat(record.get("label").getAsString()).isEqualTo("@@repo//pkg:target");
    assertThat(record.get("truncated").getAsBoolean()).isFalse();

    var invisible = new SkyWalkerActionPayloadDiagnostics.RecordBuilder(5);
    invisible.labelComponents("label", hugeRepository, hugePackage, hugeTarget, false);
    record = json(Event.info(invisible.finish()));
    assertThat(record.get("label").getAsString()).isEqualTo("<non-visible>");
    assertThat(record.get("truncated").getAsBoolean()).isTrue();
  }

  @Test
  public void runfilesInnerCountsAndRoundRobinSamplesShareTheOuterBudget() throws Exception {
    var scratch = new Scratch();
    var outputRoot = ArtifactRoot.asDerivedRoot(scratch.resolve("/exec"), RootType.OUTPUT, "out");
    var actionKey = key("//pkg:inner", "RUNFILES", 0);
    var files = ImmutableList.<Artifact>builder();
    var metadata = ImmutableList.<FileArtifactValue>builder();
    var runfiles = new Runfiles.Builder("workspace");
    for (int i = 0; i < 10; i++) {
      var artifact = source(scratch, "input" + i);
      files.add(artifact);
      runfiles.addArtifact(artifact);
      metadata.add(FileArtifactValue.createForNormalFile(new byte[] {(byte) i}, null, i));
    }
    var firstTree =
        TreeArtifact.create(
            outputRoot, PathFragment.create("out/tree1"), actionKey.getActionLookupKey());
    var secondTree =
        TreeArtifact.create(
            outputRoot, PathFragment.create("out/tree2"), actionKey.getActionLookupKey());
    firstTree.setGeneratingActionKey(actionKey);
    secondTree.setGeneratingActionKey(actionKey);
    var fileset =
        FilesetArtifact.create(
            outputRoot, PathFragment.create("out/fileset"), actionKey.getActionLookupKey());
    fileset.setGeneratingActionKey(actionKey);
    var rich =
        new RunfilesArtifactValue(
            new RunfilesTreeImpl(PathFragment.create("out/result.runfiles"), runfiles.build()),
            files.build(),
            metadata.build(),
            ImmutableList.of(firstTree, secondTree),
            ImmutableList.of(TreeArtifactValue.empty(), TreeArtifactValue.empty()),
            ImmutableList.of(fileset),
            ImmutableList.of(FilesetOutputTree.EMPTY));
    var record = describe(rich, actionKey, outputRoot, "RunfilesTree");
    var inner = record.getAsJsonObject("inner");
    assertThat(inner.get("files").getAsInt()).isEqualTo(10);
    assertThat(inner.get("trees").getAsInt()).isEqualTo(2);
    assertThat(inner.get("filesets").getAsInt()).isEqualTo(1);
    assertThat(inner.get("parallel_counts_match").getAsBoolean()).isTrue();
    assertThat(inner.get("default_supplier").getAsBoolean()).isTrue();
    assertThat(inner.get("cache_relation").getAsString()).isEqualTo("absent");
    assertThat(inner.get("cache_union_check").getAsString()).isEqualTo("not_performed");
    var samples = inner.getAsJsonArray("samples");
    assertThat(samples.size()).isAtLeast(3);
    assertThat(samples.size() + record.getAsJsonArray("samples").size()).isAtMost(8);
    assertThat(inner.get("sampled").getAsInt()).isEqualTo(samples.size());
    assertThat(inner.get("unsampled").getAsInt()).isEqualTo(13 - samples.size());
    assertThat(samples.get(0).getAsJsonObject().get("kind").getAsString()).isEqualTo("file");
    assertThat(samples.get(1).getAsJsonObject().get("kind").getAsString()).isEqualTo("tree");
    assertThat(samples.get(2).getAsJsonObject().get("kind").getAsString()).isEqualTo("fileset");
    assertThat(samples.get(0).getAsJsonObject().get("owner_state").getAsString())
        .isEqualTo("source");
    assertThat(samples.get(1).getAsJsonObject().get("owner_state").getAsString())
        .isEqualTo("generated");
    assertThat(record.get("truncated").getAsBoolean()).isTrue();
    assertThat(inner.get("truncated").getAsBoolean()).isTrue();
  }

  @Test
  public void customTreeAndSupplierAreNotInvokedByInnerDescription() throws Exception {
    var scratch = new Scratch();
    var outputRoot = ArtifactRoot.asDerivedRoot(scratch.resolve("/exec"), RootType.OUTPUT, "out");
    var key = key("//pkg:custom", "RUNFILES", 0);
    var calls = new AtomicInteger();
    var customTree =
        new RunfilesTreeImpl(PathFragment.create("out/result.runfiles"), Runfiles.EMPTY) {
          @Override
          public java.util.SortedMap<PathFragment, Artifact> getMapping() {
            calls.incrementAndGet();
            return super.getMapping();
          }

          @Override
          public SerializationData serializationData() {
            throw new AssertionError("custom tree state accessor must not be called");
          }
        };
    var rich = emptyRich(customTree);
    calls.set(0);
    var inner = describe(rich, key, outputRoot, "RunfilesTree").getAsJsonObject("inner");
    assertThat(inner.get("native_tree").getAsBoolean()).isFalse();
    assertThat(inner.has("default_supplier")).isFalse();
    assertThat(calls.get()).isEqualTo(0);

    var supplier =
        new Runfiles.EmptyFilesSupplier() {
          @Override
          public Iterable<PathFragment> getExtraPaths(Set<PathFragment> paths) {
            calls.incrementAndGet();
            return ImmutableList.of();
          }

          @Override
          public void fingerprint(Fingerprint fp) {
            throw new AssertionError("supplier fingerprint must not be called");
          }
        };
    var runfiles = new Runfiles.Builder("workspace").setEmptyFilesSupplier(supplier).build();
    rich = emptyRich(new RunfilesTreeImpl(PathFragment.create("out/result.runfiles"), runfiles));
    calls.set(0);
    inner = describe(rich, key, outputRoot, "RunfilesTree").getAsJsonObject("inner");
    assertThat(inner.get("native_tree").getAsBoolean()).isTrue();
    assertThat(inner.get("default_supplier").getAsBoolean()).isFalse();
    assertThat(inner.has("sets")).isFalse();
    assertThat(calls.get()).isEqualTo(0);
  }

  @Test
  @SuppressWarnings("unchecked")
  public void storedCachedNestedSetIsDescribedWithoutTouchingItsFuture() throws Exception {
    var future = new UntouchedFuture();
    // A named native factory is used only to construct this test fixture. Production diagnostics
    // never use reflection and never inspect the future, even its readiness.
    var factory =
        NestedSet.class.getDeclaredMethod(
            "withFuture", Order.class, int.class, ListenableFuture.class);
    factory.setAccessible(true);
    var stored = (NestedSet<Artifact>) factory.invoke(null, Order.STABLE_ORDER, 2, future);
    var empty = Runfiles.EMPTY.serializationData();
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                empty.artifacts(),
                empty.symlinks(),
                empty.rootSymlinks(),
                empty.conflictPolicy(),
                stored));
    var scratch = new Scratch();
    var outputRoot = ArtifactRoot.asDerivedRoot(scratch.resolve("/exec"), RootType.OUTPUT, "out");
    var rich =
        emptyRich(new RunfilesTreeImpl(PathFragment.create("out/result.runfiles"), runfiles));
    var inner =
        describe(rich, key("//pkg:stored", "RUNFILES", 0), outputRoot, "RunfilesTree")
            .getAsJsonObject("inner");
    var cached = inner.getAsJsonObject("sets").getAsJsonObject("cached");
    assertThat(cached.get("storage").getAsBoolean()).isTrue();
    assertThat(cached.get("top_slots").isJsonNull()).isTrue();
    assertThat(inner.get("cache_relation").getAsString()).isEqualTo("distinct");
    assertThat(inner.get("cache_union_check").getAsString()).isEqualTo("not_performed");
  }

  /** A storage descriptor may be observed, but its future must not be inspected in any way. */
  private static final class UntouchedFuture implements ListenableFuture<Object[]> {
    @Override
    public void addListener(Runnable listener, Executor executor) {
      throw new AssertionError("Diagnostic installed a future listener");
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      throw new AssertionError("Diagnostic cancelled a future");
    }

    @Override
    public boolean isCancelled() {
      throw new AssertionError("Diagnostic inspected future cancellation");
    }

    @Override
    public boolean isDone() {
      throw new AssertionError("Diagnostic inspected future readiness");
    }

    @Override
    public Object[] get() {
      throw new AssertionError("Diagnostic awaited a future");
    }

    @Override
    public Object[] get(long timeout, TimeUnit unit) {
      throw new AssertionError("Diagnostic timed-waited for a future");
    }
  }

  @Test
  public void innerTailAndSampleOmissionsRemainValidUnderLongOuterFields() throws Exception {
    var scratch = new Scratch();
    var root = ArtifactRoot.asDerivedRoot(scratch.resolve("/exec"), RootType.OUTPUT, "out");
    String longLabel = "//pkg:" + "x".repeat(10000);
    var key = key(longLabel, "FUNCTION".repeat(2000), Integer.MAX_VALUE);
    var files = ImmutableList.<Artifact>builder();
    var values = ImmutableList.<FileArtifactValue>builder();
    var runfiles = new Runfiles.Builder("w".repeat(10000));
    for (int i = 0; i < 12; i++) {
      var artifact = source(scratch, "source" + i);
      files.add(artifact);
      runfiles.addArtifact(artifact);
      values.add(FileArtifactValue.createForNormalFile(new byte[] {1}, null, i));
    }
    var rich =
        new RunfilesArtifactValue(
            new RunfilesTreeImpl(PathFragment.create("out/result.runfiles"), runfiles.build()),
            files.build(),
            values.build(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    List<Event> events = new ArrayList<>();
    var action = mock(Action.class);
    var owner = mock(ActionOwner.class);
    when(action.getOwner()).thenReturn(owner);
    when(owner.getLabel()).thenReturn(Label.parseCanonical(longLabel));
    when(owner.getConfigurationChecksum()).thenReturn("\n\\\"".repeat(2000));
    when(action.getMnemonic()).thenReturn("\n\\\"".repeat(2000));
    var outputs = ImmutableMap.<Artifact, FileArtifactValue>builder();
    for (int i = 0; i < 9; i++) {
      outputs.put(mock(DerivedArtifact.class), mock(FileArtifactValue.class));
    }
    var value =
        value(
            outputs.buildOrThrow(),
            ImmutableMap.of(mock(TreeArtifact.class), TreeArtifactValue.empty()));
    when(value.getRichArtifactData()).thenReturn(rich);
    SkyWalkerActionPayloadDiagnostics.create(true, events::add).rejected(key, action, value);
    var record = json(events.getFirst());
    assertThat(events.getFirst().getMessage().length()).isAtMost(4096);
    assertThat(events.getFirst().getMessage().chars().allMatch(ch -> ch >= 32 && ch <= 126))
        .isTrue();
    var inner = record.getAsJsonObject("inner");
    int innerSamples = inner.getAsJsonArray("samples").size();
    assertThat(innerSamples + record.getAsJsonArray("samples").size()).isAtMost(8);
    assertThat(inner.get("workspace_chars").getAsInt()).isEqualTo(10000);
    assertThat(inner.get("unsampled").getAsLong()).isEqualTo(12 - innerSamples);
    assertThat(record.get("truncated").getAsBoolean()).isTrue();
    for (var sample : record.getAsJsonArray("samples")) {
      // File-first sampling must stop as a whole once capacity is exhausted.
      assertThat(sample.getAsJsonObject().get("kind").getAsString()).isEqualTo("file");
    }
  }

  @Test
  public void innerMetadataSamplesReadNoMetadataAndHandleUnassignedDerivedOwners()
      throws Exception {
    var scratch = new Scratch();
    var root = ArtifactRoot.asDerivedRoot(scratch.resolve("/exec"), RootType.OUTPUT, "out");
    var key = key("//pkg:unassigned", "RUNFILES", 0);
    var artifact =
        DerivedArtifact.create(root, PathFragment.create("out/input"), key.getActionLookupKey());
    var metadata = mock(FileArtifactValue.class);
    var rich =
        new RunfilesArtifactValue(
            new RunfilesTreeImpl(
                PathFragment.create("out/result.runfiles"),
                new Runfiles.Builder("workspace").addArtifact(artifact).build()),
            ImmutableList.of(artifact),
            ImmutableList.of(metadata),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of());
    clearInvocations(metadata);
    var inner = describe(rich, key, root, "RunfilesTree").getAsJsonObject("inner");
    var sample = inner.getAsJsonArray("samples").get(0).getAsJsonObject();
    assertThat(sample.get("owner_state").getAsString()).isEqualTo("unassigned");
    assertThat(sample.get("owner_class").isJsonNull()).isTrue();
    assertThat(inner.get("unsampled").getAsInt()).isEqualTo(0);
    verifyNoInteractions(metadata);
  }

  private static SourceArtifact source(Scratch scratch, String path) throws Exception {
    return new SourceArtifact(
        ArtifactRoot.asSourceRoot(Root.fromPath(scratch.resolve("/source"))),
        PathFragment.create(path),
        ArtifactOwner.NULL_OWNER);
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

  private static JsonObject describe(
      RunfilesArtifactValue rich, ActionLookupData key, ArtifactRoot root, String mnemonic) {
    var artifact =
        RunfilesArtifact.create(
            root, PathFragment.create("out/result.runfiles"), key.getActionLookupKey());
    artifact.setGeneratingActionKey(key);
    var value =
        value(ImmutableMap.of(artifact, FileArtifactValue.RUNFILES_TREE_MARKER), ImmutableMap.of());
    when(value.getRichArtifactData()).thenReturn(rich);
    var action = mock(Action.class);
    when(action.getMnemonic()).thenReturn(mnemonic);
    List<Event> events = new ArrayList<>();
    SkyWalkerActionPayloadDiagnostics.create(true, events::add).rejected(key, action, value);
    assertThat(events.getFirst().getMessage().length()).isAtMost(4096);
    return json(events.getFirst());
  }

  @Test
  public void concurrentCapOmitsWithoutInspectingMorePayloadsAndFinishesOnce() throws Exception {
    var events = new ConcurrentLinkedQueue<Event>();
    var holder = new AtomicReference<SkyWalkerActionPayloadDiagnostics>();
    var diagnostics =
        SkyWalkerActionPayloadDiagnostics.create(
            true,
            event -> {
              assertThat(Thread.holdsLock(holder.get())).isFalse();
              events.add(event);
            });
    holder.set(diagnostics);
    var key = key(null, "STATUS", 0);
    Action action = mock(Action.class);
    when(action.getMnemonic()).thenReturn("TestAction");
    var value = value(ImmutableMap.of(), ImmutableMap.of());
    try (var executor = Executors.newFixedThreadPool(8)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 100; i++) {
        futures.add(executor.submit(() -> diagnostics.rejected(key, action, value)));
      }
      for (var future : futures) {
        future.get();
      }
    }
    Action ignoredAction = mock(Action.class);
    var ignoredValue = mock(ActionExecutionValue.class);
    diagnostics.rejected(key, ignoredAction, ignoredValue);
    diagnostics.finish();
    diagnostics.finish();
    diagnostics.rejected(key, ignoredAction, ignoredValue);
    verifyNoInteractions(ignoredAction, ignoredValue);
    assertThat(events).hasSize(SkyWalkerActionPayloadDiagnostics.MAX_RECORDS + 1);
    JsonObject summary =
        json(new ArrayList<>(events).get(SkyWalkerActionPayloadDiagnostics.MAX_RECORDS));
    assertThat(summary.get("type").getAsString()).isEqualTo("summary");
    assertThat(summary.get("records").getAsInt()).isEqualTo(64);
    assertThat(summary.get("omitted").getAsLong()).isEqualTo(37);
  }

  private static ActionExecutionValue value(
      ImmutableMap<Artifact, FileArtifactValue> files,
      ImmutableMap<Artifact, TreeArtifactValue> trees) {
    var value = mock(ActionExecutionValue.class);
    when(value.getAllFileValues()).thenReturn(files);
    when(value.getAllTreeArtifactValues()).thenReturn(trees);
    return value;
  }

  private static ActionLookupData key(String label, String function, int index) {
    ActionLookupKey owner = mock(ActionLookupKey.class);
    when(owner.getLabel()).thenReturn(label == null ? null : Label.parseCanonicalUnchecked(label));
    when(owner.functionName()).thenReturn(SkyFunctionName.createHermetic(function));
    return ActionLookupData.create(owner, index);
  }

  private static JsonObject json(Event event) {
    assertThat(event.getMessage()).startsWith(SkyWalkerActionPayloadDiagnostics.PREFIX);
    return JsonParser.parseString(
            event.getMessage().substring(SkyWalkerActionPayloadDiagnostics.PREFIX.length()))
        .getAsJsonObject();
  }
}
