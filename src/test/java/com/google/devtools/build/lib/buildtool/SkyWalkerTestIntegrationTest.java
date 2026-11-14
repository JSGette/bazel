// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;

import com.google.common.collect.ImmutableList;
import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.analysis.test.TestResult;
import com.google.devtools.build.lib.analysis.util.AnalysisMock;
import com.google.devtools.build.lib.buildeventservice.BazelBuildEventServiceModule;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEvent;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.TestStatus;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.runtime.BlazeCommandDispatcher;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.runtime.commands.BuildCommand;
import com.google.devtools.build.lib.runtime.commands.TestCommand;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.util.io.RecordingOutErr;
import java.io.File;
import java.io.FileInputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Actual TestCommand dispatch, native test actions, runfiles, cache and BEP aggregation. */
@RunWith(JUnit4.class)
public final class SkyWalkerTestIntegrationTest extends BuildIntegrationTestCase {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  private record TestObservation(String label, boolean cached) {}

  private record Invocation(int exitCode, ImmutableList<BuildEvent> events) {
    ImmutableList<BuildEvent> results() {
      return events.stream()
          .filter(BuildEvent::hasTestResult)
          .collect(ImmutableList.toImmutableList());
    }

    ImmutableList<BuildEvent> summaries() {
      return events.stream()
          .filter(BuildEvent::hasTestSummary)
          .collect(ImmutableList.toImmutableList());
    }
  }

  private final List<TestObservation> observations = new CopyOnWriteArrayList<>();
  private final List<Object> commandSubscribers = new CopyOnWriteArrayList<>();
  private final RecordingOutErr commandOutput = new RecordingOutErr();
  private ImmutableList<String> fixtureOptions;
  private BlazeCommandDispatcher dispatcher;

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder()
        .addBlazeModule(new BazelBuildEventServiceModule())
        .addBlazeModule(
            new BlazeModule() {
              @Override
              public void beforeCommand(CommandEnvironment env) {
                // The actual dispatcher creates its own environment. The wrapper's subscriber
                // helper only hooks executeBuild(), which this suite deliberately does not use.
                for (Object subscriber : commandSubscribers) {
                  env.getEventBus().register(subscriber);
                }
              }
            });
  }

  @Override
  protected void setupOptions() throws Exception {
    super.setupOptions();
    getRuntime().overrideCommands(ImmutableList.of(new BuildCommand(), new TestCommand()));
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--experimental_skywalker_trace",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--test_strategy=standalone");
    // The wrapper's beforeCommand adapter resets its mutable options when a real dispatcher
    // creates an environment. Each actual command must receive the same complete fixture options.
    fixtureOptions = runtimeWrapper.getOptions();
    commandSubscribers.add(
        new Object() {
          @Subscribe
          public void result(TestResult result) {
            observations.add(new TestObservation(result.getLabel(), result.isCached()));
          }
        });
    dispatcher = new BlazeCommandDispatcher(getRuntime());
  }

  @Before
  public void stageTestTools() throws Exception {
    AnalysisMock.get().setupMockToolsRepository(mockToolsConfig);
    // The analysis mock's minimal test setup discards argv, and its XML generator just copies
    // plain text. Exercise the real test protocol with the actual checked-in runtime scripts.
    mockToolsConfig.copyTool("tools/test/test-setup.sh", "embedded_tools/tools/test/test-setup.sh");
    mockToolsConfig.getPath("embedded_tools/tools/test/test-setup.sh").setExecutable(true);
    mockToolsConfig.copyTool(
        "tools/test/generate-xml.sh", "embedded_tools/tools/test/test-xml-generator.sh");
    mockToolsConfig.getPath("embedded_tools/tools/test/test-xml-generator.sh").setExecutable(true);
  }

  private void writeTest(String pkg, String name, String script, String attributes)
      throws Exception {
    write(pkg + "/" + name + ".sh", "#!/bin/bash\nset -eu\n" + script).setExecutable(true);
    write(
        pkg + "/BUILD",
        "load('//test_defs:foo_test.bzl', 'foo_test')",
        "foo_test(name='" + name + "', srcs=['" + name + ".sh'], " + attributes + ")");
  }

  private Invocation invoke(String command, List<String> targets, String... extraOptions)
      throws Exception {
    File bep = temporary.newFile();
    var args = ImmutableList.<String>builder();
    args.add(command);
    for (String option : fixtureOptions) {
      // Keep fixture repositories independent of native process cwd changes between commands.
      args.add(
          option.startsWith("--override_repository=bazel_tools=")
              ? "--override_repository=bazel_tools=" + getWorkspace().getRelative("embedded_tools")
              : option);
    }
    args.addAll(List.of(extraOptions));
    args.add(
        "--nokeep_going",
        "--default_visibility=public",
        "--test_output=all",
        "--client_cwd=" + getWorkspace(),
        "--client_env=PATH=/bin:/usr/bin:/usr/sbin:/sbin",
        "--build_event_binary_file=" + bep.getAbsolutePath(),
        "--bes_upload_mode=WAIT_FOR_UPLOAD_COMPLETE",
        "--");
    args.addAll(targets);
    System.out.println("SKYWALKER_TEST_INVOCATION " + args.build());
    var result =
        dispatcher.exec(args.build(), /* clientDescription= */ "skywalker-test", commandOutput);
    // exec() already completes the native command lifecycle and flushes the requested BEP. Do
    // not interleave the wrapper's synthetic initCommand (and its separate option context) with
    // consecutive real dispatcher invocations.
    var events = ImmutableList.<BuildEvent>builder();
    try (var input = new FileInputStream(bep)) {
      BuildEvent event;
      while ((event = BuildEvent.parseDelimitedFrom(input)) != null) {
        events.add(event);
      }
    }
    return new Invocation(result.getExitCode().getNumericExitCode(), events.build());
  }

  @Test
  public void realTestAndRunfilesCompleteBeforeLaterPackageDiscovery() throws Exception {
    write("early/data.txt", "runfiles-payload");
    writeTest(
        "early",
        "first",
        "test \"$(cat \"$TEST_SRCDIR/$TEST_WORKSPACE/early/data.txt\")\" = runfiles-payload\n"
            + "test \"$1\" = execution-argument\n"
            + "test \"$TESTBRIDGE_TEST_ONLY\" = execution-filter\n"
            + "echo SKYWALKER_RUNFILES_OK\n",
        "data=['data.txt']");
    writeTest("late", "last", "echo SKYWALKER_LATE_OK\n", "");
    CountDownLatch firstTestCompleted = new CountDownLatch(1);
    List<Boolean> causal = new CopyOnWriteArrayList<>();
    commandSubscribers.add(
        new Object() {
          @Subscribe
          public void result(TestResult result) {
            if (result.getLabel().equals("//early:first") && !result.isCached()) {
              firstTestCompleted.countDown();
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) throws InterruptedException {
            if (event.event().equals("before_directory") && event.subject().equals("late")) {
              causal.add(firstTestCompleted.await(10, TimeUnit.SECONDS));
            }
          }
        });

    Invocation result =
        invoke(
            "test",
            List.of("//early:first", "//late:last"),
            "--nocache_test_results",
            "--build_tests_only",
            "--test_arg=execution-argument",
            "--test_filter=execution-filter");

    assertWithMessage(commandOutput.outAsLatin1() + commandOutput.errAsLatin1())
        .that(result.exitCode())
        .isEqualTo(0);
    assertThat(causal).containsExactly(true);
    assertThat(observations)
        .containsExactly(
            new TestObservation("//early:first", false), new TestObservation("//late:last", false));
    assertThat(result.results()).hasSize(2);
    assertThat(result.summaries()).hasSize(2);
    for (BuildEvent event : result.results()) {
      assertThat(event.getTestResult().getStatus()).isEqualTo(TestStatus.PASSED);
      assertThat(event.getTestResult().getCachedLocally()).isFalse();
    }
    for (BuildEvent event : result.summaries()) {
      assertThat(event.getTestSummary().getOverallStatus()).isEqualTo(TestStatus.PASSED);
      assertThat(event.getTestSummary().getTotalRunCount()).isEqualTo(1);
    }
    assertThat(commandOutput.outAsLatin1() + commandOutput.errAsLatin1())
        .contains("SKYWALKER_RUNFILES_OK");
  }

  @Test
  public void failedNativeTestReportsTestFailureAndIsNotSilentlySuccessful() throws Exception {
    writeTest("fail", "bad", "echo SKYWALKER_TEST_FAILED\nexit 9\n", "");
    Invocation result = invoke("test", List.of("//fail:bad"));
    assertThat(result.exitCode()).isEqualTo(3);
    assertThat(result.results()).hasSize(1);
    assertThat(result.results().getFirst().getTestResult().getStatus())
        .isEqualTo(TestStatus.FAILED);
    assertThat(result.summaries()).hasSize(1);
    assertThat(result.summaries().getFirst().getTestSummary().getOverallStatus())
        .isEqualTo(TestStatus.FAILED);
  }

  @Test
  public void secondCommandReplaysNativeCachedTestResult() throws Exception {
    writeTest("cache", "ok", "echo SKYWALKER_CACHE_OK\n", "");
    Invocation first = invoke("test", List.of("//cache:ok"));
    Invocation second = invoke("test", List.of("//cache:ok"));
    assertThat(first.exitCode()).isEqualTo(0);
    assertThat(second.exitCode()).isEqualTo(0);
    assertThat(observations)
        .containsExactly(
            new TestObservation("//cache:ok", false), new TestObservation("//cache:ok", true))
        .inOrder();
    assertThat(second.results()).hasSize(1);
    assertThat(second.results().getFirst().getTestResult().getCachedLocally()).isTrue();
    assertThat(second.summaries().getFirst().getTestSummary().getOverallStatus())
        .isEqualTo(TestStatus.PASSED);
  }

  @Test
  public void disabledTestCacheExecutesAgain() throws Exception {
    writeTest("cache", "ok", "echo SKYWALKER_UNCACHED_OK\n", "");
    assertThat(invoke("test", List.of("//cache:ok"), "--nocache_test_results").exitCode())
        .isEqualTo(0);
    assertThat(invoke("test", List.of("//cache:ok"), "--nocache_test_results").exitCode())
        .isEqualTo(0);
    assertThat(observations)
        .containsExactly(
            new TestObservation("//cache:ok", false), new TestObservation("//cache:ok", false));
  }

  @Test
  public void buildOfTestTargetDoesNotRunTest() throws Exception {
    writeTest("build_only", "bad", "exit 9\n", "");
    Invocation result = invoke("build", List.of("//build_only:bad"));
    assertThat(result.exitCode()).isEqualTo(0);
    assertThat(observations).isEmpty();
    assertThat(result.results()).isEmpty();
  }

  @Test
  public void buildThenTestReclassifiesExistingNativeBuildDriver() throws Exception {
    writeTest("build_then_test", "ok", "echo SKYWALKER_BUILD_THEN_TEST_OK\n", "");
    assertThat(invoke("build", List.of("//build_then_test:ok")).exitCode()).isEqualTo(0);
    assertThat(observations).isEmpty();
    Invocation test = invoke("test", List.of("//build_then_test:ok"));
    assertThat(test.exitCode()).isEqualTo(0);
    assertThat(observations).containsExactly(new TestObservation("//build_then_test:ok", false));
    assertThat(test.results()).hasSize(1);
    assertThat(test.results().getFirst().getTestResult().getStatus()).isEqualTo(TestStatus.PASSED);
  }

  @Test
  public void recursiveTestSelectionIsExplicitlyRejected() throws Exception {
    writeTest("pick", "ok", "true\n", "");
    Invocation result = invoke("test", List.of("//pick/..."));
    assertThat(result.exitCode()).isEqualTo(2);
    assertThat(observations).isEmpty();
    assertThat(commandOutput.errAsLatin1()).contains("positive explicit test labels only");
  }

  @Test
  public void selectionFiltersAndExclusiveStrategyAreRejectedBeforeTestsRun() throws Exception {
    writeTest("pick", "ok", "true\n", "");
    for (String option :
        List.of(
            "--test_tag_filters=some_tag",
            "--test_size_filters=small",
            "--test_timeout_filters=short",
            "--test_lang_filters=foo",
            "--test_strategy=exclusive")) {
      assertThat(invoke("test", List.of("//pick:ok"), option).exitCode()).isEqualTo(2);
    }
    assertThat(observations).isEmpty();
  }

  @Test
  public void exclusiveTagsSuitesAndNonTestRulesAreRejected() throws Exception {
    writeTest("exclusive", "test", "true\n", "tags=['exclusive']");
    writeTest("conditional", "test", "true\n", "tags=['exclusive-if-local']");
    write("suite/BUILD", "test_suite(name='collection', tests=['//exclusive:test'])");
    write("plain/BUILD", "filegroup(name='files', srcs=[])");
    for (String label :
        List.of("//exclusive:test", "//conditional:test", "//suite:collection", "//plain:files")) {
      commandOutput.reset();
      assertThat(invoke("test", List.of(label)).exitCode()).isEqualTo(1);
      assertThat(commandOutput.errAsLatin1()).contains("SkyWalker");
      assertThat(commandOutput.errAsLatin1()).contains(label);
    }
    assertThat(observations).isEmpty();
  }
}
