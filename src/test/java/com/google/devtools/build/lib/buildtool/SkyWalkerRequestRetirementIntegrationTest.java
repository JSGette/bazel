// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.eventbus.AllowConcurrentEvents;
import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.actions.ActionStartedEvent;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent;
import com.google.devtools.build.lib.skyframe.BuildDriverKey;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skyframe.WorkspaceStatusValue;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Native request edge retirement; final observers and the child graph remain explicitly unbounded.
 */
@RunWith(JUnit4.class)
public final class SkyWalkerRequestRetirementIntegrationTest extends BuildIntegrationTestCase {
  private final List<SkyWalkerRequest> requests = new CopyOnWriteArrayList<>();

  @Before
  public void enableSkyWalker() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=2",
        "--noenforce_project_configs");
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void request(ProgressEvent event) {
            if (event.event().equals("request_started")) {
              requests.add(getSkyframeExecutor().getSkyWalkerRequest());
            }
          }
        });
  }

  @Test(timeout = 180000)
  public void realRequestRetiresDriversKeepsSemanticEdgesAndExactExpansion() throws Exception {
    var lines = new ArrayList<String>();
    for (int i = 0; i < 32; i++) {
      lines.add("filegroup(name='t" + i + "')");
    }
    write("retirement/BUILD", lines.toArray(String[]::new));
    List<String> completions = new CopyOnWriteArrayList<>();
    List<Integer> liveCompletionEdges = new CopyOnWriteArrayList<>();
    List<TargetParsingCompleteEvent> parsing = new CopyOnWriteArrayList<>();
    List<Throwable> observationFailures = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void parsing(TargetParsingCompleteEvent event) {
            parsing.add(event);
          }

          @Subscribe
          public void progress(ProgressEvent event) throws InterruptedException {
            if (!event.event().equals("target_completed")
                && !event.event().equals("request_completed")) {
              return;
            }
            try {
              SkyWalkerRequest request = getSkyframeExecutor().getSkyWalkerRequest();
              var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
              var entry = graph.getIfPresent(request);
              var deps = entry.getTemporaryDirectDeps().toSet();
              int drivers = 0;
              for (var dependency : deps) {
                if (dependency instanceof BuildDriverKey driver) {
                  drivers++;
                  if (event.event().equals("target_completed")) {
                    assertThat(driver.getActionLookupKey().getLabel().toString())
                        .isNotEqualTo(event.subject());
                  }
                }
              }
              liveCompletionEdges.add(drivers);
              assertThat(drivers).isAtMost(2);
              assertThat(request.pendingCountForTesting()).isAtMost(2);
              assertThat(deps).contains(PackageIdentifier.createInMainRepo("retirement"));
              if (event.event().equals("target_completed")) {
                completions.add(event.subject());
              } else {
                assertThat(drivers).isEqualTo(0);
                // Read the already evaluated status value. The executor's convenience accessor
                // starts another evaluation and cannot be called from an evaluator subscriber.
                var statusEntry = graph.getIfPresent(WorkspaceStatusValue.BUILD_INFO_KEY);
                assertThat(statusEntry.isDone()).isTrue();
                var status = (WorkspaceStatusValue) statusEntry.getValue();
                for (var statusKey :
                    Artifact.keys(
                        List.of(status.getStableArtifact(), status.getVolatileArtifact()))) {
                  assertThat(deps).contains(statusKey);
                  assertThat(graph.getIfPresent(statusKey).isDone()).isTrue();
                }
                assertThat(request.receiptStoreClosedForTesting()).isFalse();
              }
            } catch (Throwable failure) {
              // EventBus catches subscriber exceptions; carry assertion failures to the test
              // thread.
              observationFailures.add(failure);
            }
          }
        });
    // Overlapping patterns must not admit or complete the same native driver twice.
    assertThat(buildTarget("//retirement/...", "//retirement:t0", "//retirement/...").getSuccess())
        .isTrue();
    assertThat(completions).hasSize(32);
    assertThat(observationFailures).isEmpty();
    assertThat(completions.stream().distinct().count()).isEqualTo(32);
    assertThat(liveCompletionEdges).hasSize(33);
    assertThat(parsing).hasSize(1);
    assertThat(parsing.getFirst().getLabels()).hasSize(32);
    assertThat(requests).hasSize(1);
    assertThat(requests.getFirst().requestedCountForTesting()).isEqualTo(32);
    assertThat(requests.getFirst().receiptStoreClosedForTesting()).isTrue();
  }

  @Test(timeout = 180000)
  public void failureClosesInvocationAndLaterCommandStartsFresh() throws Exception {
    write("failure/BUILD", "genrule(name='bad', outs=['bad.out'], cmd='exit 13')");
    assertThrows(BuildFailedException.class, () -> buildTarget("//failure:bad"));
    assertThat(requests).hasSize(1);
    assertThat(requests.getFirst().receiptStoreClosedForTesting()).isTrue();
    write("later/BUILD", "filegroup(name='good')");
    assertThat(buildTarget("//later:good").getSuccess()).isTrue();
    assertThat(requests).hasSize(2);
    assertThat(requests.get(1).invocationId()).isNotEqualTo(requests.getFirst().invocationId());
    assertThat(requests.get(1).requestedCountForTesting()).isEqualTo(1);
    assertThat(requests.get(1).receiptStoreClosedForTesting()).isTrue();
  }

  @Test(timeout = 180000)
  public void catalogFailureAbortsWhileUnrelatedActionRemainsBlocked() throws Exception {
    addOptions("--jobs=3");
    write("fault/a/BUILD", "genrule(name='slow', outs=['slow.out'], cmd='echo slow > $@')");
    write("fault/b/BUILD", "genrule(name='gate', outs=['gate.out'], cmd='echo gate > $@')");
    write("fault/z/BUILD", "filegroup(name='later')");
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch releaseAction = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    List<Throwable> injectionFailures = new CopyOnWriteArrayList<>();
    List<Boolean> injected = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          @AllowConcurrentEvents
          public void action(ActionStartedEvent event) {
            if (event.getAction().getOwner() == null
                || event.getAction().getOwner().getLabel() == null) {
              return;
            }
            String label = event.getAction().getOwner().getLabel().toString();
            if (label.equals("//fault/a:slow")) {
              started.countDown();
              try {
                if (!releaseAction.await(60, TimeUnit.SECONDS)) {
                  injectionFailures.add(new AssertionError("Blocked action was not interrupted"));
                }
              } catch (InterruptedException expected) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
              }
            } else if (label.equals("//fault/b:gate")) {
              try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
              } catch (Throwable failure) {
                injectionFailures.add(failure);
                releaseAction.countDown();
              }
            }
          }

          @Subscribe
          public void completion(ProgressEvent event) {
            if (!event.event().equals("target_completed")
                || !event.subject().equals("//fault/b:gate")) {
              return;
            }
            try {
              // Both W2 drivers have been registered and the gate's receipt is durable. Corrupt
              // the next admission while the first action is still waiting for evaluator abort.
              assertThat(started.getCount()).isEqualTo(0);
              assertThat(releaseAction.getCount()).isEqualTo(1);
              assertThat(interrupted.getCount()).isEqualTo(1);
              SkyWalkerRequest request = getSkyframeExecutor().getSkyWalkerRequest();
              String database =
                  getOutputBase()
                      .getRelative("skywalker/invocations/" + request.invocationId() + ".sqlite")
                      .getPathString();
              try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                  var statement = connection.createStatement()) {
                statement.execute("DROP TABLE admitted");
              }
              injected.add(true);
            } catch (Throwable failure) {
              injectionFailures.add(failure);
              releaseAction.countDown();
            }
          }
        });
    try {
      Exception failure = null;
      try {
        buildTarget("//fault/a:slow", "//fault/b:gate", "//fault/z:later");
      } catch (Exception expected) {
        failure = expected;
      }
      // Diagnose failed synchronization/injection before checking the build's failure result.
      assertThat(injectionFailures).isEmpty();
      assertThat(injected).containsExactly(true);
      assertThat(failure).isNotNull();
      StringBuilder diagnosis = new StringBuilder();
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        diagnosis.append(cause).append('\n');
      }
      assertThat(diagnosis.toString()).contains("SkyWalker invocation catalog failed");
      assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(requests).hasSize(1);
      assertThat(requests.getFirst().receiptStoreClosedForTesting()).isTrue();
    } finally {
      releaseAction.countDown();
    }
  }
}
