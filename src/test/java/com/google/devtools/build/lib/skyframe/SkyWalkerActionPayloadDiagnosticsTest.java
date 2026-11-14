// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.Action;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.ActionOwner;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RichArtifactData;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
