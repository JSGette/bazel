// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.eventbus.AllowConcurrentEvents;
import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.actions.ActionStartedEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.CatalogResidency;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Catalog page residency only; one native directory/package and final observers remain eager. */
@RunWith(TestParameterInjector.class)
public final class SkyWalkerRequestCatalogIntegrationTest extends BuildIntegrationTestCase {
  private final AtomicReference<SkyWalkerRequest> request = new AtomicReference<>();

  @Before
  public void enableSkyWalker() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=2",
        "--noenforce_project_configs");
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void started(ProgressEvent event) {
            if (event.event().equals("request_started")) {
              request.set(getSkyframeExecutor().getSkyWalkerRequest());
            }
          }
        });
  }

  @Test(timeout = 180000)
  public void targetsAndDirectoriesKeepCatalogPagesBoundedAndExecuteBeforeChildren(
      @TestParameter({"64", "1024", "4096", "16384"}) int entries) throws Exception {
    var lines = new ArrayList<String>();
    lines.add("genrule(name='early', outs=['early.out'], cmd='echo ready > $@')");
    for (int i = 0; i < entries - 1; i++) {
      lines.add("filegroup(name='t" + i + "')");
    }
    write("catalog/BUILD", lines.toArray(String[]::new));
    for (int i = 0; i < entries; i++) {
      write("catalog/d" + String.format("%04d", i) + "/keep.txt", "directory without a package");
    }
    CountDownLatch actionStarted = new CountDownLatch(1);
    AtomicInteger directoryCount = new AtomicInteger();
    AtomicInteger targetCount = new AtomicInteger();
    AtomicInteger parsingCount = new AtomicInteger();
    AtomicInteger nativeListingPeak = new AtomicInteger();
    AtomicReference<CatalogResidency> completed = new AtomicReference<>();
    List<Throwable> observations = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void action(ActionStartedEvent event) {
            if (event.getAction().getOwner() != null
                && event.getAction().getOwner().getLabel() != null
                && event.getAction().getOwner().getLabel().toString().equals("//catalog:early")) {
              actionStarted.countDown();
            }
          }

          @Subscribe
          public void parsing(TargetParsingCompleteEvent event) {
            try {
              parsingCount.incrementAndGet();
              assertThat(event.getLabels()).hasSize(entries);
              assertThat(event.getOriginalPatternsToLabels().get("//catalog/...")).hasSize(entries);
              assertThat(event.getOriginalPatternsToLabels().get("//catalog:early")).hasSize(1);
            } catch (Throwable failure) {
              observations.add(failure);
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (event.event().equals("request_started")) {
              return;
            }
            try {
              SkyWalkerRequest current = request.get();
              CatalogResidency resident = current.catalogResidencyForTesting();
              assertThat(resident.pendingPageRows()).isAtMost(32);
              assertThat(resident.pendingPageBytes()).isAtMost(64 * 1024);
              assertThat(resident.bufferedEventRows()).isAtMost(32);
              assertThat(resident.bufferedEventBytes()).isAtMost(64 * 1024);
              assertThat(resident.deferredEvents()).isAtMost(1);
              assertThat(current.pendingCountForTesting()).isAtMost(2);
              nativeListingPeak.accumulateAndGet(resident.nativeDirectoryChildren(), Math::max);
              if (event.event().equals("before_directory")
                  && event.subject().startsWith("catalog/d")) {
                // W2 has already admitted parent targets and yielded before any child is visited.
                assertThat(actionStarted.await(15, TimeUnit.SECONDS)).isTrue();
                directoryCount.incrementAndGet();
              }
              if (event.event().equals("target_completed")) {
                targetCount.incrementAndGet();
              }
              if (event.event().equals("request_completed")) {
                assertThat(completed.compareAndSet(null, resident)).isTrue();
              }
            } catch (Throwable failure) {
              observations.add(failure);
            }
          }
        });

    assertThat(buildTarget("//catalog/...", "//catalog:early", "//catalog/...").getSuccess())
        .isTrue();
    assertThat(observations).isEmpty();
    assertThat(directoryCount.get()).isEqualTo(entries);
    assertThat(targetCount.get()).isEqualTo(entries);
    assertThat(parsingCount.get()).isEqualTo(1);
    assertThat(nativeListingPeak.get()).isEqualTo(entries);
    CatalogResidency finalResident = completed.get();
    assertThat(finalResident).isNotNull();
    assertThat(finalResident.peakPageRows()).isEqualTo(32);
    assertThat(finalResident.peakPageBytes()).isAtMost(64 * 1024);
    assertThat(finalResident.pendingPageRows()).isEqualTo(0);
    assertThat(finalResident.pendingPageBytes()).isEqualTo(0);
    assertThat(finalResident.bufferedEventRows()).isEqualTo(0);
    assertThat(finalResident.bufferedEventBytes()).isEqualTo(0);
    assertThat(finalResident.deferredEvents()).isEqualTo(0);
    assertThat(finalResident.nativeDirectoryChildren()).isEqualTo(0);
    assertThat(request.get().receiptStoreClosedForTesting()).isTrue();
    System.out.printf(
        "SKYWALKER_CATALOG_SCALE {\"entries\":%d,\"target_window\":2,\"peak_page_rows\":%d,"
            + "\"peak_page_bytes\":%d,\"native_listing_peak\":%d,\"parsing_events\":%d}%n",
        entries,
        finalResident.peakPageRows(),
        finalResident.peakPageBytes(),
        nativeListingPeak.get(),
        parsingCount.get());
  }

  @Test(timeout = 180000)
  public void filteredEventPagesPreserveReinclusionManualSelectionAndIgnoredDirectories()
      throws Exception {
    var lines = new ArrayList<String>();
    for (int i = 0; i < 129; i++) {
      lines.add("filegroup(name='excluded" + i + "')");
    }
    lines.add("filegroup(name='keep')");
    lines.add("filegroup(name='manual', tags=['manual'])");
    write("filtered/BUILD", lines.toArray(String[]::new));
    write("filtered/ignored/BUILD", "this is deliberately invalid BUILD syntax!");
    write(".bazelignore", "filtered/ignored");
    List<TargetParsingCompleteEvent> events = new CopyOnWriteArrayList<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void parsing(TargetParsingCompleteEvent event) {
            events.add(event);
          }
        });
    assertThat(
            buildTarget("//filtered/...", "-//filtered/...", "//filtered:keep", "//filtered:manual")
                .getSuccess())
        .isTrue();
    assertThat(events).hasSize(1);
    TargetParsingCompleteEvent event = events.getFirst();
    assertThat(event.getLabels()).hasSize(2);
    assertThat(event.getFilteredLabels()).hasSize(129);
    assertThat(event.getOriginalPatternsToLabels().get("//filtered:keep")).hasSize(1);
    assertThat(event.getOriginalPatternsToLabels().get("//filtered:manual")).hasSize(1);
    // Recursive positive filtering omitted manual, while later explicit selection reinstated it.
    assertThat(event.getOriginalPatternsToLabels().get("//filtered/...")).hasSize(1);
    assertThat(request.get().requestedCountForTesting()).isEqualTo(2);
    assertThat(request.get().catalogResidencyForTesting().peakPageRows()).isEqualTo(32);
    assertThat(request.get().catalogResidencyForTesting().bufferedEventRows()).isEqualTo(0);
    assertThat(request.get().receiptStoreClosedForTesting()).isTrue();
  }

  @Test(timeout = 180000)
  public void frontierFailureAbortsAndReleasesAnUnrelatedBlockedAction() throws Exception {
    addOptions("--jobs=3");
    write("catalogfault/a/BUILD", "genrule(name='slow', outs=['slow.out'], cmd='echo slow > $@')");
    write("catalogfault/b/BUILD", "genrule(name='gate', outs=['gate.out'], cmd='echo gate > $@')");
    write("catalogfault/z/BUILD", "filegroup(name='later')");
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch releaseAction = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    AtomicInteger injected = new AtomicInteger();
    List<Throwable> observations = new CopyOnWriteArrayList<>();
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
            if (label.equals("//catalogfault/a:slow")) {
              started.countDown();
              try {
                if (!releaseAction.await(60, TimeUnit.SECONDS)) {
                  observations.add(new AssertionError("Blocked action was not interrupted"));
                }
              } catch (InterruptedException expected) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
              }
            } else if (label.equals("//catalogfault/b:gate")) {
              try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
              } catch (Throwable failure) {
                observations.add(failure);
                releaseAction.countDown();
              }
            }
          }

          @Subscribe
          public void completed(ProgressEvent event) {
            if (!event.event().equals("target_completed")
                || !event.subject().equals("//catalogfault/b:gate")) {
              return;
            }
            try {
              assertThat(started.getCount()).isEqualTo(0);
              assertThat(releaseAction.getCount()).isEqualTo(1);
              String database =
                  getOutputBase()
                      .getRelative(
                          "skywalker/invocations/" + request.get().invocationId() + ".sqlite")
                      .getPathString();
              try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                  var statement = connection.createStatement()) {
                statement.execute("DROP TABLE frontier");
              }
              injected.incrementAndGet();
            } catch (Throwable failure) {
              observations.add(failure);
              releaseAction.countDown();
            }
          }
        });
    try {
      Exception failure = null;
      try {
        buildTarget("//catalogfault/a:slow", "//catalogfault/b:gate", "//catalogfault/z:later");
      } catch (Exception expected) {
        failure = expected;
      }
      assertThat(observations).isEmpty();
      assertThat(injected.get()).isEqualTo(1);
      assertThat(failure).isNotNull();
      StringBuilder causes = new StringBuilder();
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        causes.append(cause).append('\n');
      }
      assertThat(causes.toString()).contains("SkyWalker invocation catalog failed");
      assertThat(causes.toString()).contains("frontier");
      assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(request.get().receiptStoreClosedForTesting()).isTrue();
    } finally {
      releaseAction.countDown();
    }
  }
}
