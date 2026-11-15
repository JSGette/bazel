// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.actions.ActionCompletionEvent;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTreeAction;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skywalker.RunfilesAdmissionProfile;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.common.options.OptionsParsingException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Native option admission and authority lifetime; this is not a whole-heap or wide-corpus proof.
 */
@RunWith(JUnit4.class)
public final class SkyWalkerRunfilesProfileIntegrationTest extends BuildIntegrationTestCase {
  private static final String TOOL = "//runfiles_profile:tool";
  private static final String COPY = "//runfiles_profile:copy";
  private static final long TINY_ROOT_BYTES = 201326592L;
  private static final long WIDE_ROOT_BYTES = 1073741824L;

  @Before
  public void enableActionPaging() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_page_action_values",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
  }

  private void writeFixture(int dataFiles) throws Exception {
    for (int i = 0; i < dataFiles; i++) {
      write("runfiles_profile/data%03d.txt".formatted(i), "profile-payload-" + i);
    }
    write(
        "runfiles_profile/defs.bzl",
        """
        def _tool(ctx):
            exe = ctx.actions.declare_file(ctx.label.name)
            script = "#!/bin/sh\\nset -eu\\ncat \\\"$0.runfiles/%s/%s\\\" > \\\"$1\\\"\\n" % (ctx.workspace_name, ctx.files.data[0].short_path)
            ctx.actions.write(exe, script, is_executable = True)
            return DefaultInfo(executable = exe, runfiles = ctx.runfiles(files = ctx.files.data))

        tool = rule(implementation = _tool, executable = True,
                    attrs = {"data": attr.label_list(allow_files = True)})

        def _consume(ctx):
            out = ctx.actions.declare_file(ctx.label.name + ".out")
            ctx.actions.run(executable = ctx.executable.tool,
                            tools = [ctx.attr.tool[DefaultInfo].files_to_run],
                            outputs = [out], arguments = [out.path], mnemonic = "ProfileConsumer")
            return DefaultInfo(files = depset([out]))

        consume = rule(implementation = _consume,
                       attrs = {"tool": attr.label(executable = True, cfg = "exec")})
        """);
    write(
        "runfiles_profile/BUILD",
        "load(':defs.bzl', 'tool', 'consume')",
        "tool(name='tool', data=glob(['data*.txt']))",
        "consume(name='copy', tool=':tool')");
  }

  private void rejectBeforePagerInitialization(String expectedMessage) throws Exception {
    // Invalid options must fail before target loading or opening the owned action store.
    write("runfiles_profile/BUILD", "fail('invalid profile must not load this package')");
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    var failure = assertThrows(OptionsParsingException.class, () -> buildTarget(COPY));
    assertThat(failure).hasMessageThat().contains(expectedMessage);
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    assertThat(getOutputBase().getRelative("skywalker/action-values.sqlite").exists()).isFalse();
  }

  private void assertOutput() throws Exception {
    assertOutput("profile-payload-0\n");
  }

  private void assertOutput(String expected) throws Exception {
    assertThat(
            FileSystemUtils.readContentAsLatin1(
                Iterables.getOnlyElement(getArtifacts(COPY)).getPath()))
        .isEqualTo(expected);
  }

  /** Observes a real native rich producer before command completion detaches its registration. */
  private SkyWalkerActionValuePager buildAndObserveRichProducer(
      RunfilesAdmissionProfile expectedProfile, int minimumFiles) throws Exception {
    return buildAndObserveRichProducer(expectedProfile, minimumFiles, "profile-payload-0\n");
  }

  private SkyWalkerActionValuePager buildAndObserveRichProducer(
      RunfilesAdmissionProfile expectedProfile, int minimumFiles, String expectedOutput)
      throws Exception {
    var producer = new AtomicReference<ActionLookupData>();
    var checked = new AtomicBoolean();
    var producerCompletions = new AtomicInteger();
    var failure = new AtomicReference<Throwable>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getAction() instanceof RunfilesTreeAction
                && TOOL.equals(String.valueOf(event.getActionLookupData().getLabel()))) {
              producer.set(event.getActionLookupData());
              producerCompletions.incrementAndGet();
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (!event.event().equals("target_completed")
                || !event.subject().equals(COPY)
                || checked.get()) {
              return;
            }
            try {
              var pager =
                  checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
              assertThat(pager.runfilesProfile()).isEqualTo(expectedProfile);
              var key = checkNotNull(producer.get());
              var handle = checkNotNull(pager.find(key));
              assertThat(
                      getSkyframeExecutor().referencesCompletedActionValueForTesting(key, handle))
                  .isTrue();
              handle.durableReady().get(30, TimeUnit.SECONDS);
              try (var lease = checkNotNull(handle.acquireResident())) {
                var value = (ActionExecutionValue) lease.value();
                assertThat(value.getRichArtifactData()).isInstanceOf(RunfilesArtifactValue.class);
                var rich = (RunfilesArtifactValue) value.getRichArtifactData();
                assertThat(rich.serializationData().files().size()).isAtLeast(minimumFiles);
              }
              var snapshot = checkNotNull(pager.runfilesSnapshot());
              assertThat(snapshot.pages()).isGreaterThan(0);
              assertThat(snapshot.budgetBytes()).isGreaterThan(0);
              assertThat(snapshot.budgetBytes()).isAtMost(expectedProfile.retainedBytes());
              assertThat(snapshot.closed()).isFalse();
              checked.set(true);
            } catch (Exception | AssertionError error) {
              failure.compareAndSet(null, error);
            }
          }
        });
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertContainsEvent("SkyWalker finite runfiles page coverage: [PageCoverage[");
    if (failure.get() != null) {
      throw new AssertionError("Native runfiles profile observer failed", failure.get());
    }
    assertThat(checked.get()).isTrue();
    assertThat(producerCompletions.get()).isEqualTo(1);
    var pager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(0);
    assertThat(pager.snapshot().failures()).isEqualTo(0);
    assertThat(pager.snapshot().publications()).isGreaterThan(0);
    assertOutput(expectedOutput);
    return pager;
  }

  private void retireAndAssertReleased(SkyWalkerActionValuePager pager) throws Exception {
    getSkyframeExecutor().closeSkyWalkerActionValuePaging();
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    var retired = checkNotNull(pager.runfilesSnapshot());
    assertThat(retired.closed()).isTrue();
    assertThat(retired.pages()).isEqualTo(0);
    assertThat(retired.livePartitions()).isEqualTo(0);
    assertThat(retired.attempts()).isEqualTo(0);
    assertThat(retired.budgetBytes()).isEqualTo(0);
  }

  @Test(timeout = 120000)
  public void defaultTinyProfileDoesNotEnableRichPaging() throws Exception {
    writeFixture(1);
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    var pager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    assertThat(pager.hasRunfilesAuthority()).isFalse();
    assertThat(pager.runfilesProfile()).isNull();
    assertThat(pager.runfilesSnapshot()).isNull();
    assertOutput();
  }

  @Test(timeout = 120000)
  public void unknownProfileFailsBeforeOpeningStoreOrLoadingTarget() throws Exception {
    addOptions("--experimental_skywalker_runfiles_profile=wide-census-v01");
    rejectBeforePagerInitialization("Unknown runfiles admission profile: wide-census-v01");
  }

  @Test(timeout = 120000)
  public void nondefaultProfileRequiresExplicitRichPaging() throws Exception {
    addOptions("--experimental_skywalker_runfiles_profile=wide-census-v1");
    rejectBeforePagerInitialization(
        "A nondefault runfiles admission profile requires"
            + " --experimental_skywalker_page_runfiles_values");
  }

  @Test(timeout = 120000)
  public void wideProfileRejectsRootOneByteBelowItsAdmissionBeforeOpeningStore() throws Exception {
    addOptions(
        "--experimental_skywalker_page_runfiles_values",
        "--experimental_skywalker_runfiles_profile=wide-census-v1",
        "--experimental_skywalker_paging_budget_bytes=" + (WIDE_ROOT_BYTES - 1));
    rejectBeforePagerInitialization(
        "at least 1073741824 explicitly configured accounted working-set bytes");
  }

  @Test(timeout = 120000)
  public void enabledDefaultTinyProfilePreservesItsOriginalRootAdmission() throws Exception {
    writeFixture(1);
    addOptions(
        "--experimental_skywalker_page_runfiles_values",
        "--experimental_skywalker_paging_budget_bytes=" + TINY_ROOT_BYTES);
    var pager = buildAndObserveRichProducer(RunfilesAdmissionProfile.TINY_V1, 1);
    retireAndAssertReleased(pager);
  }

  @Test(timeout = 120000)
  public void explicitWideProfilePublishesNativeShapeBeyondTinyAndRetiresAuthority()
      throws Exception {
    // This crosses the native eligibility gate's tiny 16-file bound. The separate adapter tests
    // cover the census maximum and actual physical cold reconstruction with shared aliases.
    writeFixture(33);
    addOptions(
        "--experimental_skywalker_page_runfiles_values",
        "--experimental_skywalker_runfiles_profile=wide-census-v1",
        "--experimental_skywalker_paging_budget_bytes=" + WIDE_ROOT_BYTES);
    var pager = buildAndObserveRichProducer(RunfilesAdmissionProfile.WIDE_CENSUS_V1, 33);
    retireAndAssertReleased(pager);
  }

  @Test(timeout = 240000)
  public void disabledDefaultPreservesWideAuthorityUntilExplicitRetirementAllowsNewProfile()
      throws Exception {
    writeFixture(1);
    addOptions(
        "--experimental_skywalker_page_runfiles_values",
        "--experimental_skywalker_runfiles_profile=wide-census-v1",
        "--experimental_skywalker_paging_budget_bytes=" + WIDE_ROOT_BYTES);
    var wide = buildAndObserveRichProducer(RunfilesAdmissionProfile.WIDE_CENSUS_V1, 1);

    // A real subsequent command has no profile option. Keep its root unchanged so this test
    // isolates the profile lifetime fence from the independently enforced budget-change fence.
    // Restore the harness defaults too, including its workspace-local bazel_tools override.
    // This resets options only; the same evaluator and wide authority must remain owned.
    setupOptions();
    enableActionPaging();
    addOptions("--experimental_skywalker_paging_budget_bytes=" + WIDE_ROOT_BYTES);
    assertThat(
            runtimeWrapper.getOptions().stream()
                .noneMatch(
                    option -> option.startsWith("--experimental_skywalker_runfiles_profile")))
        .isTrue();
    assertThat(buildTarget(COPY).getSuccess()).isTrue();
    assertThat(runtimeWrapper.getOptions(BuildRequestOptions.class).getSkyWalkerRunfilesProfile())
        .isEqualTo("tiny-v1");
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting())
        .isSameInstanceAs(wide);
    assertThat(wide.runfilesProfile()).isEqualTo(RunfilesAdmissionProfile.WIDE_CENSUS_V1);
    assertThat(checkNotNull(wide.runfilesSnapshot()).closed()).isFalse();
    assertOutput();

    addOptions("--experimental_skywalker_page_runfiles_values");
    var rejection = assertThrows(BuildFailedException.class, () -> buildTarget(COPY));
    assertThat(rejection)
        .hasMessageThat()
        .contains("Cannot change runfiles admission profile while its authority is live");
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting())
        .isSameInstanceAs(wide);
    assertThat(wide.runfilesProfile()).isEqualTo(RunfilesAdmissionProfile.WIDE_CENSUS_V1);
    assertThat(checkNotNull(wide.runfilesSnapshot()).closed()).isFalse();

    retireAndAssertReleased(wide);
    // Force fresh producer work after graph retirement, rather than depending on a cached action
    // emitting an execution completion event.
    write("runfiles_profile/data000.txt", "profile-after-retirement");
    var tiny =
        buildAndObserveRichProducer(
            RunfilesAdmissionProfile.TINY_V1, 1, "profile-after-retirement\n");
    assertThat(tiny).isNotSameInstanceAs(wide);
    assertThat(tiny.runtimeEpoch()).isNotEqualTo(wide.runtimeEpoch());
    retireAndAssertReleased(tiny);
  }
}
