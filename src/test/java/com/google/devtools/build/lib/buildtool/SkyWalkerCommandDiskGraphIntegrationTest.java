// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.SpawnExecutedEvent;
import com.google.devtools.build.lib.buildtool.buildevent.BuildStartingEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.runtime.commands.CqueryCommand;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skywalker.CommandDiskGraphSession;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Real native build bootstrap and command ownership; opaque pins are not a native heap bound. */
@RunWith(JUnit4.class)
public final class SkyWalkerCommandDiskGraphIntegrationTest extends BuildIntegrationTestCase {
  private static final String COPY = "//commanddisk:copy";
  private static final String MODES_FAILURE =
      "Command disk graph requires a SkyWalker build with incremental edges, remote analysis"
          + " caching OFF, and all optional payload pagers OFF";
  private static final String BUDGET_FAILURE =
      "Command disk graph declared budget must be between 67108864 and 4294967296 bytes";
  private static final List<String> OPTIONAL_PAGERS =
      List.of(
          "experimental_skywalker_page_action_values",
          "experimental_skywalker_page_package_values",
          "experimental_skywalker_page_runfiles_values",
          "experimental_skywalker_publish_native_filegroups");

  private record Observation(
      String phase, CommandDiskGraphSession session, CommandDiskGraphSession.Snapshot snapshot) {}

  private final List<Boolean> diskBackendsAtBuildStart = new CopyOnWriteArrayList<>();
  private final List<Observation> observations = new CopyOnWriteArrayList<>();
  private final List<Throwable> observerFailures = new CopyOnWriteArrayList<>();
  private final AtomicInteger spawns = new AtomicInteger();
  private final AtomicReference<Path> output = new AtomicReference<>();
  private final AtomicReference<Artifact> completedOutput = new AtomicReference<>();
  private boolean resetInAfterCommand;

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder()
        .addBlazeModule(
            new BlazeModule() {
              private CommandEnvironment command;

              @Override
              public void beforeCommand(CommandEnvironment env) {
                command = env;
              }

              @Override
              public void afterCommand() {
                var executor = command.getSkyframeExecutor();
                var session = executor.getSkyWalkerCommandDiskGraphForTesting();
                if (session == null || !session.evaluatorClaimed()) {
                  return;
                }
                try {
                  observeFinalOwner("afterCommand", session);
                  assertThat(session.snapshot().evaluatorReleased()).isFalse();
                  if (resetInAfterCommand) {
                    var beforeReset = session.snapshot();
                    executor.resetEvaluator();
                    assertThat(executor.getSkyWalkerCommandDiskGraphForTesting())
                        .isSameInstanceAs(session);
                    assertThat(executor.getEvaluator().getInMemoryGraph())
                        .isNotSameInstanceAs(session.graph());
                    assertThat(session.snapshot().evaluatorReleased()).isTrue();
                    // This is an evaluator retirement, not the end of native alias ownership.
                    assertThat(session.snapshot().opaque()).isEqualTo(beforeReset.opaque());
                    observeFinalOwner("afterReset", session);
                  }
                } catch (Throwable failure) {
                  observerFailures.add(failure);
                }
              }

              @Override
              public void commandComplete() {
                var session =
                    command.getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting();
                if (session == null || !session.evaluatorClaimed()) {
                  return;
                }
                try {
                  observeFinalOwner("commandComplete", session);
                  assertThat(session.snapshot().evaluatorReleased()).isEqualTo(resetInAfterCommand);
                } catch (Throwable failure) {
                  observerFailures.add(failure);
                }
              }
            });
  }

  @Before
  public void observeNativeBuildAndFinalOwnership() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void buildStarting(BuildStartingEvent event) {
            try {
              var session = getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting();
              diskBackendsAtBuildStart.add(session != null);
              if (session == null) {
                assertThat(getSkyframeExecutor().getEvaluator().getInMemoryGraph())
                    .isNotInstanceOf(DiskBackedProcessableGraph.class);
                return;
              }
              // Sync must select the backend before any BuildTool evaluation or build events.
              assertThat(getSkyframeExecutor().getEvaluator().getInMemoryGraph())
                  .isSameInstanceAs(session.graph());
              assertThat(session.graph()).isInstanceOf(DiskBackedProcessableGraph.class);
              var snapshot = session.snapshot();
              assertThat(snapshot.evaluatorClaimed()).isTrue();
              assertThat(snapshot.evaluatorReleased()).isFalse();
              assertThat(snapshot.closed()).isFalse();
              assertThat(snapshot.reservedCapacityBytes())
                  .isEqualTo(snapshot.declaredBudgetBytes());
              assertActiveDatabase();
              observations.add(new Observation("buildStarting", session, snapshot));
            } catch (Throwable failure) {
              observerFailures.add(failure);
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (!COPY.equals(String.valueOf(event.getActionMetadata().getOwner().getLabel()))) {
              return;
            }
            try {
              assertThat(event.getExitCode()).isEqualTo(0);
              completedOutput.set(event.getActionMetadata().getPrimaryOutput());
              output.set(event.getActionMetadata().getPrimaryOutput().getPath());
              spawns.incrementAndGet();
            } catch (Throwable failure) {
              observerFailures.add(failure);
            }
          }
        });
  }

  private void fixture() throws Exception {
    write("commanddisk/input", "first native bytes");
    write(
        "commanddisk/BUILD",
        "filegroup(name='leaf', srcs=['input'])",
        "filegroup(name='root', srcs=[':leaf'])",
        "genrule(name='copy', srcs=[':root'], outs=['copied'], cmd='cat $(SRCS) >$@')");
  }

  private void observeFinalOwner(String phase, CommandDiskGraphSession session)
      throws IOException, InterruptedException {
    var snapshot = session.snapshot();
    assertThat(snapshot.closing()).isFalse();
    assertThat(snapshot.closed()).isFalse();
    assertThat(snapshot.evaluatorClaimed()).isTrue();
    assertThat(snapshot.reservedCapacityBytes()).isEqualTo(snapshot.declaredBudgetBytes());
    assertThat(snapshot.opaque().closed()).isFalse();
    assertThat(snapshot.opaque().keyRepresentatives()).isGreaterThan(0);
    assertThat(snapshot.opaque().keyIdentities()).isGreaterThan(0);
    assertThat(snapshot.opaque().values()).isGreaterThan(0);
    assertThat(snapshot.opaque().declaredControlBytes()).isGreaterThan(0);
    assertThat(snapshot.opaque().declaredPinBytes()).isGreaterThan(0);
    assertThat(snapshot.opaque().capacityRejections()).isEqualTo(0);
    assertThat(snapshot.graph().recordsWritten()).isGreaterThan(0);
    assertThat(snapshot.graph().payloadBytesRead()).isGreaterThan(0);
    assertThat(snapshot.graph().capacityRejections()).isEqualTo(0);
    // The real completed genrule is read from its SQL payload row at both final observer
    // boundaries, including after an optional evaluator reset. recordsRead counts eager native
    // node reconstruction, not these DONE payload reads; no synthetic node is introduced.
    var artifact = completedOutput.get();
    assertThat(artifact).isNotNull();
    var key = Artifact.key(artifact);
    assertThat(key).isInstanceOf(ActionLookupData.class);
    var entry = session.graph().get(null, Reason.OTHER, key);
    assertThat(entry).isNotNull();
    assertThat(entry.isDone()).isTrue();
    var first = entry.getValueMaybeWithMetadataNonBlocking();
    var afterFirst = session.snapshot();
    assertThat(afterFirst.graph().payloadBytesRead())
        .isGreaterThan(snapshot.graph().payloadBytesRead());
    var second = entry.getValueMaybeWithMetadataNonBlocking();
    var afterSecond = session.snapshot();
    assertThat(afterSecond.graph().payloadBytesRead())
        .isGreaterThan(afterFirst.graph().payloadBytesRead());
    assertThat(second).isSameInstanceAs(first);
    assertThat(ValueWithMetadata.justValue(first)).isInstanceOf(ActionExecutionValue.class);
    assertThat(((ActionExecutionValue) ValueWithMetadata.justValue(first)).getAllFileValues())
        .containsKey(artifact);
    assertThat(afterSecond.graph().recordsRead()).isEqualTo(snapshot.graph().recordsRead());
    assertThat(afterSecond.graph().activeDelegates()).isEqualTo(snapshot.graph().activeDelegates());
    assertActiveDatabase();
    observations.add(new Observation(phase, session, afterSecond));
  }

  private List<Path> commandDirectories() throws IOException {
    var parent = getOutputBase().getRelative("skywalker");
    if (!parent.exists()) {
      return List.of();
    }
    return parent.getDirectoryEntries().stream()
        .filter(path -> path.getBaseName().startsWith("command-opaque-"))
        .toList();
  }

  private void assertActiveDatabase() throws IOException {
    var directories = commandDirectories();
    assertThat(directories).hasSize(1);
    assertThat(directories.getFirst().getRelative("graph.sqlite").getFileSize()).isGreaterThan(0);
  }

  private void assertOutput(String contents, int expectedSpawns) throws IOException {
    assertThat(observerFailures).isEmpty();
    assertThat(spawns.get()).isEqualTo(expectedSpawns);
    assertThat(output.get()).isNotNull();
    // The evaluator has already retired for disk commands. Read the actual output captured from
    // the native action instead of asking a replacement evaluator to recreate configured targets.
    assertThat(FileSystemUtils.readContentAsLatin1(output.get())).isEqualTo(contents + "\n");
  }

  private UUID assertRetired(int observationOffset, boolean reset) throws IOException {
    assertThat(observerFailures).isEmpty();
    var commandObservations = observations.subList(observationOffset, observations.size());
    assertThat(commandObservations.stream().map(Observation::phase).toList())
        .containsExactlyElementsIn(
            reset
                ? List.of("buildStarting", "afterCommand", "afterReset", "commandComplete")
                : List.of("buildStarting", "afterCommand", "commandComplete"))
        .inOrder();
    var session = commandObservations.getFirst().session();
    for (var observation : commandObservations) {
      assertThat(observation.session()).isSameInstanceAs(session);
      assertThat(observation.snapshot().opaque().epoch())
          .isEqualTo(commandObservations.getFirst().snapshot().opaque().epoch());
    }
    var last = getSkyframeExecutor().getLastCommandDiskGraphSnapshotForTesting();
    assertThat(last).isEqualTo(session.snapshot());
    assertThat(last.declaredBudgetBytes()).isEqualTo(CommandDiskGraphSession.DEFAULT_BUDGET_BYTES);
    assertThat(last.evaluatorClaimed()).isTrue();
    assertThat(last.evaluatorReleased()).isTrue();
    assertThat(last.closing()).isTrue();
    assertThat(last.closed()).isTrue();
    assertThat(last.reservedCapacityBytes()).isEqualTo(0);
    assertThat(last.opaque().closed()).isTrue();
    assertThat(last.opaque().keyRepresentatives()).isEqualTo(0);
    assertThat(last.opaque().keyIdentities()).isEqualTo(0);
    assertThat(last.opaque().values()).isEqualTo(0);
    assertThat(last.opaque().versions()).isEqualTo(0);
    assertThat(last.opaque().declaredControlBytes()).isEqualTo(0);
    assertThat(last.opaque().declaredPinBytes()).isEqualTo(0);
    assertThat(getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting()).isNull();
    assertThat(getSkyframeExecutor().getEvaluator().getInMemoryGraph())
        .isNotInstanceOf(DiskBackedProcessableGraph.class);
    assertThat(commandDirectories()).isEmpty();
    return last.opaque().epoch();
  }

  private void assertRejectedBeforeOpening(String message) throws Exception {
    var failure = assertThrows(AbruptExitException.class, () -> buildTarget(COPY));
    assertThat(failure).hasMessageThat().isEqualTo(message);
    assertThat(failure.getDetailedExitCode().getFailureDetail().getBuildConfiguration().getCode())
        .isEqualTo(FailureDetails.BuildConfiguration.Code.INVALID_BUILD_OPTIONS);
    assertThat(observerFailures).isEmpty();
    assertThat(diskBackendsAtBuildStart).isEmpty();
    assertThat(observations).isEmpty();
    assertThat(spawns.get()).isEqualTo(0);
    assertThat(getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting()).isNull();
    assertThat(getSkyframeExecutor().getLastCommandDiskGraphSnapshotForTesting()).isNull();
    assertThat(commandDirectories()).isEmpty();
  }

  private void rejectFixture() throws Exception {
    write("commanddisk/BUILD", "fail('rejected options must not load this package')");
    addOptions("--experimental_skywalker_command_disk_graph");
  }

  @Test(timeout = 120000)
  public void defaultOffBuildUsesOrdinaryGraphAndExecutesNativeAction() throws Exception {
    fixture();
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("first native bytes", 1);
    assertThat(diskBackendsAtBuildStart).containsExactly(false);
    assertThat(observations).isEmpty();
    assertThat(getSkyframeExecutor().getLastCommandDiskGraphSnapshotForTesting()).isNull();
    assertThat(commandDirectories()).isEmpty();
  }

  @Test(timeout = 120000)
  public void enabledBuildUsesDiskGraphBeforeBuildStartingAndKeepsFinalObserversAlive()
      throws Exception {
    fixture();
    addOptions("--experimental_skywalker_command_disk_graph");
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("first native bytes", 1);
    assertThat(diskBackendsAtBuildStart).containsExactly(true);
    assertRetired(0, false);
  }

  @Test(timeout = 120000)
  public void earlyEvaluatorResetPreservesNativePinsUntilCommandComplete() throws Exception {
    fixture();
    addOptions("--experimental_skywalker_command_disk_graph");
    resetInAfterCommand = true;
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("first native bytes", 1);
    assertRetired(0, true);
  }

  @Test(timeout = 120000)
  public void blockedParentReportsInstallationIoAndNextCommandRecovers() throws Exception {
    fixture();
    addOptions("--experimental_skywalker_command_disk_graph");
    var sentinel = getOutputBase().getRelative("skywalker");
    String sentinelContents = "the graph parent is deliberately a regular file\n";
    FileSystemUtils.writeContentAsLatin1(sentinel, sentinelContents);

    var failure = assertThrows(AbruptExitException.class, () -> buildTarget(COPY));

    assertThat(failure).hasMessageThat().isEqualTo("Cannot open command-owned disk graph");
    assertThat(failure).hasCauseThat().isInstanceOf(IOException.class);
    assertThat(failure.getDetailedExitCode().getFailureDetail().getFilesystem().getCode())
        .isEqualTo(FailureDetails.Filesystem.Code.SERVER_FILE_WRITE_FAILURE);
    assertThat(observerFailures).isEmpty();
    assertThat(diskBackendsAtBuildStart).isEmpty();
    assertThat(observations).isEmpty();
    assertThat(spawns.get()).isEqualTo(0);
    assertThat(FileSystemUtils.readContentAsLatin1(sentinel)).isEqualTo(sentinelContents);
    var failed = getSkyframeExecutor().getLastCommandDiskGraphSnapshotForTesting();
    assertThat(failed).isNotNull();
    assertThat(failed.evaluatorClaimed()).isFalse();
    assertThat(failed.evaluatorReleased()).isFalse();
    assertThat(failed.closed()).isTrue();
    assertThat(failed.reservedCapacityBytes()).isEqualTo(0);
    assertThat(failed.graph()).isNull();
    assertThat(failed.opaque().closed()).isTrue();
    assertThat(failed.opaque().keyRepresentatives()).isEqualTo(0);
    assertThat(failed.opaque().keyIdentities()).isEqualTo(0);
    assertThat(failed.opaque().values()).isEqualTo(0);
    assertThat(failed.opaque().versions()).isEqualTo(0);
    assertThat(failed.opaque().declaredControlBytes()).isEqualTo(0);
    assertThat(failed.opaque().declaredPinBytes()).isEqualTo(0);
    assertThat(getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting()).isNull();

    // Remove only this named sentinel. The failed owner must already have released all resources;
    // the next command installs a fresh graph instead of adopting or falling back from that owner.
    assertThat(sentinel.delete()).isTrue();
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("first native bytes", 1);
    assertThat(diskBackendsAtBuildStart).containsExactly(true);
    assertThat(assertRetired(0, false)).isNotEqualTo(failed.opaque().epoch());
  }

  @Test(timeout = 240000)
  public void enabledCommandsUseFreshEpochsAndOptOutRestoresOrdinaryNativeBehavior()
      throws Exception {
    fixture();
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("first native bytes", 1);

    addOptions("--experimental_skywalker_command_disk_graph");
    write("commanddisk/input", "second command has different bytes");
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("second command has different bytes", 2);
    UUID first = assertRetired(0, false);

    int offset = observations.size();
    write("commanddisk/input", "third command has new native bytes again");
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("third command has new native bytes again", 3);
    UUID second = assertRetired(offset, false);
    assertThat(second).isNotEqualTo(first);

    addOptions("--noexperimental_skywalker_command_disk_graph");
    offset = observations.size();
    write("commanddisk/input", "fourth command returns to the ordinary graph");
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertOutput("fourth command returns to the ordinary graph", 4);
    assertThat(diskBackendsAtBuildStart).containsExactly(false, true, true, false).inOrder();
    assertThat(observations).hasSize(offset);
    assertThat(getSkyframeExecutor().getSkyWalkerCommandDiskGraphForTesting()).isNull();
    assertThat(getSkyframeExecutor().getLastCommandDiskGraphSnapshotForTesting().opaque().epoch())
        .isEqualTo(second);
    assertThat(commandDirectories()).isEmpty();
  }

  @Test(timeout = 120000)
  public void invalidBudgetAndBudgetWithoutActivationAreRejectedBeforeOpening() throws Exception {
    rejectFixture();
    for (long bytes : new long[] {67108863L, 4294967297L}) {
      addOptions("--experimental_skywalker_command_disk_graph_budget_bytes=" + bytes);
      assertRejectedBeforeOpening(BUDGET_FAILURE);
    }
    addOptions(
        "--noexperimental_skywalker_command_disk_graph",
        "--experimental_skywalker_command_disk_graph_budget_bytes=67108864");
    assertRejectedBeforeOpening("Command disk graph budget requires its activation flag");
  }

  @Test(timeout = 120000)
  public void missingSkyWalkerAndNonBuildCommandAreRejectedBeforeOpening() throws Exception {
    rejectFixture();
    addOptions("--noexperimental_skywalker");
    assertRejectedBeforeOpening(MODES_FAILURE);
    addOptions("--experimental_skywalker");
    runtimeWrapper.newCommand(CqueryCommand.class);
    assertRejectedBeforeOpening(MODES_FAILURE);
  }

  @Test(timeout = 120000)
  public void missingIncrementalEdgesAreRejectedBeforeOpening() throws Exception {
    rejectFixture();
    addOptions("--notrack_incremental_state", "--nokeep_state_after_build");
    assertRejectedBeforeOpening(MODES_FAILURE);
  }

  @Test(timeout = 120000)
  public void optionalPayloadPagersAreRejectedBeforeOpening() throws Exception {
    rejectFixture();
    for (String selected : OPTIONAL_PAGERS) {
      for (String flag : OPTIONAL_PAGERS) {
        addOptions("--no" + flag);
      }
      addOptions("--" + selected);
      assertRejectedBeforeOpening(MODES_FAILURE);
    }
  }

  @Test(timeout = 120000)
  public void remoteAnalysisModeIsRejectedBeforeOpening() throws Exception {
    rejectFixture();
    // This mode requires no remote service; the command selector must reject it before evaluation.
    addOptions("--experimental_remote_analysis_cache_mode=dump_upload_manifest_only");
    assertRejectedBeforeOpening(MODES_FAILURE);
  }
}
