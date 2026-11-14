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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.Iterables;
import com.google.common.eventbus.AllowConcurrentEvents;
import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.actions.ActionCompletionEvent;
import com.google.devtools.build.lib.actions.ActionStartedEvent;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.analysis.ViewCreationFailedException;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.TargetParsingException;
import com.google.devtools.build.lib.pkgcache.LoadingPhaseCompleteEvent;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.util.DetailedExitCode;
import com.google.devtools.build.lib.util.io.RecordingOutErr;
import com.google.devtools.common.options.OptionsParsingException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exercises actual package loading, analysis, and action execution through one evaluation. */
@RunWith(JUnit4.class)
public final class SkyWalkerBuildIntegrationTest extends BuildIntegrationTestCase {
  private final List<ProgressEvent> progress = new CopyOnWriteArrayList<>();

  @Before
  public void enableSkyWalker() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs");
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void progress(ProgressEvent event) {
            progress.add(event);
          }
        });
  }

  @Test
  public void recursiveDiscoveryCannotPassLatchBeforeFirstRealAction() throws Exception {
    write("pipeline/a/BUILD", "genrule(name='first', outs=['first.out'], cmd='echo first > $@')");
    write("pipeline/z/BUILD", "genrule(name='last', outs=['last.out'], cmd='echo last > $@')");
    CountDownLatch firstActionCompleted = new CountDownLatch(1);
    List<Boolean> observations = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void action(ActionCompletionEvent event) {
            if (event.getAction().getOwner() != null
                && event.getAction().getOwner().getLabel() != null
                && event.getAction().getOwner().getLabel().toString().equals("//pipeline/a:first")
                && event.getOutputMetadataStore() != null) {
              firstActionCompleted.countDown();
            }
          }

          @Subscribe
          public void discovery(ProgressEvent event) throws InterruptedException {
            if (event.event().equals("before_directory") && event.subject().equals("pipeline/z")) {
              // The timeout makes a discovery-before-execution regression fail rather than hang.
              observations.add(firstActionCompleted.await(10, TimeUnit.SECONDS));
            }
          }
        });

    buildTarget("//pipeline/...");

    assertThat(observations).containsExactly(true);
    assertThat(Iterables.getOnlyElement(getArtifacts("//pipeline/a:first")).getPath().isFile())
        .isTrue();
    assertThat(Iterables.getOnlyElement(getArtifacts("//pipeline/z:last")).getPath().isFile())
        .isTrue();
    long firstCompleted =
        progress.stream()
            .filter(
                e ->
                    e.event().equals("target_completed")
                        && e.subject().equals("//pipeline/a:first"))
            .findFirst()
            .orElseThrow()
            .sequence();
    long lastDirectory =
        progress.stream()
            .filter(e -> e.event().equals("before_directory") && e.subject().equals("pipeline/z"))
            .findFirst()
            .orElseThrow()
            .sequence();
    assertThat(firstCompleted).isLessThan(lastDirectory);
  }

  @Test
  public void completedSlotIsRefilledWhileEarlierActionIsBlocked() throws Exception {
    addOptions("--experimental_skywalker_target_window=2", "--jobs=3");
    write("window/a/BUILD", "genrule(name='slow', outs=['slow.out'], cmd='echo slow > $@')");
    write("window/b/BUILD", "genrule(name='fast', outs=['fast.out'], cmd='echo fast > $@')");
    write("window/c/BUILD", "genrule(name='third', outs=['third.out'], cmd='echo third > $@')");
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch thirdStarted = new CountDownLatch(1);
    List<Boolean> observations = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          @AllowConcurrentEvents
          public void action(ActionStartedEvent event) throws InterruptedException {
            if (event.getAction().getOwner() == null
                || event.getAction().getOwner().getLabel() == null) {
              return;
            }
            String label = event.getAction().getOwner().getLabel().toString();
            if (label.equals("//window/a:slow")) {
              firstStarted.countDown();
              observations.add(thirdStarted.await(15, TimeUnit.SECONDS));
            } else if (label.equals("//window/b:fast")) {
              firstStarted.await(15, TimeUnit.SECONDS);
            } else if (label.equals("//window/c:third")) {
              thirdStarted.countDown();
            }
          }
        });

    buildTarget("//window/...");

    assertThat(observations).containsExactly(true);
    assertThat(Iterables.getOnlyElement(getArtifacts("//window/a:slow")).getPath().isFile())
        .isTrue();
    assertThat(Iterables.getOnlyElement(getArtifacts("//window/b:fast")).getPath().isFile())
        .isTrue();
    assertThat(Iterables.getOnlyElement(getArtifacts("//window/c:third")).getPath().isFile())
        .isTrue();
    int active = 0;
    for (ProgressEvent event : progress) {
      if (event.event().equals("target_admitted")) {
        active++;
      } else if (event.event().equals("target_completed")) {
        active--;
      }
      assertThat(active).isAtLeast(0);
      assertThat(active).isAtMost(2);
    }
    assertThat(active).isEqualTo(0);
    long thirdAdmitted =
        progress.stream()
            .filter(
                e -> e.event().equals("target_admitted") && e.subject().equals("//window/c:third"))
            .findFirst()
            .orElseThrow()
            .sequence();
    long firstCompleted =
        progress.stream()
            .filter(
                e -> e.event().equals("target_completed") && e.subject().equals("//window/a:slow"))
            .findFirst()
            .orElseThrow()
            .sequence();
    assertThat(thirdAdmitted).isLessThan(firstCompleted);
  }

  @Test
  public void explicitTargetDoesNotDiscoverUnrelatedPackage() throws Exception {
    write("a/BUILD", "genrule(name='first', outs=['first.out'], cmd='echo first > $@')");
    write("z/BUILD", "fail('unrelated package must not be evaluated')");

    buildTarget("//a:first");

    assertThat(
            progress.stream()
                .filter(e -> e.event().equals("before_directory"))
                .map(ProgressEvent::subject)
                .toList())
        .containsExactly("a");
    assertThat(progress.stream().filter(e -> e.event().equals("directory_listed")).toList())
        .isEmpty();
    assertThat(Iterables.getOnlyElement(getArtifacts("//a:first")).getPath().isFile()).isTrue();
  }

  @Test
  public void recursiveExclusionLoadsPackageButDoesNotExecuteExcludedAction() throws Exception {
    write("excluded/a/BUILD", "genrule(name='first', outs=['first.out'], cmd='echo first > $@')");
    write("excluded/z/BUILD", "genrule(name='bad', outs=['bad.out'], cmd='exit 42')");

    buildTarget("//excluded/...", "-//excluded/z/...");

    assertThat(
            progress.stream()
                .filter(e -> e.event().equals("target_admitted"))
                .map(ProgressEvent::subject)
                .toList())
        .containsExactly("//excluded/a:first");
    assertThat(Iterables.getOnlyElement(getArtifacts("//excluded/a:first")).getPath().isFile())
        .isTrue();
  }

  @Test
  public void overlappingPatternsAdmitTargetOnce() throws Exception {
    write("a/BUILD", "genrule(name='first', outs=['first.out'], cmd='echo first > $@')");

    buildTarget("//a:first", "//a/...", "//a:first");

    assertThat(
            progress.stream()
                .filter(e -> e.event().equals("target_admitted"))
                .map(ProgressEvent::subject)
                .toList())
        .containsExactly("//a:first");
  }

  @Test
  public void reIncludedSubtreeDoesNotExecuteExcludedAncestorAction() throws Exception {
    write("reincluded/a/BUILD", "genrule(name='bad', outs=['bad.out'], cmd='exit 42')");
    write(
        "reincluded/a/inside/BUILD",
        "genrule(name='good', outs=['good.out'], cmd='echo good > $@')");

    buildTarget("//reincluded/...", "-//reincluded/a/...", "//reincluded/a/inside/...");

    assertThat(
            Iterables.getOnlyElement(getArtifacts("//reincluded/a/inside:good")).getPath().isFile())
        .isTrue();
    assertThat(
            progress.stream()
                .filter(e -> e.event().equals("target_admitted"))
                .map(ProgressEvent::subject)
                .toList())
        .containsExactly("//reincluded/a/inside:good");
  }

  @Test
  public void explicitnessSurvivesExclusionAndReinclusionAsInOrdinaryBuild() throws Exception {
    write(
        "a/BUILD",
        """
        constraint_setting(name = "setting")
        constraint_value(name = "incompatible", constraint_setting = ":setting")
        genrule(name = "bad", outs = ["bad.out"], cmd = "exit 42",
                target_compatible_with = [":incompatible"])
        """);

    addOptions("--noexperimental_skywalker");
    ViewCreationFailedException ordinary =
        assertThrows(
            ViewCreationFailedException.class, () -> buildTarget("//a:bad", "-//a/...", "//a/..."));
    addOptions("--experimental_skywalker");
    BuildFailedException streaming =
        assertThrows(
            BuildFailedException.class, () -> buildTarget("//a:bad", "-//a/...", "//a/..."));
    assertThat(streaming.getDetailedExitCode().getExitCode())
        .isEqualTo(DetailedExitCode.of(ordinary.getFailureDetail()).getExitCode());
  }

  @Test
  public void completeDiscoveryEventsArriveBeforeBlockedActionFinishes() throws Exception {
    addOptions("--experimental_skywalker_target_window=2");
    write("events/BUILD", "genrule(name='one', outs=['one.out'], cmd='echo one > $@')");
    CountDownLatch parsingComplete = new CountDownLatch(1);
    List<TargetParsingCompleteEvent> parsing = new CopyOnWriteArrayList<>();
    List<LoadingPhaseCompleteEvent> loading = new CopyOnWriteArrayList<>();
    List<Boolean> observations = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void parsed(TargetParsingCompleteEvent event) {
            parsing.add(event);
            parsingComplete.countDown();
          }

          @Subscribe
          public void loaded(LoadingPhaseCompleteEvent event) {
            loading.add(event);
          }

          @Subscribe
          public void action(ActionStartedEvent event) throws InterruptedException {
            if (event.getAction().getOwner() != null
                && event.getAction().getOwner().getLabel() != null
                && event.getAction().getOwner().getLabel().toString().equals("//events:one")) {
              observations.add(parsingComplete.await(10, TimeUnit.SECONDS));
            }
          }
        });

    buildTarget("//events:one");

    assertThat(observations).containsExactly(true);
    assertThat(parsing).hasSize(1);
    assertThat(loading).hasSize(1);
    assertThat(Iterables.transform(parsing.getFirst().getLabels(), Object::toString))
        .containsExactly("//events:one");
    assertThat(loading.getFirst().getLabels())
        .containsExactlyElementsIn(parsing.getFirst().getLabels());
  }

  @Test
  public void discoveryEventContentsMatchOrdinaryOrderedPatternExpansion() throws Exception {
    write(
        "events/a/BUILD",
        """
        filegroup(name='one')
        filegroup(name='manual', tags=['manual'])
        """);
    write("events/b/BUILD", "filegroup(name='two')");
    write("events/c/BUILD", "filegroup(name='three')");
    List<TargetParsingCompleteEvent> parsing = new CopyOnWriteArrayList<>();
    List<LoadingPhaseCompleteEvent> loading = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void parsed(TargetParsingCompleteEvent event) {
            parsing.add(event);
          }

          @Subscribe
          public void loaded(LoadingPhaseCompleteEvent event) {
            loading.add(event);
          }
        });
    String[] patterns = {
      "//events/...",
      "-//events/b/...",
      "-//events/c/...",
      "//events/c/...",
      "//events/a:manual",
      "//events/a/..."
    };
    addOptions("--noexperimental_skywalker");
    buildTarget(patterns);
    addOptions("--experimental_skywalker");
    buildTarget(patterns);

    assertThat(parsing).hasSize(2);
    assertThat(loading).hasSize(2);
    assertThat(parsing.get(1).getLabels()).containsExactlyElementsIn(parsing.get(0).getLabels());
    assertThat(parsing.get(1).getFilteredLabels())
        .containsExactlyElementsIn(parsing.get(0).getFilteredLabels());
    assertThat(parsing.get(1).getOriginalPatternsToLabels())
        .isEqualTo(parsing.get(0).getOriginalPatternsToLabels());
    assertThat(loading.get(1).getLabels()).isEqualTo(loading.get(0).getLabels());
    assertThat(loading.get(1).getFilteredLabels()).isEqualTo(loading.get(0).getFilteredLabels());
    assertThat(loading.get(1).getMainRepositoryMapping())
        .isEqualTo(loading.get(0).getMainRepositoryMapping());
  }

  @Test
  public void actionOutsideDefaultOutputsIsNotExecuted() throws Exception {
    write(
        "a/rule.bzl",
        """
        def _impl(ctx):
            good = ctx.actions.declare_file("good.txt")
            unused = ctx.actions.declare_file("unused.txt")
            ctx.actions.write(good, "good")
            ctx.actions.run_shell(outputs = [unused], command = "exit 42")
            return [DefaultInfo(files = depset([good]))]
        r = rule(implementation = _impl)
        """);
    write("a/BUILD", "load(':rule.bzl', 'r')", "r(name='first')");

    buildTarget("//a:first");

    assertThat(Iterables.getOnlyElement(getArtifacts("//a:first")).getPath().isFile()).isTrue();
  }

  @Test
  public void demandedActionFailureThenHealthyOrdinaryBuild() throws Exception {
    write("a/BUILD", "genrule(name='bad', outs=['bad.out'], cmd='exit 42')");
    write("b/BUILD", "genrule(name='good', outs=['good.out'], cmd='echo good > $@')");

    assertThrows(BuildFailedException.class, () -> buildTarget("//a:bad"));
    addOptions("--noexperimental_skywalker");
    buildTarget("//b:good");

    assertThat(Iterables.getOnlyElement(getArtifacts("//b:good")).getPath().isFile()).isTrue();
  }

  @Test
  public void demandedBuildFailureThenHealthyStreamingBuild() throws Exception {
    write("a/BUILD", "fail('demanded package fails')");
    write("b/BUILD", "genrule(name='good', outs=['good.out'], cmd='echo good > $@')");

    assertThrows(BuildFailedException.class, () -> buildTarget("//a:bad"));
    buildTarget("//b:good");

    assertThat(Iterables.getOnlyElement(getArtifacts("//b:good")).getPath().isFile()).isTrue();
  }

  @Test
  public void missingRecursivePackagesMatchOrdinaryFailureCode() throws Exception {
    write("empty_directory/README", "not a package");
    for (String pattern : List.of("//does_not_exist/...", "//empty_directory/...")) {
      addOptions("--noexperimental_skywalker");
      TargetParsingException ordinary =
          assertThrows(TargetParsingException.class, () -> buildTarget(pattern));
      addOptions("--experimental_skywalker");
      BuildFailedException streaming =
          assertThrows(BuildFailedException.class, () -> buildTarget(pattern));
      assertThat(streaming.getDetailedExitCode()).isEqualTo(ordinary.getDetailedExitCode());
    }
  }

  @Test
  public void emptyManualAndIgnoredPackagesMatchOrdinarySuccess() throws Exception {
    write("empty_package/BUILD", "");
    write("manual_package/BUILD", "filegroup(name='manual', tags=['manual'])");
    write("ignored_package/BUILD", "fail('ignored BUILD must not load')");
    write(".bazelignore", "ignored_package");
    for (String pattern :
        List.of("//empty_package/...", "//manual_package/...", "//ignored_package/...")) {
      addOptions("--noexperimental_skywalker");
      assertThat(buildTarget(pattern).getSuccess()).isTrue();
      addOptions("--experimental_skywalker");
      assertThat(buildTarget(pattern).getSuccess()).isTrue();
    }
  }

  @Test
  public void ignoredExplicitTargetFailsEvenWithMatchingRecursiveExclusion() throws Exception {
    write("ignored/BUILD", "filegroup(name='explicit')");
    write(".bazelignore", "ignored");
    addOptions("--noexperimental_skywalker");
    TargetParsingException ordinary =
        assertThrows(
            TargetParsingException.class,
            () -> buildTarget("//ignored:explicit", "-//ignored/..."));
    addOptions("--experimental_skywalker");
    BuildFailedException streaming =
        assertThrows(
            BuildFailedException.class, () -> buildTarget("//ignored:explicit", "-//ignored/..."));

    assertThat(streaming.getDetailedExitCode().getExitCode())
        .isEqualTo(ordinary.getDetailedExitCode().getExitCode());
  }

  @Test
  public void buildManualTestsSelectsManualGenruleAsInOrdinaryBuild() throws Exception {
    write(
        "manual/BUILD",
        """
        genrule(name='required', tags=['manual'], outs=['required.out'], cmd='exit 42')
        """);
    addOptions("--noexperimental_skywalker");
    assertThat(buildTarget("//manual/...").getSuccess()).isTrue();
    addOptions("--build_manual_tests");
    BuildFailedException ordinary =
        assertThrows(BuildFailedException.class, () -> buildTarget("//manual/..."));
    addOptions("--experimental_skywalker");
    BuildFailedException streaming =
        assertThrows(BuildFailedException.class, () -> buildTarget("//manual/..."));

    assertThat(streaming.getDetailedExitCode().getExitCode())
        .isEqualTo(ordinary.getDetailedExitCode().getExitCode());
    assertThat(
            progress.stream()
                .filter(e -> e.event().equals("target_admitted"))
                .map(ProgressEvent::subject)
                .toList())
        .containsExactly("//manual:required");
  }

  @Test
  public void ignoredExplicitPackageDoesNotSatisfyEmptyRecursivePattern() throws Exception {
    write("ignored_root/ignored/BUILD", "filegroup(name='explicit')");
    write(".bazelignore", "ignored_root/ignored");
    addOptions("--noexperimental_skywalker");
    TargetParsingException ordinary =
        assertThrows(
            TargetParsingException.class,
            () -> buildTarget("//ignored_root/...", "//ignored_root/ignored:explicit"));
    addOptions("--experimental_skywalker");
    BuildFailedException streaming =
        assertThrows(
            BuildFailedException.class,
            () -> buildTarget("//ignored_root/...", "//ignored_root/ignored:explicit"));

    assertThat(streaming.getDetailedExitCode()).isEqualTo(ordinary.getDetailedExitCode());
  }

  @Test
  public void fullyExcludedMissingPatternMatchesOrdinaryFailure() throws Exception {
    addOptions("--noexperimental_skywalker");
    TargetParsingException ordinary =
        assertThrows(
            TargetParsingException.class,
            () -> buildTarget("//does_not_exist/...", "-//does_not_exist/..."));
    addOptions("--experimental_skywalker");
    BuildFailedException streaming =
        assertThrows(
            BuildFailedException.class,
            () -> buildTarget("//does_not_exist/...", "-//does_not_exist/..."));
    assertThat(streaming.getDetailedExitCode()).isEqualTo(ordinary.getDetailedExitCode());
  }

  @Test
  public void excludedErroneousBuildStillFailsAsInOrdinaryBuild() throws Exception {
    write("invalid_exclusion/a/BUILD", "filegroup(name='good')");
    write("invalid_exclusion/z/BUILD", "fail('required excluded package validation')");
    addOptions("--noexperimental_skywalker");
    TargetParsingException ordinary =
        assertThrows(
            TargetParsingException.class,
            () -> buildTarget("//invalid_exclusion/...", "-//invalid_exclusion/z/..."));
    addOptions("--experimental_skywalker");
    BuildFailedException streaming =
        assertThrows(
            BuildFailedException.class,
            () -> buildTarget("//invalid_exclusion/...", "-//invalid_exclusion/z/..."));
    assertThat(streaming.getDetailedExitCode().getExitCode())
        .isEqualTo(ordinary.getDetailedExitCode().getExitCode());
  }

  @Test
  public void unmatchedNegativePatternFailsAsInOrdinaryBuild() throws Exception {
    write("valid/BUILD", "filegroup(name='good')");
    addOptions("--noexperimental_skywalker");
    TargetParsingException ordinary =
        assertThrows(
            TargetParsingException.class,
            () -> buildTarget("//valid/...", "-//missing_negative/..."));
    addOptions("--experimental_skywalker");
    BuildFailedException streaming =
        assertThrows(
            BuildFailedException.class,
            () -> buildTarget("//valid/...", "-//missing_negative/..."));
    assertThat(streaming.getDetailedExitCode()).isEqualTo(ordinary.getDetailedExitCode());
  }

  @Test
  public void constantAutoOutputFiltersMatchOrdinaryBeforeDiscoveryCompletes() throws Exception {
    String marker = "SKYWALKER_ACTION_STDERR_MARKER";
    for (String mode : List.of("all", "none")) {
      for (boolean streaming : List.of(false, true)) {
        String root = "output_" + mode + "_" + streaming;
        write(
            root + "/a/BUILD",
            "genrule(name='first', outs=['first.out'], cmd='echo "
                + marker
                + " >&2; echo first > $@')");
        write(root + "/z/BUILD", "filegroup(name='last')");
        addOptions(
            streaming ? "--experimental_skywalker" : "--noexperimental_skywalker",
            "--auto_output_filter=" + mode);
        RecordingOutErr recorded = new RecordingOutErr();
        outErr = recorded;
        progress.clear();

        buildTarget("//" + root + "/...");

        if (mode.equals("all")) {
          assertThat(recorded.errAsLatin1()).doesNotContain(marker);
        } else {
          assertThat(recorded.errAsLatin1()).contains(marker);
        }
        if (streaming) {
          long actionComplete =
              progress.stream()
                  .filter(
                      e ->
                          e.event().equals("target_completed")
                              && e.subject().equals("//" + root + "/a:first"))
                  .findFirst()
                  .orElseThrow()
                  .sequence();
          long laterDiscovery =
              progress.stream()
                  .filter(
                      e -> e.event().equals("before_directory") && e.subject().equals(root + "/z"))
                  .findFirst()
                  .orElseThrow()
                  .sequence();
          assertThat(actionComplete).isLessThan(laterDiscovery);
        }
      }
    }
  }

  @Test
  public void explicitOutputFilterOverridesAllAndPackageDependentAutoModes() throws Exception {
    String marker = "SKYWALKER_EXPLICIT_FILTER_MARKER";
    for (String mode : List.of("all", "packages", "subpackages")) {
      String root = "output_override_" + mode;
      write(
          root + "/a/BUILD",
          "genrule(name='first', outs=['first.out'], cmd='echo "
              + marker
              + " >&2; echo first > $@')");
      write(root + "/z/BUILD", "filegroup(name='last')");
      addOptions("--output_filter=.", "--auto_output_filter=" + mode);
      RecordingOutErr recorded = new RecordingOutErr();
      outErr = recorded;

      buildTarget("//" + root + "/...");

      assertThat(recorded.errAsLatin1()).contains(marker);
    }
  }

  @Test
  public void packageDependentAutoFilterIsRejectedBeforeDiscovery() throws Exception {
    assertTargetDependentAutoFilterRejected("packages");
  }

  @Test
  public void actionListenersAreRejectedBeforeDiscoveryOrRewindAdmission() throws Exception {
    write("extra_rejected/BUILD", "fail('BUILD must not be evaluated')");
    addOptions("--experimental_action_listener=//extra_rejected:listener");

    OptionsParsingException failure =
        assertThrows(OptionsParsingException.class, () -> buildTarget("//extra_rejected/..."));

    assertThat(failure)
        .hasMessageThat()
        .isEqualTo(
            "SkyWalker currently does not support --experimental_action_listener with its"
                + " bounded invocation rewind capability");
    assertThat(progress).isEmpty();
  }

  @Test
  public void subpackageDependentAutoFilterIsRejectedBeforeDiscovery() throws Exception {
    assertTargetDependentAutoFilterRejected("subpackages");
  }

  private void assertTargetDependentAutoFilterRejected(String mode) throws Exception {
    write("output_rejected/BUILD", "fail('BUILD must not be evaluated')");
    addOptions("--auto_output_filter=" + mode);

    AbruptExitException failure =
        assertThrows(AbruptExitException.class, () -> buildTarget("//output_rejected/..."));

    assertThat(failure.getDetailedExitCode().getFailureDetail().getCommand().getCode())
        .isEqualTo(FailureDetails.Command.Code.OPTIONS_PARSE_FAILURE);
    assertThat(failure).hasMessageThat().contains("--output_filter=<regex>");
    assertThat(progress).isEmpty();
  }
}
