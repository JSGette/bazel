// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skywalker.NativeConfiguredTargetPublisher;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.common.options.OptionsParsingException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Actual optional ConfiguredTargetFunction producer; no configured-target value decorator. */
@RunWith(JUnit4.class)
public final class SkyWalkerNativeFilegroupPublishingIntegrationTest
    extends BuildIntegrationTestCase {
  private final List<NativeConfiguredTargetPublisher.Snapshot> finalObservers =
      new CopyOnWriteArrayList<>();
  private final List<Throwable> observerFailures = new CopyOnWriteArrayList<>();
  private final List<String> scopedGraphValues = new CopyOnWriteArrayList<>();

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
                CommandEnvironment env = command;
                var publisher = env.getSkyframeExecutor().getSkyWalkerNativePublisherForTesting();
                if (publisher == null) {
                  return;
                }
                try {
                  var results = env.getSkyframeExecutor().getSkyWalkerResultTargetsForTesting();
                  assertThat(results).isNotNull();
                  assertThat(results.isClosedForTesting()).isFalse();
                  assertThat(publisher.snapshot().storeClosed()).isFalse();
                  // Top-level filegroups keep a scoped final-result lease through module observers.
                  finalObservers.add(publisher.snapshot());
                } catch (Throwable failure) {
                  observerFailures.add(failure);
                }
              }
            });
  }

  @Before
  public void enableFinitePublication() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_publish_native_filegroups",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void progress(ProgressEvent event) {
            if (!event.event().equals("target_completed")) {
              return;
            }
            try {
              for (var entry :
                  getSkyframeExecutor().getEvaluator().getInMemoryGraph().getAllNodeEntries()) {
                if (entry.getKey() instanceof ConfiguredTargetKey key
                    && entry.isDone()
                    && key.getLabel().toString().startsWith("//nativepub:")) {
                  var raw =
                      ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking());
                  if (raw instanceof SkyValueReference reference) {
                    assertThat(reference.usesReadScopes()).isTrue();
                    assertThrows(IllegalStateException.class, reference::readBlocking);
                    scopedGraphValues.add(key.getLabel().toString());
                  }
                }
              }
            } catch (Throwable failure) {
              observerFailures.add(failure);
            }
          }
        });
  }

  private void sourceFiles() throws Exception {
    write("nativepub/source", "finite native value");
    write(
        "nativepub/BUILD",
        "filegroup(name='leaf', srcs=['source'])",
        "filegroup(name='root', srcs=[':leaf'])",
        "genrule(name='consume', srcs=[':root'], outs=['copied'], cmd='cat $(SRCS) >$@')");
  }

  private NativeConfiguredTargetPublisher.Snapshot assertRetired(long publications) {
    assertThat(observerFailures).isEmpty();
    var snapshot = getSkyframeExecutor().getLastNativePublicationSnapshotForTesting();
    assertThat(snapshot).isNotNull();
    assertThat(snapshot.storeClosed()).isTrue();
    assertThat(snapshot.admitted()).isEqualTo(publications);
    assertThat(snapshot.published()).isEqualTo(publications);
    assertThat(snapshot.pendingTickets()).isEqualTo(0);
    assertThat(snapshot.publicationBytes()).isEqualTo(0);
    assertThat(snapshot.residentBytes()).isEqualTo(0);
    assertThat(snapshot.readOwnerBytes()).isEqualTo(0);
    assertThat(getSkyframeExecutor().getSkyWalkerNativePublisherForTesting()).isNull();
    assertThat(getSkyframeExecutor().getSkyWalkerResultTargetsForTesting()).isNull();
    return snapshot;
  }

  @Test(timeout = 120000)
  public void pausedNativeWriterDoesNotPublishOrRecomputeAndIndependentActionProgresses()
      throws Exception {
    addOptions("--experimental_skywalker_target_window=2", "--jobs=4");
    write(
        "nativepub/BUILD",
        "filegroup(name='paused')",
        "genrule(name='independent', outs=['out'], cmd='echo progress >$@')");
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var writes = new AtomicInteger();
    var nativeObservers = new AtomicInteger();
    var independentCompletions = new AtomicInteger();
    var originalKey = new AtomicReference<ConfiguredTargetKey>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void progress(ProgressEvent event) {
            try {
              if (event.event().equals("request_started")) {
                getSkyframeExecutor()
                    .getSkyWalkerNativePublisherForTesting()
                    .setBeforeWriteForTesting(
                        (key, value) -> {
                          writes.incrementAndGet();
                          originalKey.set(key);
                          entered.countDown();
                          try {
                            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                          } catch (InterruptedException failure) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(failure);
                          }
                        });
                getSkyframeExecutor()
                    .setBeforeTargetAnnouncementForTesting(
                        label -> {
                          if (!label.toString().equals("//nativepub:paused")) {
                            return;
                          }
                          try {
                            var entry =
                                getSkyframeExecutor()
                                    .getEvaluator()
                                    .getInMemoryGraph()
                                    .getIfPresent(originalKey.get());
                            var reference =
                                (SkyValueReference)
                                    ValueWithMetadata.justValue(
                                        entry.getValueMaybeWithMetadataNonBlocking());
                            // The producer may retire before BuildDriver obtains its dependency.
                            // Compare simultaneous owned reads, not a stale producer alias.
                            // Exact original publication is covered by the publisher unit test.
                            try (var lease = reference.acquireBlocking();
                                var second = reference.acquireBlocking()) {
                              assertThat(lease.value()).isSameInstanceAs(second.value());
                              assertThat(
                                      ((RuleConfiguredTargetValue) lease.value())
                                          .getConfiguredTarget()
                                          .getLabel()
                                          .toString())
                                  .isEqualTo("//nativepub:paused");
                              nativeObservers.incrementAndGet();
                            }
                          } catch (Throwable failure) {
                            observerFailures.add(failure);
                          }
                        });
              } else if (event.event().equals("target_completed")
                  && event.subject().equals("//nativepub:independent")) {
                assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(release.getCount()).isEqualTo(1);
                var entry =
                    getSkyframeExecutor()
                        .getEvaluator()
                        .getInMemoryGraph()
                        .getIfPresent(originalKey.get());
                assertThat(entry.isDone()).isFalse();
                var publisher = getSkyframeExecutor().getSkyWalkerNativePublisherForTesting();
                assertThat(publisher.snapshot().admitted()).isEqualTo(1);
                assertThat(publisher.snapshot().published()).isEqualTo(0);
                independentCompletions.incrementAndGet();
                release.countDown();
              }
            } catch (Throwable failure) {
              observerFailures.add(failure);
              release.countDown();
            }
          }
        });
    try {
      buildTarget("//nativepub:paused", "//nativepub:independent");
    } finally {
      release.countDown();
    }
    assertThat(writes.get()).isEqualTo(1);
    assertThat(nativeObservers.get()).isAtLeast(1);
    assertThat(independentCompletions.get()).isEqualTo(1);
    assertRetired(1);
  }

  @Test
  public void nativeProducerPublishesOnceAndFinalObserversRetainOwnedResults() throws Exception {
    sourceFiles();
    assertThat(buildTarget("//nativepub:root").getSuccess()).isTrue();
    assertRetired(2);
    assertThat(finalObservers).hasSize(1);
    assertThat(finalObservers.getFirst().readOwnerBytes()).isGreaterThan(0);
    assertThat(scopedGraphValues).containsAtLeast("//nativepub:leaf", "//nativepub:root");
  }

  @Test
  public void ordinaryNativeActionConsumesPublishedFilegroups() throws Exception {
    sourceFiles();
    assertThat(buildTarget("//nativepub:consume").getSuccess()).isTrue();
    assertRetired(2);
    assertThat(scopedGraphValues).containsAtLeast("//nativepub:leaf", "//nativepub:root");
  }

  @Test
  public void nextCommandBuildsFreshValuesAndOptOutReturnsToOrdinaryNativeGraph() throws Exception {
    sourceFiles();
    buildTarget("//nativepub:root");
    assertRetired(2);
    write("nativepub/source", "changed source");
    buildTarget("//nativepub:root");
    assertRetired(2);
    assertThat(finalObservers).hasSize(2);
    addOptions("--noexperimental_skywalker_publish_native_filegroups");
    buildTarget("//nativepub:root");
    assertThat(getSkyframeExecutor().getSkyWalkerNativePublisherForTesting()).isNull();
    assertThat(finalObservers).hasSize(2);
    RuleConfiguredTargetValue ordinary = ordinaryRoot();
    buildTarget("//nativepub:root");
    assertThat(ordinaryRoot()).isSameInstanceAs(ordinary);
    assertThat(finalObservers).hasSize(2);
  }

  private RuleConfiguredTargetValue ordinaryRoot() {
    return getSkyframeExecutor().getEvaluator().getInMemoryGraph().getAllNodeEntries().stream()
        .filter(
            entry ->
                entry.getKey() instanceof ConfiguredTargetKey key
                    && key.getLabel().toString().equals("//nativepub:root")
                    && entry.isDone())
        .map(entry -> ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking()))
        .filter(RuleConfiguredTargetValue.class::isInstance)
        .map(RuleConfiguredTargetValue.class::cast)
        .findFirst()
        .orElseThrow();
  }

  @Test
  public void nativeAnalysisDiscardUsesOwnedScopesAndRetiresSuccessfully() throws Exception {
    addOptions("--discard_analysis_cache");
    sourceFiles();
    buildTarget("//nativepub:root");
    assertRetired(2);
    assertThat(finalObservers).hasSize(1);
  }

  @Test
  public void nonIncrementalGraphSweepUsesOwnedScopesAndRetiresSuccessfully() throws Exception {
    addOptions("--notrack_incremental_state", "--nokeep_state_after_build");
    sourceFiles();
    buildTarget("//nativepub:root");
    assertRetired(2);
    assertThat(finalObservers).hasSize(1);
  }

  @Test
  public void unsupportedFilegroupConfigConditionsFailWithoutResidentFallback() throws Exception {
    write("nativepub/source", "unsupported select");
    write(
        "nativepub/BUILD",
        "config_setting(name='selected', values={'compilation_mode':'fastbuild'})",
        "filegroup(name='root', srcs=select({':selected':['source'], '//conditions:default':[]}))");
    assertThrows(Exception.class, () -> buildTarget("//nativepub:root"));
    // Failed publication is reported by the first close, while the bounded owner remains
    // available for an explicit retirement retry. No successful graph value is substituted.
    var publisher = getSkyframeExecutor().getSkyWalkerNativePublisherForTesting();
    if (publisher != null) {
      assertThat(publisher.snapshot().published()).isEqualTo(0);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!publisher.snapshot().storeClosed()) {
        try {
          publisher.closeAsync().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException stickyFailure) {
          // A failed view can remain completed while the separate physical cleanup is pending.
          assertThat(System.nanoTime()).isLessThan(deadline);
          Thread.sleep(10);
        }
      }
      getSkyframeExecutor().finishSkyWalkerResultTargets();
    }
    assertThat(getSkyframeExecutor().getLastNativePublicationSnapshotForTesting().published())
        .isEqualTo(0);
  }

  @Test
  public void enablingWithoutSkyWalkerIsRejected() throws Exception {
    addOptions("--noexperimental_skywalker");
    sourceFiles();
    var failure =
        assertThrows(OptionsParsingException.class, () -> buildTarget("//nativepub:root"));
    assertThat(getSkyframeExecutor().getSkyWalkerNativePublisherForTesting()).isNull();
    assertThat(failure)
        .hasMessageThat()
        .isEqualTo(
            "Finite native filegroup publication requires SkyWalker and remote analysis caching"
                + " OFF");
  }

  @Test
  public void remoteAnalysisModeIsRejectedBeforeNativePublication() throws Exception {
    addOptions("--experimental_remote_analysis_cache_mode=upload");
    sourceFiles();
    var failure =
        assertThrows(OptionsParsingException.class, () -> buildTarget("//nativepub:root"));
    assertThat(getSkyframeExecutor().getSkyWalkerNativePublisherForTesting()).isNull();
    assertThat(failure)
        .hasMessageThat()
        .isEqualTo(
            "Finite native filegroup publication requires SkyWalker and remote analysis caching"
                + " OFF");
  }
}
