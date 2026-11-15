// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionCompletionEvent;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.SharedActionEvent;
import com.google.devtools.build.lib.actions.SpawnExecutedEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.server.FailureDetails.Execution;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager.Handle;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.build.skyframe.Version;
import java.lang.ref.WeakReference;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Actual native consumers of a cold action result, while the original build is still active. */
@RunWith(JUnit4.class)
public final class SkyWalkerActionPagingIntegrationTest extends BuildIntegrationTestCase {
  private static final String PRIMARY = "//paging/shared:owner_a";
  private static final String SECONDARY = "//paging/shared:owner_b";
  private static final String EARLY = "//paging/roots/a:early";
  private static final String LATE = "//paging/roots/z:late";
  private static final String SHARED_SUFFIX = "/paging/shared/shared.out";

  /** Strings and scalars only: the oracle must not retain decoded artifacts or metadata. */
  private record Fingerprint(String execPath, String owner, String digest, long size) {
    static Fingerprint of(Artifact artifact, FileArtifactValue value) {
      return new Fingerprint(
          artifact.getExecPathString(),
          ((DerivedArtifact) artifact).getGeneratingActionKey().getLabel().toString(),
          HexFormat.of().formatHex(checkNotNull(value.getDigest())),
          value.getSize());
    }

    static Fingerprint of(ActionExecutionValue value) {
      var output = Iterables.getOnlyElement(value.getAllFileValues().entrySet());
      return of(output.getKey(), output.getValue());
    }

    void assertSameFileAs(Fingerprint other) {
      assertThat(execPath).isEqualTo(other.execPath);
      assertThat(digest).isEqualTo(other.digest);
      assertThat(size).isEqualTo(other.size);
    }
  }

  private record WeakObservation(
      WeakReference<ActionExecutionValue> original, Fingerprint fingerprint) {}

  private record Eviction(
      SkyWalkerActionValuePager pager,
      Handle handle,
      NodeEntry entry,
      Version version,
      WeakObservation observation,
      long deserializationsBefore,
      long synchronousColdReadsBefore) {}

  private record TreeFingerprint(
      String parent, String digest, long childBytes, List<Fingerprint> children) {
    static TreeFingerprint of(Artifact parent, TreeArtifactValue tree) {
      assertThat(tree.getArchivedRepresentation()).isEmpty();
      assertThat(tree.getResolvedPath()).isEmpty();
      assertThat(tree.isEntirelyRemote()).isFalse();
      Artifact decodedParent = tree.getChildren().iterator().next().getParent();
      for (var child : tree.getChildren()) {
        // The consumer's input Artifact can be the live analysis object. Cross-value identity is
        // equality; all children inside the restored payload must still share one parent object.
        assertThat(child.getParent()).isEqualTo(parent);
        assertThat(child.getParent()).isSameInstanceAs(decodedParent);
      }
      return new TreeFingerprint(
          parent.getExecPathString(),
          HexFormat.of().formatHex(tree.getDigest()),
          tree.getTotalChildBytes(),
          tree.getChildValues().entrySet().stream()
              .map(child -> Fingerprint.of(child.getKey(), child.getValue()))
              .toList());
    }
  }

  private record WeakTreeObservation(
      WeakReference<ActionExecutionValue> value,
      WeakReference<TreeArtifactValue> tree,
      WeakReference<Object> childMap,
      TreeFingerprint fingerprint) {}

  private record TreeEviction(
      SkyWalkerActionValuePager pager,
      Handle handle,
      NodeEntry entry,
      Version version,
      WeakTreeObservation observation,
      long deserializationsBefore) {}

  private record TreeProjection(NodeEntry entry, Version version, SkyValueReference reference) {}

  @Before
  public void enablePaging() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_page_action_values",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
  }

  @Test
  public void traceDescribesRejectedPayloadClassesAndCommandTotals() throws Exception {
    addOptions("--experimental_skywalker_trace");
    writeDiagnosticRunfilesFixture();
    buildTarget("//diagnostics:tool");
    String prefix = "SkyWalker action-payload rejection ";
    int records = 0;
    int summaries = 0;
    boolean runfilesFound = false;
    for (var event : events.collector()) {
      String message = event.getMessage();
      if (!message.startsWith(prefix)) {
        continue;
      }
      assertThat(message.length()).isAtMost(4096);
      if (message.contains("\"type\":\"summary\"")) {
        summaries++;
        assertThat(message).contains("\"omitted\":0");
      } else {
        records++;
        if (message.contains("\"action_label\":\"//diagnostics:tool\"")
            && message.contains("\"mnemonic\":\"RunfilesTree\"")) {
          assertThat(message).contains("Artifact$RunfilesArtifact");
          assertThat(message).contains("RunfilesArtifactValue");
          runfilesFound = true;
        }
      }
    }
    assertThat(records).isAtLeast(1);
    assertThat(records).isAtMost(64);
    assertThat(summaries).isEqualTo(1);
    assertThat(runfilesFound).isTrue();
    assertDoesNotContainEvent("SkyWalker runfiles-shape survey v3 ");
    assertThat(
            getSkyframeExecutor()
                .getSkyWalkerActionValuePagerForTesting()
                .snapshot()
                .unsupportedValues())
        .isAtLeast(1);
  }

  @Test
  public void rejectedPayloadDiagnosticsRemainOffWithoutTrace() throws Exception {
    writeDiagnosticRunfilesFixture();
    buildTarget("//diagnostics:tool");
    assertDoesNotContainEvent("SkyWalker action-payload rejection ");
    assertDoesNotContainEvent("SkyWalker runfiles-shape survey v3 ");
    assertThat(
            getSkyframeExecutor()
                .getSkyWalkerActionValuePagerForTesting()
                .snapshot()
                .unsupportedValues())
        .isAtLeast(1);
  }

  /**
   * Native consumer scalars only; the integration oracle retains no payload or metadata aliases.
   */
  private record SurveyInputs(int files, int trees, int filesets, String output) {}

  @Test(timeout = 120000)
  public void runfilesShapeSurveyReportsActualNativeInputsAndCoexistsWithV2Rejections()
      throws Exception {
    addOptions(
        "--experimental_skywalker_runfiles_shape_survey",
        "--experimental_skywalker_paging_budget_bytes=67108864",
        "--experimental_skywalker_trace");
    writeSurveyRunfilesFixture();
    var nativeInputs = new AtomicReference<SurveyInputs>();
    var observerFailure = new AtomicReference<Throwable>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (!"//survey:consume"
                .equals(String.valueOf(event.getActionMetadata().getOwner().getLabel()))) {
              return;
            }
            try {
              var runfilesInput =
                  Iterables.getOnlyElement(
                      event.getSpawn().getInputFiles().flatten().stream()
                          .filter(
                              input ->
                                  input instanceof Artifact artifact && artifact.isRunfilesTree())
                          .toList());
              var rich =
                  checkNotNull(event.getInputMetadataProvider().getRunfilesMetadata(runfilesInput));
              var data = rich.serializationData();
              assertThat(data.files()).hasSize(data.fileValues().size());
              assertThat(data.trees()).isEmpty();
              assertThat(data.filesets()).isEmpty();
              var paths = data.files().stream().map(Artifact::getExecPathString).toList();
              assertThat(paths).contains("survey/data.txt");
              assertThat(paths.stream().anyMatch(path -> path.endsWith("/survey/tool"))).isTrue();
              assertThat(event.getExitCode()).isEqualTo(0);
              assertThat(
                      nativeInputs.compareAndSet(
                          null,
                          new SurveyInputs(
                              data.files().size(),
                              data.trees().size(),
                              data.filesets().size(),
                              FileSystemUtils.readContentAsLatin1(
                                  event.getActionMetadata().getPrimaryOutput().getPath()))))
                  .isTrue();
            } catch (Exception | AssertionError failure) {
              observerFailure.compareAndSet(null, failure);
            }
          }
        });

    buildTarget("//survey:consume");

    assertThat(observerFailure.get()).isNull();
    var expected = checkNotNull(nativeInputs.get());
    assertThat(expected.output()).isEqualTo("survey-native-data\n");
    String prefix = "SkyWalker runfiles-shape survey v3 ";
    int records = 0;
    int summaries = 0;
    int oldRecords = 0;
    int oldSummaries = 0;
    for (var event : events.collector()) {
      String message = event.getMessage();
      if (message.startsWith(prefix)) {
        if (message.contains("\"type\":\"record\"")) {
          records++;
          assertThat(surveyNumber(message, "sequence")).isEqualTo(1);
          assertThat(surveyNumber(message, "files_total")).isEqualTo(expected.files());
          assertThat(surveyNumber(message, "files_visited")).isEqualTo(expected.files());
          assertThat(surveyNumber(message, "trees_total")).isEqualTo(expected.trees());
          assertThat(surveyNumber(message, "filesets_total")).isEqualTo(expected.filesets());
          assertThat(surveyNumber(message, "unique_objects")).isGreaterThan(0);
          assertThat(surveyNumber(message, "examined_edges")).isGreaterThan(0);
          assertThat(surveyNumber(message, "maximum_depth")).isGreaterThan(0);
          assertThat(message).contains("\"entry_census_complete\":true");
          assertThat(message).contains("\"topology_complete\":true");
          assertThat(message).contains("\"paths_complete\":true");
          assertThat(message).contains("\"truncated\":false");
        } else {
          summaries++;
          assertThat(message).contains("\"type\":\"summary\"");
          assertThat(surveyNumber(message, "eligible")).isEqualTo(1);
          assertThat(surveyNumber(message, "records")).isEqualTo(1);
          assertThat(surveyNumber(message, "complete")).isEqualTo(1);
          for (String counter :
              List.of(
                  "truncated", "budget_skipped", "concurrency_skipped", "record_limit_skipped")) {
            assertThat(surveyNumber(message, counter)).isEqualTo(0);
          }
        }
      } else if (message.startsWith("SkyWalker action-payload rejection ")) {
        if (message.contains("\"type\":\"summary\"")) {
          oldSummaries++;
          assertThat(message).contains("\"omitted\":0");
        } else if (message.contains("\"action_label\":\"//survey:tool\"")
            && message.contains("\"mnemonic\":\"RunfilesTree\"")) {
          oldRecords++;
          // The existing v2 rejection schema still describes one output marker and separate
          // inner input metadata. The v3 census must not count that output as another input.
          assertThat(surveyNumber(message, "file_outputs")).isEqualTo(1);
          assertThat(message).contains("\"inner\":{\"kind\":\"runfiles\"");
          assertThat(surveyNumber(message, "files")).isEqualTo(expected.files());
          assertThat(message).contains("RunfilesArtifactValue");
        }
      }
    }
    assertThat(records).isEqualTo(1);
    assertThat(summaries).isEqualTo(1);
    assertThat(oldRecords).isEqualTo(1);
    assertThat(oldSummaries).isEqualTo(1);
  }

  private static long surveyNumber(String message, String name) {
    var matcher =
        Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*([0-9]+)(?=,|})").matcher(message);
    assertThat(matcher.find()).isTrue();
    long value = Long.parseLong(matcher.group(1));
    assertThat(matcher.find()).isFalse();
    return value;
  }

  private void writeSurveyRunfilesFixture() throws Exception {
    write("survey/data.txt", "survey-native-data");
    write(
        "survey/defs.bzl",
        """
        def _tool(ctx):
            exe = ctx.actions.declare_file(ctx.label.name)
            script = "#!/bin/sh\\nset -eu\\ncat \\\"$0.runfiles/%s/%s\\\" > \\\"$1\\\"\\n" % (ctx.workspace_name, ctx.file.data.short_path)
            ctx.actions.write(exe, script, is_executable = True)
            return DefaultInfo(executable = exe, runfiles = ctx.runfiles(files = [exe, ctx.file.data]))

        tool = rule(implementation = _tool, executable = True,
                    attrs = {"data": attr.label(allow_single_file = True)})

        def _consume(ctx):
            out = ctx.actions.declare_file(ctx.label.name + ".out")
            ctx.actions.run(executable = ctx.executable.tool,
                            tools = [ctx.attr.tool[DefaultInfo].files_to_run],
                            outputs = [out], arguments = [out.path], mnemonic = "SurveyConsumer")
            return DefaultInfo(files = depset([out]))

        consume = rule(implementation = _consume,
                       attrs = {"tool": attr.label(executable = True, cfg = "exec")})
        """);
    write(
        "survey/BUILD",
        "load(':defs.bzl', 'tool', 'consume')",
        "tool(name='tool', data='data.txt')",
        "consume(name='consume', tool=':tool')");
  }

  private void writeDiagnosticRunfilesFixture() throws Exception {
    write("diagnostics/data.txt", "runfiles-data");
    write(
        "diagnostics/defs.bzl",
        """
        def _impl(ctx):
            exe = ctx.actions.declare_file(ctx.label.name)
            ctx.actions.write(exe, "#!/bin/sh\\nexit 0\\n", is_executable = True)
            return DefaultInfo(executable = exe, runfiles = ctx.runfiles(files = [ctx.file.data]))

        executable = rule(implementation = _impl, executable = True,
                          attrs = {"data": attr.label(allow_single_file = True)})
        """);
    write(
        "diagnostics/BUILD",
        """
        load(":defs.bzl", "executable")
        executable(name = "tool", data = "data.txt")
        """);
  }

  private void writeDiagnosticSymlinkFixture() throws Exception {
    write(
        "diagnostics/defs.bzl",
        """
        def _impl(ctx):
            sym = ctx.actions.declare_symlink(ctx.label.name)
            ctx.actions.symlink(output = sym, target_path = "/skywalker-diagnostic-target")
            return DefaultInfo(files = depset([sym]))

        symlink = rule(implementation = _impl)
        """);
    write(
        "diagnostics/BUILD",
        """
        load(":defs.bzl", "symlink")

        symlink(name = "sym", visibility = ["//visibility:public"])
        """);
  }

  @Test(timeout = 120000)
  public void lateConsumerReadsColdNativeUnresolvedSymlinkMetadataWithoutRepeatingProducer()
      throws Exception {
    writeDiagnosticSymlinkFixture();
    for (String branch : new String[] {"a", "z"}) {
      write(
          "unresolved/roots/" + branch + "/BUILD",
          "genrule(name='consumer', srcs=['//diagnostics:sym'], outs=['result.txt'], "
              + "cmd='readlink $(location //diagnostics:sym) > $@')");
    }
    String early = "//unresolved/roots/a:consumer";
    String late = "//unresolved/roots/z:consumer";
    AtomicReference<ActionLookupData> key = new AtomicReference<>();
    AtomicReference<Eviction> eviction = new AtomicReference<>();
    AtomicReference<Fingerprint> lateMetadata = new AtomicReference<>();
    AtomicReference<String> lateText = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean earlyCompleted = new AtomicBoolean();
    AtomicInteger producerCompletions = new AtomicInteger();
    AtomicInteger gates = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getActionLookupData().getLabel() != null
                && event.getActionLookupData().getLabel().toString().equals("//diagnostics:sym")) {
              key.set(event.getActionLookupData());
              producerCompletions.incrementAndGet();
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            try {
              var owner = event.getActionMetadata().getOwner();
              if (owner != null
                  && owner.getLabel() != null
                  && owner.getLabel().toString().equals(late)) {
                for (ActionInput input : event.getSpawn().getInputFiles().flatten()) {
                  if (input instanceof Artifact artifact
                      && artifact.getExecPathString().endsWith("/diagnostics/sym")) {
                    var metadata =
                        checkNotNull(event.getInputMetadataProvider().getInputMetadata(input));
                    lateMetadata.set(Fingerprint.of(artifact, metadata));
                    lateText.set(metadata.getUnresolvedSymlinkTarget());
                  }
                }
              }
            } catch (Exception | AssertionError e) {
              failure.compareAndSet(null, e);
            }
          }

          @Subscribe
          public void discovery(ProgressEvent event) {
            try {
              if (event.event().equals("target_completed") && event.subject().equals(early)) {
                earlyCompleted.set(true);
              }
              if (event.event().equals("before_directory")
                  && event.subject().equals("unresolved/roots/z")) {
                assertThat(earlyCompleted.get()).isTrue();
                gates.incrementAndGet();
                eviction.set(evictPrimary(checkNotNull(key.get())));
              }
            } catch (Exception | AssertionError e) {
              failure.compareAndSet(null, e);
            }
          }
        });
    buildTarget("//unresolved/roots/...");
    if (failure.get() != null) {
      throw new AssertionError("Native unresolved-symlink paging callback failed", failure.get());
    }
    var observed = checkNotNull(eviction.get());
    assertThat(gates.get()).isEqualTo(1);
    assertThat(producerCompletions.get()).isEqualTo(1);
    assertThat(observed.observation().original().get()).isNull();
    assertThat(observed.entry().isDone()).isTrue();
    assertThat(observed.entry().getVersion()).isEqualTo(observed.version());
    checkNotNull(lateMetadata.get()).assertSameFileAs(observed.observation().fingerprint());
    assertThat(lateText.get()).isEqualTo("/skywalker-diagnostic-target");
    assertThat(observed.pager().snapshot().deserializations())
        .isGreaterThan(observed.deserializationsBefore());
    for (String target : new String[] {early, late}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("/skywalker-diagnostic-target\n");
    }
  }

  @Test
  public void requestTraceWithoutActionPagingDoesNotEmitPayloadDiagnostics() throws Exception {
    addOptions("--experimental_skywalker_trace", "--noexperimental_skywalker_page_action_values");
    write("diagnostics/BUILD", "genrule(name='file', outs=['file.out'], cmd='touch $@')");
    buildTarget("//diagnostics:file");
    assertContainsEvent("SKYWALKER {");
    assertDoesNotContainEvent("SkyWalker action-payload rejection ");
  }

  @Test(timeout = 120000)
  public void lateConsumerHydratesDoneGraphNodeWithoutRepeatingProducer() throws Exception {
    runLateConsumerScenario(/* distinctSharedOwner= */ false);
  }

  @Test(timeout = 120000)
  public void lateTreeConsumerHydratesAfterOriginalValueTreeAndChildMapAreReclaimed()
      throws Exception {
    String producer = "//tree_paging/shared:producer";
    String early = "//tree_paging/roots/a:early";
    String late = "//tree_paging/roots/z:late";
    String treeSuffix = "/tree_paging/shared/tree";
    write(
        "tree_paging/shared/tree.bzl",
        """
        def _impl(ctx):
            out = ctx.actions.declare_directory("tree")
            ctx.actions.run_shell(
                outputs = [out],
                command = "mkdir -p %s/nested && printf 'first\\n' > %s/a && printf 'second\\n' > %s/nested/b" % (out.path, out.path, out.path),
            )
            return DefaultInfo(files = depset([out]))
        tree = rule(implementation = _impl)
        """);
    write(
        "tree_paging/shared/BUILD",
        "load(':tree.bzl', 'tree')",
        "package(default_visibility=['//visibility:public'])",
        "tree(name='producer')");
    for (String branch : new String[] {"a", "z"}) {
      String name = branch.equals("a") ? "early" : "late";
      write(
          "tree_paging/roots/" + branch + "/BUILD",
          "genrule(name='"
              + name
              + "', srcs=['"
              + producer
              + "'], outs=['"
              + name
              + ".txt'], cmd='cat $(location "
              + producer
              + ")/a $(location "
              + producer
              + ")/nested/b > $@')");
    }
    AtomicReference<ActionLookupData> producerKey = new AtomicReference<>();
    AtomicReference<TreeEviction> eviction = new AtomicReference<>();
    AtomicReference<TreeFingerprint> lateMetadata = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean earlyCompleted = new AtomicBoolean();
    AtomicInteger producerSpawns = new AtomicInteger();
    AtomicInteger lateSpawns = new AtomicInteger();
    AtomicInteger gates = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getActionLookupData().getLabel() != null
                && event.getActionLookupData().getLabel().toString().equals(producer)
                && event.getOutputMetadataStore() != null) {
              producerKey.set(event.getActionLookupData());
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            try {
              if (event.getSpawn().getOutputFiles().stream()
                  .anyMatch(output -> output.getExecPathString().endsWith(treeSuffix))) {
                assertThat(event.getSpawnResult().isCacheHit()).isFalse();
                producerSpawns.incrementAndGet();
              }
              var owner = event.getActionMetadata().getOwner();
              if (owner != null
                  && owner.getLabel() != null
                  && owner.getLabel().toString().equals(late)) {
                lateSpawns.incrementAndGet();
                for (ActionInput input : event.getSpawn().getInputFiles().flatten()) {
                  if (input instanceof Artifact artifact
                      && artifact.getExecPathString().endsWith(treeSuffix)) {
                    lateMetadata.set(
                        TreeFingerprint.of(
                            artifact,
                            checkNotNull(event.getInputMetadataProvider().getTreeMetadata(input))));
                  }
                }
              }
            } catch (Exception | AssertionError e) {
              failure.compareAndSet(null, e);
            }
          }

          @Subscribe
          public void discovery(ProgressEvent event) {
            try {
              if (event.event().equals("target_completed") && event.subject().equals(early)) {
                earlyCompleted.set(true);
              }
              if (event.event().equals("before_directory")
                  && event.subject().equals("tree_paging/roots/z")) {
                assertThat(earlyCompleted.get()).isTrue();
                gates.incrementAndGet();
                eviction.set(evictTree(checkNotNull(producerKey.get())));
              }
              if (event.event().equals("target_completed") && event.subject().equals(late)) {
                var observed = checkNotNull(eviction.get());
                assertThat(observed.entry().isDone()).isTrue();
                assertThat(observed.entry().getVersion()).isEqualTo(observed.version());
              }
            } catch (Exception | AssertionError e) {
              failure.compareAndSet(null, e);
            }
          }
        });
    buildTarget("//tree_paging/roots/...");
    if (failure.get() != null) {
      throw new AssertionError("Native tree paging callback failed", failure.get());
    }
    var observed = checkNotNull(eviction.get());
    assertThat(gates.get()).isEqualTo(1);
    assertThat(observed.observation().value().get()).isNull();
    assertThat(observed.observation().tree().get()).isNull();
    assertThat(observed.observation().childMap().get()).isNull();
    assertThat(producerSpawns.get()).isEqualTo(1);
    assertThat(lateSpawns.get()).isEqualTo(1);
    assertThat(lateMetadata.get()).isEqualTo(observed.observation().fingerprint());
    assertThat(observed.pager().snapshot().deserializations())
        .isGreaterThan(observed.deserializationsBefore());
    for (String target : new String[] {early, late}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("first\nsecond\n");
    }
  }

  private static WeakTreeObservation observeTreeWithoutRetainingPayload(Handle handle) {
    try (var lease = checkNotNull(handle.acquireResident())) {
      ActionExecutionValue value = lease.value();
      var entry = Iterables.getOnlyElement(value.getAllTreeArtifactValues().entrySet());
      var tree = entry.getValue();
      return new WeakTreeObservation(
          new WeakReference<>(value),
          new WeakReference<>(tree),
          new WeakReference<>(tree.getChildValues()),
          TreeFingerprint.of(entry.getKey(), tree));
    }
  }

  private TreeEviction evictTree(ActionLookupData key) throws Exception {
    var executor = getSkyframeExecutor();
    var pager = checkNotNull(executor.getSkyWalkerActionValuePagerForTesting());
    var handle = checkNotNull(pager.find(key));
    var entry =
        checkNotNull(executor.getEvaluator().getExistingEntryAtCurrentlyEvaluatingVersion(key));
    assertThat(entry.isDone()).isTrue();
    var version = entry.getVersion();
    assertThat(executor.referencesCompletedActionValueForTesting(key, handle)).isTrue();
    handle.durableReady().get(30, TimeUnit.SECONDS);
    var observation = observeTreeWithoutRetainingPayload(handle);
    assertThat(handle.tryEvict()).isTrue();
    GcFinalization.awaitClear(observation.value());
    GcFinalization.awaitClear(observation.tree());
    GcFinalization.awaitClear(observation.childMap());
    assertThat(handle.isResident()).isFalse();
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getVersion()).isEqualTo(version);
    return new TreeEviction(
        pager, handle, entry, version, observation, pager.snapshot().deserializations());
  }

  @Test(timeout = 180000)
  public void coldTreeProjectionSurvivesPagingToggleAndChangesWithProducerGeneration()
      throws Exception {
    String producer = "//tree_lifecycle/shared:producer";
    String early = "//tree_lifecycle/roots/a:early";
    String disabledLate = "//tree_lifecycle/roots/b:disabled_late";
    String enabledLate = "//tree_lifecycle/roots/c:enabled_late";
    String changedLate = "//tree_lifecycle/roots/d:changed_late";
    String suffix = "/tree_lifecycle/shared/tree";
    write("tree_lifecycle/shared/source.txt", "first");
    write(
        "tree_lifecycle/shared/tree.bzl",
        """
        def _impl(ctx):
            out = ctx.actions.declare_directory("tree")
            command = "mkdir -p %s/nested && cp %s %s/a && printf 'second\\n' > %s/nested/b" % (out.path, ctx.file.src.path, out.path, out.path)
            if ctx.attr.extra:
                command += " && printf 'extra\\n' > %s/extra" % out.path
            ctx.actions.run_shell(inputs = [ctx.file.src], outputs = [out], command = command)
            return DefaultInfo(files = depset([out]))
        tree = rule(implementation = _impl, attrs = {
            "src": attr.label(allow_single_file = True),
            "extra": attr.bool(),
        })
        """);
    writeTreeLifecycleBuild(/* extra= */ false);
    for (String label : new String[] {early, disabledLate, enabledLate, changedLate}) {
      String pkg = label.substring(2, label.indexOf(':'));
      String name = label.substring(label.indexOf(':') + 1);
      write(
          pkg + "/BUILD",
          "genrule(name='"
              + name
              + "', srcs=['"
              + producer
              + "'], outs=['"
              + name
              + ".txt'], cmd='cat $(location "
              + producer
              + ")/a $(location "
              + producer
              + ")/nested/b > $@; if [ -f $(location "
              + producer
              + ")/extra ]; then cat $(location "
              + producer
              + ")/extra >> $@; fi')");
    }
    AtomicInteger phase = new AtomicInteger(1);
    AtomicReference<ActionLookupData> producerKey = new AtomicReference<>();
    AtomicReference<Artifact> treeKey = new AtomicReference<>();
    AtomicReference<TreeEviction> initial = new AtomicReference<>();
    AtomicReference<TreeEviction> replacement = new AtomicReference<>();
    AtomicReference<TreeProjection> firstProjection = new AtomicReference<>();
    AtomicReference<TreeProjection> replacementProjection = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicInteger producerSpawns = new AtomicInteger();
    var consumed = new ConcurrentHashMap<String, TreeFingerprint>();
    var consumerSpawns = new ConcurrentHashMap<String, AtomicInteger>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getActionLookupData().getLabel() != null
                && event.getActionLookupData().getLabel().toString().equals(producer)
                && event.getOutputMetadataStore() != null) {
              producerKey.set(event.getActionLookupData());
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            try {
              for (ActionInput output : event.getSpawn().getOutputFiles()) {
                if (output instanceof Artifact artifact
                    && output.getExecPathString().endsWith(suffix)) {
                  // Only the existing ARTIFACT graph key escapes this callback, never its metadata.
                  treeKey.set(artifact);
                  assertThat(event.getSpawnResult().isCacheHit()).isFalse();
                  producerSpawns.incrementAndGet();
                }
              }
              var owner = event.getActionMetadata().getOwner();
              if (owner != null
                  && owner.getLabel() != null
                  && owner.getLabel().toString().startsWith("//tree_lifecycle/roots/")) {
                String label = owner.getLabel().toString();
                consumerSpawns
                    .computeIfAbsent(label, unused -> new AtomicInteger())
                    .incrementAndGet();
                for (ActionInput input : event.getSpawn().getInputFiles().flatten()) {
                  if (input instanceof Artifact artifact
                      && input.getExecPathString().endsWith(suffix)) {
                    consumed.put(
                        label,
                        TreeFingerprint.of(
                            artifact,
                            checkNotNull(event.getInputMetadataProvider().getTreeMetadata(input))));
                  }
                }
              }
            } catch (Exception | AssertionError e) {
              failure.compareAndSet(null, e);
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (!event.event().equals("target_completed") || !event.subject().equals(early)) {
              return;
            }
            try {
              if (phase.get() == 1) {
                firstProjection.set(treeProjection(checkNotNull(treeKey.get())));
                initial.set(evictTree(checkNotNull(producerKey.get())));
              } else if (phase.get() == 4) {
                replacementProjection.set(treeProjection(checkNotNull(treeKey.get())));
                replacement.set(evictTree(checkNotNull(producerKey.get())));
              }
            } catch (Exception | AssertionError e) {
              failure.compareAndSet(null, e);
            }
          }
        });

    buildTarget(early);
    assertNoTreeCallbackFailure(failure);
    TreeEviction old = checkNotNull(initial.get());
    TreeProjection oldProjection = checkNotNull(firstProjection.get());
    assertThat(consumed.get(early)).isEqualTo(old.observation().fingerprint());
    assertThat(producerSpawns.get()).isEqualTo(1);

    evictTreeAgainIfResident(old.handle());
    long beforeDisabled = old.pager().snapshot().deserializations();
    phase.set(2);
    addOptions("--noexperimental_skywalker_page_action_values");
    buildTarget(disabledLate);
    assertNoTreeCallbackFailure(failure);
    assertSameTreeProjection(oldProjection, treeProjection(checkNotNull(treeKey.get())));
    assertThat(old.pager().snapshot().deserializations()).isGreaterThan(beforeDisabled);
    assertThat(consumed.get(disabledLate)).isEqualTo(old.observation().fingerprint());
    assertThat(producerSpawns.get()).isEqualTo(1);

    evictTreeAgainIfResident(old.handle());
    long beforeEnabled = old.pager().snapshot().deserializations();
    phase.set(3);
    addOptions("--experimental_skywalker_page_action_values");
    buildTarget(enabledLate);
    assertNoTreeCallbackFailure(failure);
    assertSameTreeProjection(oldProjection, treeProjection(checkNotNull(treeKey.get())));
    assertThat(old.pager().snapshot().deserializations()).isGreaterThan(beforeEnabled);
    assertThat(consumed.get(enabledLate)).isEqualTo(old.observation().fingerprint());
    assertThat(producerSpawns.get()).isEqualTo(1);
    for (String label : new String[] {early, disabledLate, enabledLate}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(label)).getPath()))
          .isEqualTo("first\nsecond\n");
    }

    evictTreeAgainIfResident(old.handle());
    write("tree_lifecycle/shared/source.txt", "changed-first");
    writeTreeLifecycleBuild(/* extra= */ true);
    phase.set(4);
    buildTarget(early);
    assertNoTreeCallbackFailure(failure);
    TreeEviction changed = checkNotNull(replacement.get());
    TreeProjection changedProjection = checkNotNull(replacementProjection.get());
    assertThat(changed.handle()).isNotSameInstanceAs(old.handle());
    assertThat(changed.handle().key()).isEqualTo(old.handle().key());
    assertThat(changed.handle().generation()).isGreaterThan(old.handle().generation());
    assertThat(changedProjection.reference()).isNotSameInstanceAs(oldProjection.reference());
    assertThat(changedProjection.version()).isNotEqualTo(oldProjection.version());
    assertThat(changed.version()).isNotEqualTo(old.version());
    assertThat(changed.observation().fingerprint().digest())
        .isNotEqualTo(old.observation().fingerprint().digest());
    assertThat(changed.observation().fingerprint().children()).hasSize(3);
    assertThat(changed.observation().value().get()).isNull();
    assertThat(changed.observation().tree().get()).isNull();
    assertThat(changed.observation().childMap().get()).isNull();
    assertThat(producerSpawns.get()).isEqualTo(2);

    // Invalidation may inspect the old generation. Start the final native demand with both
    // generations cold, and with automatic eviction disabled so a stale hydration stays visible.
    evictTreeAgainIfResident(old.handle());
    evictTreeAgainIfResident(changed.handle());
    assertThat(changed.pager().snapshot().encodedResidentTargetBytes()).isEqualTo(Long.MAX_VALUE);
    long beforeChangedLate = changed.pager().snapshot().deserializations();
    phase.set(5);
    buildTarget(changedLate);
    assertNoTreeCallbackFailure(failure);
    assertSameTreeProjection(changedProjection, treeProjection(checkNotNull(treeKey.get())));
    assertThat(changed.pager().snapshot().deserializations()).isGreaterThan(beforeChangedLate);
    assertThat(old.handle().isResident()).isFalse();
    assertThat(consumed.get(changedLate)).isEqualTo(changed.observation().fingerprint());
    assertThat(producerSpawns.get()).isEqualTo(2);
    assertThat(consumerSpawns.get(early).get()).isEqualTo(2);
    for (String label : new String[] {disabledLate, enabledLate, changedLate}) {
      assertThat(consumerSpawns.get(label).get()).isEqualTo(1);
    }
    for (String label : new String[] {early, changedLate}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(label)).getPath()))
          .isEqualTo("changed-first\nsecond\nextra\n");
    }
  }

  private void writeTreeLifecycleBuild(boolean extra) throws Exception {
    write(
        "tree_lifecycle/shared/BUILD",
        "load(':tree.bzl', 'tree')",
        "package(default_visibility=['//visibility:public'])",
        "tree(name='producer', src='source.txt', extra=" + (extra ? "True" : "False") + ")");
  }

  private TreeProjection treeProjection(Artifact key) throws Exception {
    NodeEntry entry =
        checkNotNull(
            getSkyframeExecutor().getEvaluator().getExistingEntryAtCurrentlyEvaluatingVersion(key));
    assertThat(entry.isDone()).isTrue();
    var raw = ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking());
    assertThat(raw).isInstanceOf(SkyValueReference.class);
    return new TreeProjection(entry, entry.getVersion(), (SkyValueReference) raw);
  }

  private static void assertSameTreeProjection(TreeProjection expected, TreeProjection actual) {
    assertThat(actual.entry()).isSameInstanceAs(expected.entry());
    assertThat(actual.version()).isEqualTo(expected.version());
    assertThat(actual.reference()).isSameInstanceAs(expected.reference());
  }

  private static void evictTreeAgainIfResident(Handle handle) {
    if (handle.isResident()) {
      var observation = observeTreeWithoutRetainingPayload(handle);
      assertThat(handle.tryEvict()).isTrue();
      GcFinalization.awaitClear(observation.value());
      GcFinalization.awaitClear(observation.tree());
      GcFinalization.awaitClear(observation.childMap());
    }
    assertThat(handle.isResident()).isFalse();
  }

  private static void assertNoTreeCallbackFailure(AtomicReference<Throwable> failure) {
    if (failure.get() != null) {
      throw new AssertionError("Native tree lifecycle callback failed", failure.get());
    }
  }

  @Test(timeout = 120000)
  public void lateSharedOwnerHydratesFinishedActionStateWithoutRepeatingProducer()
      throws Exception {
    runLateConsumerScenario(/* distinctSharedOwner= */ true);
  }

  @Test(timeout = 120000)
  public void pressureEvictedGraphResultIsReclaimedAndRestoredWithoutRepeatingProducer()
      throws Exception {
    runLateConsumerScenario(
        /* distinctSharedOwner= */ false, /* retireBeforeLate= */ false, /* automatic= */ true);
  }

  @Test(timeout = 120000)
  public void pressureEvictedSharedStateIsReclaimedAndRestoredWithoutRepeatingProducer()
      throws Exception {
    runLateConsumerScenario(
        /* distinctSharedOwner= */ true, /* retireBeforeLate= */ false, /* automatic= */ true);
  }

  @Test(timeout = 120000)
  public void zeroPayloadTargetBuildsWithContinuousPressure() throws Exception {
    addOptions("--experimental_skywalker_action_payload_target_bytes=0");
    writeFixture(/* distinctSharedOwner= */ false);
    AtomicInteger producerSpawns = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(output -> output.getExecPathString().endsWith(SHARED_SUFFIX))) {
              producerSpawns.incrementAndGet();
            }
          }
        });
    buildTarget("//paging/roots/...");
    var pager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    GcFinalization.awaitDone(() -> pager.snapshot().evictions() > 0);
    assertThat(producerSpawns.get()).isEqualTo(1);
    for (String target : new String[] {EARLY, LATE}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("shared-payload\n");
    }
  }

  @Test(timeout = 120000)
  public void zeroPayloadTargetDiamondDoesNotAlternateHydrationIndefinitely() throws Exception {
    addOptions("--experimental_skywalker_action_payload_target_bytes=0", "--jobs=1");
    write(
        "diamond/BUILD",
        """
        genrule(name='shared', outs=['shared.txt'], cmd="printf 'shared\\n' > $@")
        genrule(name='left', srcs=[':shared'], outs=['left.txt'], cmd='cat $(SRCS) > $@')
        genrule(name='right', srcs=[':shared'], outs=['right.txt'], cmd='cat $(SRCS) > $@')
        genrule(name='top', srcs=[':left', ':right'], outs=['top.txt'], cmd='cat $(SRCS) > $@')
        """);
    AtomicInteger spawns = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(output -> output.getExecPathString().contains("/diamond/"))) {
              spawns.incrementAndGet();
            }
          }
        });
    buildTarget("//diamond:top");
    var pager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    // Durability and pressure maintenance are asynchronous and may finish after the build.
    // Observe an actual eviction before sampling; retain the enclosing liveness timeout.
    GcFinalization.awaitDone(() -> pager.snapshot().evictions() > 0);
    var snapshot = pager.snapshot();
    assertThat(snapshot.evictions()).isGreaterThan(0);
    // The packaged regression previously performed 132,337 restorations for nine action pages.
    // This is a generous progress oracle, not a latency or total-memory performance gate.
    assertThat(snapshot.deserializations()).isAtMost(64);
    assertThat(spawns.get()).isEqualTo(4);
    assertThat(
            FileSystemUtils.readContentAsLatin1(
                Iterables.getOnlyElement(getArtifacts("//diamond:top")).getPath()))
        .isEqualTo("shared\nshared\n");
  }

  @Test(timeout = 120000)
  public void retiredColdResultFailsNormallyWithoutRepeatingProducer() throws Exception {
    RecordingBugReporter bugReporter = recordBugReportsAndReinitialize();
    runLateConsumerScenario(/* distinctSharedOwner= */ false, /* retireBeforeLate= */ true);
    assertThat(bugReporter.getExceptions()).isEmpty();
  }

  @Test(timeout = 180000)
  public void graphResetAndExplicitCloseReleaseStoreOwnershipForLaterCommands() throws Exception {
    writeFixture(/* distinctSharedOwner= */ false);
    buildTarget(EARLY);
    var firstPager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());

    getSkyframeExecutor().resetEvaluator();
    assertStoreOwnershipReleased();
    buildTarget(EARLY);
    var secondPager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    assertThat(secondPager).isNotSameInstanceAs(firstPager);

    Thread.currentThread().interrupt();
    try {
      getSkyframeExecutor().closeSkyWalkerActionValuePaging();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      // Keep the deliberately injected interrupt out of the remainder of the test runner.
      Thread.interrupted();
    }
    assertStoreOwnershipReleased();
    buildTarget(EARLY);
    var thirdPager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    assertThat(thirdPager).isNotSameInstanceAs(secondPager);
    assertThat(
            FileSystemUtils.readContentAsLatin1(
                Iterables.getOnlyElement(getArtifacts(EARLY)).getPath()))
        .isEqualTo("shared-payload\n");
  }

  private void assertStoreOwnershipReleased() throws Exception {
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    java.nio.file.Path database =
        java.nio.file.Path.of(
            getOutputBase().getRelative("skywalker/action-values.sqlite").getPathString());
    // Opening this exact database would fail if the previous pager still owned its daemon lock.
    try (var reopened = SqliteCompletionStore.open(database, 16L << 20, 1024)) {
      assertThat(reopened).isNotNull();
    }
  }

  @Test(timeout = 180000)
  public void retainedColdReferenceSurvivesPagingDisabledThenEnabledOnLaterCommands()
      throws Exception {
    writeFixture(/* distinctSharedOwner= */ false);
    write(
        "paging/roots/zz/BUILD",
        "genrule(name='latest', srcs=['"
            + PRIMARY
            + "'], outs=['latest.txt'], cmd='cat $(SRCS) > $@')");
    AtomicReference<ActionLookupData> producerKey = new AtomicReference<>();
    AtomicReference<Eviction> firstEviction = new AtomicReference<>();
    AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
    AtomicInteger producerSpawns = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getActionLookupData().getLabel() != null
                && event.getActionLookupData().getLabel().toString().equals(PRIMARY)
                && event.getOutputMetadataStore() != null) {
              producerKey.set(event.getActionLookupData());
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(output -> output.getExecPathString().endsWith(SHARED_SUFFIX))) {
              producerSpawns.incrementAndGet();
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (event.event().equals("target_completed")
                && event.subject().equals(EARLY)
                && firstEviction.get() == null) {
              try {
                // The first collection assertion still happens inside the active build.
                firstEviction.set(evictPrimary(checkNotNull(producerKey.get())));
              } catch (Exception | AssertionError failure) {
                callbackFailure.compareAndSet(null, failure);
              }
            }
          }
        });

    buildTarget(EARLY);
    if (callbackFailure.get() != null) {
      throw new AssertionError("Initial command's paging callback failed", callbackFailure.get());
    }
    Eviction observed = checkNotNull(firstEviction.get());
    assertThat(observed.observation().original().get()).isNull();

    // Reporting is allowed to rehydrate after the causal gate. Make each next command start cold.
    evictAgainIfResident(observed.handle());
    long beforeDisabled = observed.pager().snapshot().deserializations();
    addOptions("--noexperimental_skywalker_page_action_values");
    buildTarget(LATE);
    assertThat(observed.pager().snapshot().deserializations()).isGreaterThan(beforeDisabled);

    evictAgainIfResident(observed.handle());
    long beforeEnabled = observed.pager().snapshot().deserializations();
    addOptions("--experimental_skywalker_page_action_values");
    buildTarget("//paging/roots/zz:latest");
    assertThat(observed.pager().snapshot().deserializations()).isGreaterThan(beforeEnabled);
    assertThat(producerSpawns.get()).isEqualTo(1);
    for (String target : new String[] {EARLY, LATE, "//paging/roots/zz:latest"}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("shared-payload\n");
    }
  }

  private static void evictAgainIfResident(Handle handle) {
    if (handle.isResident()) {
      WeakObservation observation = observeWithoutRetainingPayload(handle);
      assertThat(handle.tryEvict()).isTrue();
      GcFinalization.awaitClear(observation.original());
    }
    assertThat(handle.isResident()).isFalse();
  }

  private void writeFixture(boolean distinctSharedOwner) throws Exception {
    write("paging/shared/source.txt", "shared-payload");
    write(
        "paging/shared/shared.bzl",
        """
        def _impl(ctx):
            out = ctx.actions.declare_file("shared.out")
            ctx.actions.run_shell(
                inputs = [ctx.file.src],
                outputs = [out],
                command = "cp %s %s" % (ctx.file.src.path, out.path),
                progress_message = "Shared producer " + ctx.label.name,
            )
            return DefaultInfo(files = depset([out]))

        shared = rule(implementation = _impl, attrs = {
            "src": attr.label(allow_single_file = True),
        })
        """);
    write(
        "paging/shared/BUILD",
        """
        load(":shared.bzl", "shared")
        package(default_visibility = ["//visibility:public"])
        shared(name = "owner_a", src = "source.txt")
        shared(name = "owner_b", src = "source.txt")
        """);
    write(
        "paging/roots/a/BUILD",
        "genrule(name='early', srcs=['"
            + PRIMARY
            + "'], outs=['early.txt'], cmd='cat $(SRCS) > $@')");
    write(
        "paging/roots/z/BUILD",
        "genrule(name='late', srcs=['"
            + (distinctSharedOwner ? SECONDARY : PRIMARY)
            + "'], outs=['late.txt'], cmd='cat $(SRCS) > $@')");
  }

  /** This helper's frame and its lease have gone away before the caller requests collection. */
  private static WeakObservation observeWithoutRetainingPayload(Handle handle) {
    try (var lease = checkNotNull(handle.acquireResident())) {
      ActionExecutionValue value = (ActionExecutionValue) lease.value();
      return new WeakObservation(new WeakReference<>(value), Fingerprint.of(value));
    }
  }

  private Eviction evictPrimary(ActionLookupData key) throws Exception {
    return evictPrimary(key, /* automatic= */ false);
  }

  private Eviction evictPrimary(ActionLookupData key, boolean automatic) throws Exception {
    var executor = getSkyframeExecutor();
    var pager = checkNotNull(executor.getSkyWalkerActionValuePagerForTesting());
    Handle handle = checkNotNull(pager.find(key));
    NodeEntry entry =
        checkNotNull(executor.getEvaluator().getExistingEntryAtCurrentlyEvaluatingVersion(key));
    assertThat(entry.isDone()).isTrue();
    Version version = entry.getVersion();
    assertThat(executor.referencesCompletedActionValueForTesting(key, handle)).isTrue();
    handle.durableReady().get(30, TimeUnit.SECONDS);
    WeakObservation observation = observeWithoutRetainingPayload(handle);
    if (automatic) {
      pager.setEncodedResidentTargetBytes(0);
      GcFinalization.awaitDone(() -> !handle.isResident());
      // Isolate this causal gate from unrelated reporting reads later in the build. The separate
      // zero-target test keeps pressure enabled continuously through the whole command.
      pager.setEncodedResidentTargetBytes(Long.MAX_VALUE);
    } else {
      assertThat(handle.tryEvict()).isTrue();
    }
    assertThat(handle.isResident()).isFalse();
    assertThat(executor.referencesCompletedActionValueForTesting(key, handle)).isTrue();
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getVersion()).isEqualTo(version);
    // Checking only a pager field would miss a strong alias in the native graph or Finished.
    GcFinalization.awaitClear(observation.original());
    assertThat(handle.isResident()).isFalse();
    return new Eviction(
        pager,
        handle,
        entry,
        version,
        observation,
        pager.snapshot().deserializations(),
        pager.snapshot().synchronousColdReads());
  }

  private void runLateConsumerScenario(boolean distinctSharedOwner) throws Exception {
    runLateConsumerScenario(distinctSharedOwner, /* retireBeforeLate= */ false);
  }

  private void runLateConsumerScenario(boolean distinctSharedOwner, boolean retireBeforeLate)
      throws Exception {
    runLateConsumerScenario(distinctSharedOwner, retireBeforeLate, /* automatic= */ false);
  }

  private void runLateConsumerScenario(
      boolean distinctSharedOwner, boolean retireBeforeLate, boolean automatic) throws Exception {
    writeFixture(distinctSharedOwner);
    AtomicReference<ActionLookupData> producerKey = new AtomicReference<>();
    AtomicReference<Eviction> eviction = new AtomicReference<>();
    AtomicReference<Fingerprint> lateInput = new AtomicReference<>();
    AtomicReference<Fingerprint> sharedOriginal = new AtomicReference<>();
    AtomicReference<Fingerprint> sharedTransformed = new AtomicReference<>();
    AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
    AtomicBoolean earlyCompleted = new AtomicBoolean();
    AtomicInteger producerSpawns = new AtomicInteger();
    AtomicInteger lateSpawns = new AtomicInteger();
    AtomicInteger sharedEvents = new AtomicInteger();
    AtomicInteger gates = new AtomicInteger();
    AtomicLong earlySequence = new AtomicLong();
    AtomicLong lateSequence = new AtomicLong();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getActionLookupData().getLabel() != null
                && event.getActionLookupData().getLabel().toString().equals(PRIMARY)
                && event.getOutputMetadataStore() != null) {
              producerKey.set(event.getActionLookupData());
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            try {
              if (event.getSpawn().getOutputFiles().stream()
                  .anyMatch(output -> output.getExecPathString().endsWith(SHARED_SUFFIX))) {
                assertThat(event.getSpawnResult().isCacheHit()).isFalse();
                producerSpawns.incrementAndGet();
              }
              var owner = event.getActionMetadata().getOwner();
              if (owner != null
                  && owner.getLabel() != null
                  && owner.getLabel().toString().equals(LATE)) {
                lateSpawns.incrementAndGet();
                for (ActionInput input : event.getSpawn().getInputFiles().flatten()) {
                  if (input instanceof Artifact artifact
                      && artifact.getExecPathString().endsWith(SHARED_SUFFIX)) {
                    lateInput.set(
                        Fingerprint.of(
                            artifact,
                            checkNotNull(
                                event.getInputMetadataProvider().getInputMetadata(input))));
                  }
                }
              }
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }

          @Subscribe
          public void shared(SharedActionEvent event) {
            try {
              if (event.getExecuted().getAllFileValues().keySet().stream()
                  .noneMatch(artifact -> artifact.getExecPathString().endsWith(SHARED_SUFFIX))) {
                return;
              }
              Fingerprint original = Fingerprint.of(event.getExecuted());
              if (original.execPath().endsWith(SHARED_SUFFIX)) {
                sharedEvents.incrementAndGet();
                sharedOriginal.set(original);
                sharedTransformed.set(Fingerprint.of(event.getTransformed()));
              }
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }

          @Subscribe
          public void discovery(ProgressEvent event) {
            try {
              if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
                earlyCompleted.set(true);
                earlySequence.set(event.sequence());
              }
              if (event.event().equals("before_directory")
                  && event.subject().equals("paging/roots/z")) {
                gates.incrementAndGet();
                lateSequence.set(event.sequence());
                assertThat(earlyCompleted.get()).isTrue();
                eviction.set(evictPrimary(checkNotNull(producerKey.get()), automatic));
                if (retireBeforeLate) {
                  eviction.get().handle().close();
                }
              }
              if (event.event().equals("target_completed") && event.subject().equals(LATE)) {
                Eviction observed = checkNotNull(eviction.get());
                assertThat(
                        getSkyframeExecutor()
                            .getEvaluator()
                            .getExistingEntryAtCurrentlyEvaluatingVersion(producerKey.get()))
                    .isSameInstanceAs(observed.entry());
                assertThat(observed.entry().isDone()).isTrue();
                assertThat(observed.entry().getVersion()).isEqualTo(observed.version());
              }
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }
        });

    if (retireBeforeLate) {
      BuildFailedException failure =
          assertThrows(BuildFailedException.class, () -> buildTarget("//paging/roots/..."));
      assertThat(failure).hasMessageThat().contains("retained Skyframe value");
      assertThat(failure.getDetailedExitCode().getFailureDetail().getExecution().getCode())
          .isEqualTo(Execution.Code.ACTION_INPUT_READ_IO_EXCEPTION);
    } else {
      buildTarget("//paging/roots/...");
    }

    if (callbackFailure.get() != null) {
      throw new AssertionError("Native paging callback failed", callbackFailure.get());
    }
    Eviction observed = checkNotNull(eviction.get());
    assertThat(gates.get()).isEqualTo(1);
    assertThat(earlySequence.get()).isLessThan(lateSequence.get());
    assertThat(observed.observation().original().get()).isNull();
    assertThat(producerSpawns.get()).isEqualTo(1);
    if (retireBeforeLate) {
      assertThat(lateSpawns.get()).isEqualTo(0);
      assertThat(lateInput.get()).isNull();
      assertThat(sharedEvents.get()).isEqualTo(0);
      return;
    }
    assertThat(lateSpawns.get()).isEqualTo(1);
    if (!distinctSharedOwner) {
      assertThat(observed.pager().snapshot().synchronousColdReads())
          .isEqualTo(observed.synchronousColdReadsBefore());
    }
    assertThat(observed.pager().snapshot().deserializations())
        .isGreaterThan(observed.deserializationsBefore());
    Fingerprint consumed = checkNotNull(lateInput.get());
    consumed.assertSameFileAs(observed.observation().fingerprint());
    assertThat(consumed.owner()).isEqualTo(distinctSharedOwner ? SECONDARY : PRIMARY);
    assertThat(sharedEvents.get()).isEqualTo(distinctSharedOwner ? 1 : 0);
    if (distinctSharedOwner) {
      checkNotNull(sharedOriginal.get()).assertSameFileAs(observed.observation().fingerprint());
      checkNotNull(sharedTransformed.get()).assertSameFileAs(observed.observation().fingerprint());
      assertThat(sharedOriginal.get().owner()).isEqualTo(PRIMARY);
      assertThat(sharedTransformed.get().owner()).isEqualTo(SECONDARY);
    }
    for (String target : new String[] {EARLY, LATE}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("shared-payload\n");
    }
  }
}
