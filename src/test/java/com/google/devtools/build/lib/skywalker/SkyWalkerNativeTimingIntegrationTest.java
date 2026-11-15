// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.devtools.build.lib.actions.NativeExecutionTrace.Event;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.util.ExitCode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Real native action/cache hooks and command publication; sandbox payload timing is a separate
 * gate.
 */
@RunWith(JUnit4.class)
public final class SkyWalkerNativeTimingIntegrationTest extends BuildIntegrationTestCase {
  @Rule public final TemporaryFolder traces = new TemporaryFolder();

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder().addBlazeModule(new SkyWalkerNativeTimingModule());
  }

  private void fileWriteFixture() throws Exception {
    write(
        "timing/defs.bzl",
        "def _impl(ctx):",
        "    out = ctx.actions.declare_file(ctx.label.name + '.out')",
        "    ctx.actions.write(out, 'native timing fixture')",
        "    return [DefaultInfo(files = depset([out]))]",
        "write_rule = rule(implementation = _impl)");
    write("timing/BUILD", "load(':defs.bzl', 'write_rule')", "write_rule(name = 'out')");
    addOptions("--noenforce_project_configs");
  }

  private Path traceTo(String name) {
    Path path = traces.getRoot().toPath().resolve(name);
    addOptions("--experimental_skywalker_native_trace=" + path);
    return path;
  }

  private static List<NativeTimingTestReader.Observation> targetEvents(Path path) throws Exception {
    var trace = NativeTimingTestReader.read(Files.readAllBytes(path));
    assertThat(trace.complete()).isTrue();
    return trace.events().stream()
        .filter(event -> event.identity().label().equals(List.of("", "timing", "out")))
        .toList();
  }

  @Test(timeout = 180000)
  public void nativeMissThenAcceptedCacheHitUsesSameExactIdentityWithSkyWalkerDisabled()
      throws Exception {
    fileWriteFixture();
    Path coldPath = traceTo("cold.trace");
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    assertThat(runtimeWrapper.getLastCommandResult().getExitCode()).isEqualTo(ExitCode.SUCCESS);
    var cold = targetEvents(coldPath);
    var coldKinds = cold.stream().map(NativeTimingTestReader.Observation::event).toList();
    assertThat(coldKinds)
        .containsAtLeast(
            Event.DEPENDENCY_DEMAND,
            Event.COMPUTE_ATTEMPT,
            Event.ACTION_BINDING,
            Event.ACTION_CACHE_MISS,
            Event.EXECUTION_OWNER_SELECTION,
            Event.ACTION_RESULT_ACCEPTED_FOR_PUBLICATION,
            Event.ACTION_GRAPH_VALUE_COMMITTED);
    assertThat(coldKinds).doesNotContain(Event.ACTION_CACHE_HIT);
    var decision =
        cold.stream()
            .filter(event -> event.event() == Event.ACTION_CACHE_MISS)
            .findFirst()
            .orElseThrow();
    var demand =
        cold.stream()
            .filter(event -> event.event() == Event.DEPENDENCY_DEMAND)
            .mapToLong(NativeTimingTestReader.Observation::nanos)
            .min()
            .orElseThrow();
    assertThat(decision.nanos() - demand).isAtLeast(0);
    assertThat(cold.stream().map(NativeTimingTestReader.Observation::identity).distinct().toList())
        .containsExactly(decision.identity());
    assertCompletionEndpoints(cold);

    // Recreate the evaluator, keeping the real native local action cache and output files.
    getSkyframeExecutor().resetEvaluator();
    Path warmPath = traceTo("warm.trace");
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    assertThat(runtimeWrapper.getLastCommandResult().getExitCode()).isEqualTo(ExitCode.SUCCESS);
    var warm = targetEvents(warmPath);
    var warmKinds = warm.stream().map(NativeTimingTestReader.Observation::event).toList();
    assertThat(warmKinds)
        .containsAtLeast(
            Event.DEPENDENCY_DEMAND,
            Event.COMPUTE_ATTEMPT,
            Event.ACTION_BINDING,
            Event.ACTION_CACHE_HIT,
            Event.ACTION_RESULT_ACCEPTED_FOR_PUBLICATION,
            Event.ACTION_GRAPH_VALUE_COMMITTED);
    assertThat(warmKinds).doesNotContain(Event.ACTION_CACHE_MISS);
    assertThat(warmKinds).doesNotContain(Event.EXECUTION_OWNER_SELECTION);
    assertThat(warm.stream().map(NativeTimingTestReader.Observation::identity).distinct().toList())
        .containsExactly(decision.identity());
    assertCompletionEndpoints(warm);

    // A retained DONE action is not a new cache decision or a new compute attempt.
    Path donePath = traceTo("done.trace");
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    var doneKinds =
        targetEvents(donePath).stream().map(NativeTimingTestReader.Observation::event).toList();
    assertThat(doneKinds)
        .containsNoneOf(
            Event.COMPUTE_ATTEMPT,
            Event.ACTION_CACHE_HIT,
            Event.ACTION_CACHE_MISS,
            Event.RUNNER_DISPATCH,
            Event.ACTION_RESULT_ACCEPTED_FOR_PUBLICATION,
            Event.ACTION_GRAPH_VALUE_COMMITTED);
    try (var files = Files.list(traces.getRoot().toPath())) {
      assertThat(files.map(path -> path.getFileName().toString()).toList())
          .containsExactly("cold.trace", "warm.trace", "done.trace");
    }
  }

  @Test(timeout = 180000)
  public void disabledObserverCreatesNoEvidence() throws Exception {
    fileWriteFixture();
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    assertThat(runtimeWrapper.getLastCommandResult().getExitCode()).isEqualTo(ExitCode.SUCCESS);
    assertContents("native timing fixture", "//timing:out");
    try (var files = Files.list(traces.getRoot().toPath())) {
      assertThat(files.toList()).isEmpty();
    }
    getSkyframeExecutor().resetEvaluator();
    Path observed = traceTo("equivalent.trace");
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    assertThat(runtimeWrapper.getLastCommandResult().getExitCode()).isEqualTo(ExitCode.SUCCESS);
    assertContents("native timing fixture", "//timing:out");
    assertCompletionEndpoints(targetEvents(observed));
    addOptions("--experimental_skywalker_native_trace=");
    getSkyframeExecutor().resetEvaluator();
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    assertContents("native timing fixture", "//timing:out");
    try (var files = Files.list(traces.getRoot().toPath())) {
      assertThat(files.map(path -> path.getFileName().toString()).toList())
          .containsExactly("equivalent.trace");
    }
  }

  private static void assertCompletionEndpoints(List<NativeTimingTestReader.Observation> events) {
    var accepted =
        events.stream()
            .filter(event -> event.event() == Event.ACTION_RESULT_ACCEPTED_FOR_PUBLICATION)
            .toList();
    var committed =
        events.stream()
            .filter(event -> event.event() == Event.ACTION_GRAPH_VALUE_COMMITTED)
            .toList();
    assertThat(accepted).hasSize(1);
    assertThat(committed).hasSize(1);
    assertThat(committed.getFirst().identity()).isEqualTo(accepted.getFirst().identity());
    assertThat(committed.getFirst().nanos() - accepted.getFirst().nanos()).isAtLeast(0);
  }

  @Test(timeout = 180000)
  public void unsupportedNativeRunnerFailsEvidenceAndNextUnobservedCommandCanProceed()
      throws Exception {
    write("timing/BUILD", "genrule(name='out', outs=['out.txt'], cmd='echo native > $@')");
    addOptions("--spawn_strategy=standalone", "--noenforce_project_configs");
    Path destination = traceTo("unsupported.trace");
    // The action can succeed; afterCommand must still fail the command when evidence is invalid.
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    assertThat(runtimeWrapper.getLastCommandResult().getExitCode()).isNotEqualTo(ExitCode.SUCCESS);
    assertThat(Files.exists(destination)).isFalse();
    try (var files = Files.list(traces.getRoot().toPath())) {
      var partials = files.toList();
      assertThat(partials).hasSize(1);
      assertThat(partials.getFirst().getFileName().toString())
          .startsWith("unsupported.trace.partial.");
      assertThat(NativeTimingTestReader.read(Files.readAllBytes(partials.getFirst())).complete())
          .isFalse();
    }
    addOptions("--experimental_skywalker_native_trace=");
    assertThat(buildTarget("//timing:out").getSuccess()).isTrue();
    assertThat(runtimeWrapper.getLastCommandResult().getExitCode()).isEqualTo(ExitCode.SUCCESS);
  }

  @Test(timeout = 180000)
  public void existingEvidenceIsNeverOverwritten() throws Exception {
    fileWriteFixture();
    Path destination = traceTo("existing.trace");
    Files.writeString(destination, "original evidence");
    assertThrows(AbruptExitException.class, () -> buildTarget("//timing:out"));
    assertThat(Files.readString(destination)).isEqualTo("original evidence");
  }
}
