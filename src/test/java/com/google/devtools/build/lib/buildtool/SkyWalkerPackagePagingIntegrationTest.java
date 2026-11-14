// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.actions.SpawnExecutedEvent;
import com.google.devtools.build.lib.analysis.TargetConfiguredEvent;
import com.google.devtools.build.lib.buildeventservice.BuildEventServiceOptions.BesUploadMode;
import com.google.devtools.build.lib.buildeventstream.ArtifactGroupNamer;
import com.google.devtools.build.lib.buildeventstream.BuildEvent;
import com.google.devtools.build.lib.buildeventstream.BuildEventArtifactUploader;
import com.google.devtools.build.lib.buildeventstream.BuildEventContext;
import com.google.devtools.build.lib.buildeventstream.BuildEventIdUtil;
import com.google.devtools.build.lib.buildeventstream.BuildEventProtocolOptions;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos;
import com.google.devtools.build.lib.buildeventstream.BuildEventTransport;
import com.google.devtools.build.lib.buildeventstream.PathConverter;
import com.google.devtools.build.lib.buildeventstream.transports.BuildEventStreamOptions;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.packages.NativePackageSerializer;
import com.google.devtools.build.lib.packages.OutputFile;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.PackageCodecDependencies;
import com.google.devtools.build.lib.packages.PackageCodecDependencies.SimplePackageCodecDependencies;
import com.google.devtools.build.lib.packages.Rule;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.BuildEventStreamer;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.runtime.CountingArtifactGroupNamer;
import com.google.devtools.build.lib.skyframe.BuildDriverKey;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ResultTargets;
import com.google.devtools.build.lib.skyframe.TopLevelStatusEvents.TopLevelEntityAnalysisConcludedEvent;
import com.google.devtools.build.lib.skyframe.TopLevelStatusEvents.TopLevelTargetAnalyzedEvent;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.lib.skywalker.SkyWalkerPackageValuePager;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ReadyResult;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
import com.google.devtools.build.skyframe.InMemoryNodeEntry;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.build.skyframe.Version;
import com.google.devtools.common.options.Options;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native package ownership proofs: manual references and the opt-in production pager. */
@RunWith(JUnit4.class)
public final class SkyWalkerPackagePagingIntegrationTest extends BuildIntegrationTestCase {
  private static final PackageIdentifier PAYLOAD = PackageIdentifier.createInMainRepo("payload");
  private static final String EARLY = "//roots/a:early";
  private static final String LATE = "//roots/z:late";
  @Nullable private HandoffObserver handoffObserver;
  @Nullable private Runnable productionObserverCheck;
  @Nullable private EventHandler failingPayloadReporter;

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder()
        .addBlazeModule(
            new BlazeModule() {
              @Override
              public void beforeCommand(CommandEnvironment env) {
                if (failingPayloadReporter != null) {
                  env.getReporter().addHandler(failingPayloadReporter);
                }
              }

              @Override
              public void afterCommand() {
                if (handoffObserver != null) {
                  handoffObserver.afterCommand();
                }
                if (productionObserverCheck != null) {
                  productionObserverCheck.run();
                }
              }

              @Override
              public void commandComplete() {
                if (handoffObserver != null) {
                  handoffObserver.commandComplete();
                }
                if (productionObserverCheck != null) {
                  productionObserverCheck.run();
                }
              }
            });
  }

  @Test(timeout = 120000)
  public void coldPackageAfterAnalysisRestartsBeforePostingAnnouncementExactlyOnce()
      throws Exception {
    enableLifecycleOptions();
    // Let discovery exhaust its package cursor before the driver reaches the announcement gate.
    addOptions("--experimental_skywalker_target_window=8", "--jobs=1");
    writeFixture(PAYLOAD, false);
    Label label = Label.parseCanonicalUnchecked("//payload:produce");
    var announcementAttempts = new AtomicInteger();
    var events = new java.util.concurrent.CopyOnWriteArrayList<String>();
    var originalVersion = new AtomicReference<Version>();
    var originalDeps = new AtomicReference<ImmutableSet<SkyKey>>();
    AtomicInteger spawns = countPayloadProducerSpawns();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void configured(TargetConfiguredEvent event) {
            if (event.getEventId().equals(BuildEventIdUtil.targetConfigured(label))) {
              events.add("configured");
            }
          }

          @Subscribe
          public void analyzed(TopLevelTargetAnalyzedEvent event) {
            if (event.configuredTarget().getOriginalLabel().equals(label)) {
              events.add("analyzed");
            }
          }

          @Subscribe
          public void concluded(TopLevelEntityAnalysisConcludedEvent event) {
            if (event.getAnalyzedTopLevelKey() instanceof BuildDriverKey key
                && key.getActionLookupKey().getLabel().equals(label)) {
              events.add("concluded");
            }
          }
        });
    try (var session = new PackageTestSession()) {
      session.enablePublications(true);
      getSkyframeExecutor()
          .setBeforeTargetAnnouncementForTesting(
              observed -> {
                if (!observed.equals(label)) {
                  return;
                }
                int attempt = announcementAttempts.incrementAndGet();
                StoredPackage stored = session.generation(0);
                if (attempt != 1) {
                  assertThat(stored.hydrations.get()).isEqualTo(1);
                  assertThat(events).isEmpty();
                  return;
                }
                try {
                  stored.durable.get(30, TimeUnit.SECONDS);
                  synchronized (stored) {
                    // The native Environment must return missing before the readiness listener
                    // starts the real SQLite read. This forces a restart without a timing race.
                    stored.hydrateAfterReadinessListenerForTesting = true;
                  }
                  GcFinalization.awaitDone(stored::tryEvict);
                  assertThat(stored.acquireResident()).isNull();
                  assertThat(stored.hydrations.get()).isEqualTo(0);
                  assertThat(events).isEmpty();
                  originalVersion.set(payloadNode().getVersion());
                  originalDeps.set(ImmutableSet.copyOf(payloadNode().getDirectDeps()));
                } catch (Exception error) {
                  throw new AssertionError("Could not make announcement metadata cold", error);
                }
              });
      try {
        buildTarget(label.toString());
      } finally {
        getSkyframeExecutor().setBeforeTargetAnnouncementForTesting(null);
      }
      assertThat(announcementAttempts.get()).isEqualTo(2);
      assertThat(events).containsExactly("configured", "analyzed", "concluded").inOrder();
      assertThat(session.generationCount()).isEqualTo(1);
      assertThat(session.generation(0).hydrations.get()).isEqualTo(1);
      assertThat(session.generation(0).synchronousColdReads.get()).isEqualTo(0);
      assertThat(payloadNode().isDone()).isTrue();
      assertThat(payloadNode().getVersion()).isEqualTo(originalVersion.get());
      assertThat(ImmutableSet.copyOf(payloadNode().getDirectDeps())).isEqualTo(originalDeps.get());
      assertThat(ValueWithMetadata.justValue(payloadNode().getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(session.generation(0));
      assertThat(spawns.get()).isEqualTo(1);
      assertOutput(label.toString(), "package-payload\n");
    }
  }

  @Test(timeout = 120000)
  public void continuousZeroPackageAndActionTargetsFinishMultiPackageDiamondWithoutReruns()
      throws Exception {
    enableLifecycleOptions();
    addOptions(
        "--experimental_skywalker_page_package_values",
        "--experimental_skywalker_package_payload_target_bytes=0",
        "--experimental_skywalker_page_action_values",
        "--experimental_skywalker_action_payload_target_bytes=0",
        "--jobs=1");
    write("diamond/base/source.txt", "seed");
    write(
        "diamond/base/BUILD",
        "package(default_visibility=['//visibility:public'])",
        "genrule(name='produce', srcs=['source.txt'], outs=['produced.txt'], cmd='cat $(SRCS) >"
            + " $@')");
    for (String side : List.of("left", "right")) {
      write(
          "diamond/" + side + "/BUILD",
          "package(default_visibility=['//visibility:public'])",
          "genrule(name='produce', srcs=['//diamond/base:produce'], outs=['produced.txt'], cmd='cat"
              + " $(SRCS) > $@; echo "
              + side
              + " >> $@')",
          "filegroup(name='early_files', srcs=[':produce'])",
          "filegroup(name='late_files', srcs=[':produce'])");
    }
    write(
        "roots/a/BUILD",
        "genrule(name='early', srcs=['//diamond/left:early_files','//diamond/right:early_files'],"
            + " outs=['early.txt'], cmd='cat $(SRCS) > $@')");
    write(
        "roots/z/BUILD",
        "genrule(name='late', srcs=['//diamond/left:late_files','//diamond/right:late_files'],"
            + " outs=['late.txt'], cmd='cat $(SRCS) > $@')");
    var paths =
        List.of(
            "diamond/base/produced.txt",
            "diamond/left/produced.txt",
            "diamond/right/produced.txt",
            "roots/a/early.txt",
            "roots/z/late.txt");
    var spawns = new java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>();
    paths.forEach(path -> spawns.put(path, new AtomicInteger()));
    var earlyCompleted = new AtomicBoolean();
    var gateVisits = new AtomicInteger();
    var callbackFailure = new AtomicReference<Throwable>();
    var beforeLatePackageReads = new java.util.concurrent.atomic.AtomicLong();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            for (var output : event.getSpawn().getOutputFiles()) {
              String path = output.getExecPathString();
              for (String expected : paths) {
                if (path.endsWith("/" + expected)) {
                  spawns.get(expected).incrementAndGet();
                }
              }
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
              earlyCompleted.set(true);
            }
            if (!event.event().equals("before_directory") || !event.subject().equals("roots/z")) {
              return;
            }
            try {
              gateVisits.incrementAndGet();
              assertThat(earlyCompleted.get()).isTrue();
              assertThat(hasConfiguredSibling("//diamond/left:late_files")).isFalse();
              assertThat(hasConfiguredSibling("//diamond/right:late_files")).isFalse();
              var pager =
                  checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
              // First-consumer completion releases both dependency package leases. Under continuous
              // zero pressure, require the actual two native prerequisites cold before the late
              // root.
              // These handles/keys retain no decoded Package/Rule aliases in the observer.
              var left =
                  productionPackageHandle(PackageIdentifier.createInMainRepo("diamond/left"));
              var right =
                  productionPackageHandle(PackageIdentifier.createInMainRepo("diamond/right"));
              left.durableReady().get(30, TimeUnit.SECONDS);
              right.durableReady().get(30, TimeUnit.SECONDS);
              GcFinalization.awaitDone(() -> !left.isResident() && !right.isResident());
              assertThat(pager.snapshot().encodedResidentTargetBytes()).isEqualTo(0);
              beforeLatePackageReads.set(pager.snapshot().deserializations());
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }
        });
    try {
      buildTarget("//roots/...");
      if (callbackFailure.get() != null) {
        throw new AssertionError(
            "Continuous package/action pressure gate failed", callbackFailure.get());
      }
      assertThat(gateVisits.get()).isEqualTo(1);
      paths.forEach(path -> assertThat(spawns.get(path).get()).isEqualTo(1));
      var packagePager =
          checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
      var actionPager =
          checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
      GcFinalization.awaitDone(
          () -> {
            var packageState = packagePager.snapshot();
            var actionState = actionPager.snapshot();
            return packageState.pendingSerializationHandles() == 0
                && actionState.pendingSerializationHandles() == 0
                && packageState.serializations() == packageState.publications()
                && actionState.serializations() == actionState.publications()
                && actionState.pressureEvictions() > 0;
          });
      var packages = packagePager.snapshot();
      var actions = actionPager.snapshot();
      assertThat(packages.encodedResidentTargetBytes()).isEqualTo(0);
      assertThat(actions.encodedResidentTargetBytes()).isEqualTo(0);
      assertThat(packages.deserializations()).isGreaterThan(beforeLatePackageReads.get());
      assertThat(packages.pressureEvictions()).isGreaterThan(0);
      assertThat(actions.pressureEvictions()).isGreaterThan(0);
      // Fixed finite fixture: 5 packages, 5 demanded spawns and two late sibling analyses. This
      // generous operation ceiling detects alternating-hydration livelock, not a timing or heap
      // performance promise. Neither target is ever raised or manually evicted to make progress.
      assertThat(packages.deserializations()).isAtMost(256);
      assertThat(actions.deserializations()).isAtMost(256);
      assertThat(packages.failures()).isEqualTo(0);
      assertThat(packages.labelTransferFailures()).isEqualTo(0);
      assertThat(actions.failures()).isEqualTo(0);
      System.out.printf(
          "SKYWALKER_DIAMOND_PROGRESS package_hydrations=%d package_evictions=%d"
              + " action_hydrations=%d action_evictions=%d demanded_spawns=5"
              + " targets_zero_from_start=true%n",
          packages.deserializations(),
          packages.pressureEvictions(),
          actions.deserializations(),
          actions.pressureEvictions());
      assertOutput(EARLY, "seed\nleft\nseed\nright\n");
      assertOutput(LATE, "seed\nleft\nseed\nright\n");
    } finally {
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
    }
  }

  @Test(timeout = 180000)
  public void productionPackageGenerationSurvivesPagingToggleAndChangesWithBuildAndSource()
      throws Exception {
    enableLifecycleOptions();
    addOptions("--experimental_skywalker_page_package_values");
    writeLifecycleFixture();
    write(
        "roots/zzz/BUILD",
        "genrule(name='newest', srcs=['//payload:late_files'], outs=['newest.txt'], cmd='cat"
            + " $(SRCS) > $@')");
    var spawns = countPayloadProducerSpawns();
    try {
      buildTarget(EARLY);
      var pager = checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
      var first = observeProductionPackage(PAYLOAD);
      makeProductionPackageCold(pager, first);
      long beforeDisabled = pager.snapshot().deserializations();
      addOptions("--noexperimental_skywalker_page_package_values");
      buildTarget(LATE);
      assertThat(pager.snapshot().deserializations()).isGreaterThan(beforeDisabled);
      assertThat(productionPackageHandle(PAYLOAD)).isSameInstanceAs(first.handle());
      assertThat(payloadNode().getVersion()).isEqualTo(first.version());
      assertOutput(LATE, "package-payload\n");

      makeProductionPackageCold(pager, observeProductionPackage(PAYLOAD));
      long beforeEnabled = pager.snapshot().deserializations();
      addOptions("--experimental_skywalker_page_package_values");
      buildTarget("//roots/zz:latest");
      assertThat(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting())
          .isSameInstanceAs(pager);
      assertThat(pager.snapshot().deserializations()).isGreaterThan(beforeEnabled);
      assertThat(productionPackageHandle(PAYLOAD)).isSameInstanceAs(first.handle());
      assertThat(payloadNode().getVersion()).isEqualTo(first.version());
      assertThat(spawns.get()).isEqualTo(1);
      assertOutput("//roots/zz:latest", "package-payload\n");
      makeProductionPackageCold(pager, observeProductionPackage(PAYLOAD));

      // Native filesystem differencing and package/action invalidation own this transition.
      // No graph deletion or synthetic invalidation is used to manufacture a new generation.
      write("payload/source.txt", "changed-source");
      write(
          "payload/BUILD", lifecyclePackageContents("cat $(SRCS) > $@; echo changed-build >> $@"));
      buildTarget(EARLY);
      var second = observeProductionPackage(PAYLOAD);
      assertThat(second.handle()).isNotSameInstanceAs(first.handle());
      assertThat(second.handle().generation()).isGreaterThan(first.handle().generation());
      assertThat(second.version()).isNotEqualTo(first.version());
      assertOutput(EARLY, "changed-source\nchanged-build\n");
      assertThat(spawns.get()).isEqualTo(2);
      // Retiring the now-replaced old handle makes any stale-generation read an explicit error.
      first.handle().close();
      makeProductionPackageCold(pager, second);
      long beforeNewConsumer = pager.snapshot().deserializations();
      buildTarget("//roots/zzz:newest");
      assertThat(pager.snapshot().deserializations()).isGreaterThan(beforeNewConsumer);
      assertThat(productionPackageHandle(PAYLOAD)).isSameInstanceAs(second.handle());
      assertThat(payloadNode().getVersion()).isEqualTo(second.version());
      assertThat(first.handle().residencyForDiagnostics())
          .isEqualTo(SkyValueReference.Residency.UNAVAILABLE);
      assertThat(spawns.get()).isEqualTo(2);
      assertOutput("//roots/zzz:newest", "changed-source\nchanged-build\n");
      assertThat(pager.snapshot().labelTransferFailures()).isEqualTo(0);
      assertThat(pager.snapshot().failures()).isEqualTo(0);
    } finally {
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
    }
  }

  @Test(timeout = 180000)
  public void productionPackageResetRetiresGraphBeforeStoreOwnershipAndNextCommandReopens()
      throws Exception {
    enableLifecycleOptions();
    addOptions("--experimental_skywalker_page_package_values");
    writeFixture(PAYLOAD, false);
    var database =
        java.nio.file.Path.of(
            getOutputBase().getRelative("skywalker/package-values.sqlite").getPathString());
    try {
      buildTarget(EARLY);
      var firstPager =
          checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
      var first = observeProductionPackage(PAYLOAD);
      makeProductionPackageCold(firstPager, first);
      getSkyframeExecutor().resetEvaluator();
      assertThat(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting()).isNull();
      assertThat(first.handle().residencyForDiagnostics())
          .isEqualTo(SkyValueReference.Residency.UNAVAILABLE);
      try (var reopened = SqliteCompletionStore.open(database, 16L << 20, 1024)) {
        assertThat(reopened).isNotNull(); // The old coordinator relinquished its actual owner lock.
      }
      buildTarget(LATE);
      var secondPager =
          checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
      var second = productionPackageHandle(PAYLOAD);
      assertThat(secondPager).isNotSameInstanceAs(firstPager);
      assertThat(second).isNotSameInstanceAs(first.handle());
      assertThat(second.generation()).isGreaterThan(first.handle().generation());
      second.durableReady().get(30, TimeUnit.SECONDS);
      assertOutput(LATE, "package-payload\n");
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
      assertThat(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting()).isNull();
      try (var reopened = SqliteCompletionStore.open(database, 16L << 20, 1024)) {
        assertThat(reopened).isNotNull();
      }
    } finally {
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
    }
  }

  private static void makeProductionPackageCold(
      SkyWalkerPackageValuePager pager, ProductionObservation observed) throws Exception {
    observed.handle().durableReady().get(30, TimeUnit.SECONDS);
    pager.setEncodedResidentTargetBytes(0);
    GcFinalization.awaitDone(() -> !observed.handle().isResident());
    pager.setEncodedResidentTargetBytes(Long.MAX_VALUE);
    for (var original : observed.original()) {
      GcFinalization.awaitClear(original);
    }
  }

  private SkyWalkerPackageValuePager.Handle productionPackageHandle(PackageIdentifier id) {
    return (SkyWalkerPackageValuePager.Handle)
        ValueWithMetadata.justValue(productionNode(id).getValueMaybeWithMetadataNonBlocking());
  }

  @Test(timeout = 180000)
  public void optionalPagerReporterFailuresPreserveSuccessfulNativeOutcomeAndReleaseOwners()
      throws Exception {
    runFailingPagerReporters(false);
  }

  @Test(timeout = 180000)
  public void optionalPagerReporterFailuresPreserveFailedNativeOutcomeAndReleaseOwners()
      throws Exception {
    runFailingPagerReporters(true);
  }

  private void runFailingPagerReporters(boolean failAction) throws Exception {
    enableLifecycleOptions();
    addOptions(
        "--experimental_skywalker_page_package_values",
        "--experimental_skywalker_page_action_values");
    writeFixture(PAYLOAD, false);
    if (failAction) {
      write("payload/BUILD", lifecyclePackageContents("exit 7"));
    }
    var actionReports = new AtomicInteger();
    var packageReports = new AtomicInteger();
    var injected = new IllegalStateException("injected optional reporter failure");
    failingPayloadReporter =
        event -> {
          if (event.getMessage().startsWith("SkyWalker cumulative async action-payload snapshot")) {
            actionReports.incrementAndGet();
            throw injected;
          }
          if (event
              .getMessage()
              .startsWith("SkyWalker cumulative async package-payload snapshot")) {
            packageReports.incrementAndGet();
            throw injected;
          }
        };
    try {
      if (failAction) {
        assertThrows(BuildFailedException.class, () -> buildTarget(EARLY));
      } else {
        buildTarget(EARLY);
        assertOutput(EARLY, "package-payload\n");
      }
      assertThat(actionReports.get()).isEqualTo(1);
      assertThat(packageReports.get()).isEqualTo(1);
      assertThat(getSkyframeExecutor().getSkyWalkerRequest()).isNull();
      assertThat(getSkyframeExecutor().getSkyWalkerResultTargetsForTesting()).isNull();
      assertThat(
              checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting())
                  .find(PAYLOAD))
          .isNull();
      var unexpected = new AtomicInteger();
      var reporter = new Reporter(event -> unexpected.incrementAndGet());
      getSkyframeExecutor().finishSkyWalkerActionValuePaging(reporter);
      getSkyframeExecutor().finishSkyWalkerPackageValuePaging(reporter);
      assertThat(unexpected.get()).isEqualTo(0);
    } finally {
      failingPayloadReporter = null;
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
    }
  }

  @Test(timeout = 180000)
  public void productionPagerAutomaticallyReclaimsDependencyPackageBeforeNativeLateSibling()
      throws Exception {
    runProductionPackageProbe(false);
  }

  @Test(timeout = 180000)
  public void productionPagerAutomaticallyReclaimsDiscoveredPackageAfterCursorRelease()
      throws Exception {
    runProductionPackageProbe(true);
  }

  private void runProductionPackageProbe(boolean discoveredPackage) throws Exception {
    enableLifecycleOptions();
    addOptions("--experimental_skywalker_page_package_values");
    PackageIdentifier id =
        discoveredPackage ? PackageIdentifier.createInMainRepo("roots/a") : PAYLOAD;
    writeFixture(id, discoveredPackage);
    var observation = new AtomicReference<ProductionObservation>();
    var callbackFailure = new AtomicReference<Throwable>();
    var earlyCompleted = new AtomicBoolean();
    var spawns = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(
                    output ->
                        output
                            .getExecPathString()
                            .endsWith("/" + id.getPackageFragment() + "/produced.txt"))) {
              spawns.incrementAndGet();
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
              earlyCompleted.set(true);
            }
            if (!event.event().equals("before_directory") || !event.subject().equals("roots/z")) {
              return;
            }
            try {
              assertThat(earlyCompleted.get()).isTrue();
              assertThat(hasConfiguredSibling("//" + id.getPackageFragment() + ":late_files"))
                  .isFalse();
              var pager =
                  checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
              var observed = observeProductionPackage(id);
              assertThat(observation.compareAndSet(null, observed)).isTrue();
              observed.handle().durableReady().get(30, TimeUnit.SECONDS);
              long reads = pager.snapshot().deserializations();
              pager.setEncodedResidentTargetBytes(0);
              GcFinalization.awaitDone(() -> !observed.handle().isResident());
              pager.setEncodedResidentTargetBytes(Long.MAX_VALUE);
              for (WeakReference<?> original : observed.original()) {
                GcFinalization.awaitClear(original);
              }
              observed
                  .labels()
                  .forEach(
                      (name, label) ->
                          assertThat(Label.createUnvalidated(id, name)).isSameInstanceAs(label));
              assertThat(pager.snapshot().deserializations()).isEqualTo(reads);
              assertThat(pager.snapshot().pressureEvictions()).isGreaterThan(0);
              assertThat(productionNode(id)).isSameInstanceAs(observed.node());
              assertThat(observed.node().getVersion()).isEqualTo(observed.version());
              assertThat(ImmutableSet.copyOf(observed.node().getDirectDeps()))
                  .isEqualTo(observed.deps());
              assertThat(
                      ValueWithMetadata.getEvents(
                          observed.node().getValueMaybeWithMetadataNonBlocking()))
                  .isSameInstanceAs(observed.events());
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }
        });
    try {
      if (discoveredPackage) {
        buildTarget(EARLY, LATE);
      } else {
        buildTarget("//roots/...");
      }
      if (callbackFailure.get() != null) {
        throw new AssertionError("Production package ownership gate failed", callbackFailure.get());
      }
      var observed = checkNotNull(observation.get());
      var pager = checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
      assertThat(
              ValueWithMetadata.justValue(
                  productionNode(id).getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(observed.handle());
      assertThat(observed.node().getVersion()).isEqualTo(observed.version());
      assertThat(pager.snapshot().deserializations()).isGreaterThan(0);
      assertThat(pager.snapshot().labelTransferFailures()).isEqualTo(0);
      assertThat(pager.snapshot().failures()).isEqualTo(0);
      assertThat(spawns.get()).isEqualTo(1);
      assertThat(hasConfiguredSibling("//" + id.getPackageFragment() + ":late_files")).isTrue();
      try (var lease = checkNotNull(observed.handle().acquireResident())) {
        Package pkg = lease.value().getPackage();
        assertThat(((OutputFile) pkg.getTarget("produced.txt")).getGeneratingRule())
            .isSameInstanceAs(pkg.getTarget("produce"));
        observed
            .labels()
            .forEach(
                (name, label) ->
                    assertThat(checkNotNull(pkg.getTargetOrNull(name)).getLabel())
                        .isSameInstanceAs(label));
      }
      assertOutput(EARLY, "package-payload\n");
      assertOutput(LATE, "package-payload\n");
    } finally {
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
    }
  }

  @Test(timeout = 180000)
  public void productionPackageResultPinsCoverFinalObserversAndThenAllowAutomaticEviction()
      throws Exception {
    enableLifecycleOptions();
    addOptions("--experimental_skywalker_page_package_values");
    PackageIdentifier id = PackageIdentifier.createInMainRepo("roots/a");
    writeFixture(id, true);
    var observation = new AtomicReference<ProductionObservation>();
    var callbackFailure = new AtomicReference<Throwable>();
    var visits = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ProgressEvent event) {
            if (!event.event().equals("request_completed")) {
              return;
            }
            try {
              var observed = observeProductionPackage(id);
              observation.set(observed);
              observed.handle().durableReady().get(30, TimeUnit.SECONDS);
              var pager =
                  checkNotNull(getSkyframeExecutor().getSkyWalkerPackageValuePagerForTesting());
              pager.setEncodedResidentTargetBytes(0);
              GcFinalization.awaitDone(() -> !observed.handle().isResident());
              for (var original : observed.original()) {
                GcFinalization.awaitClear(original);
              }
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }
        });
    productionObserverCheck =
        () -> {
          var observed = checkNotNull(observation.get());
          var owner = checkNotNull(getSkyframeExecutor().getSkyWalkerResultTargetsForTesting());
          assertThat(getSkyframeExecutor().getSkyWalkerRequest()).isNull();
          assertThat(owner.isClosedForTesting()).isFalse();
          assertThat(observed.handle().tryEvict()).isFalse();
          try (var lease = checkNotNull(observed.handle().acquireResident())) {
            assertThat(
                    checkNotNull(
                            owner.targetsForTesting().get(Label.parseCanonicalUnchecked(EARLY)))
                        .getPackage())
                .isSameInstanceAs(lease.value().getPackage());
          }
          visits.incrementAndGet();
        };
    try {
      buildTarget(EARLY, LATE);
      if (callbackFailure.get() != null) {
        throw new AssertionError("Production package handoff gate failed", callbackFailure.get());
      }
      assertThat(visits.get()).isEqualTo(2);
      assertThat(getSkyframeExecutor().getSkyWalkerResultTargetsForTesting()).isNull();
      var handle = checkNotNull(observation.get()).handle();
      GcFinalization.awaitDone(() -> !handle.isResident());
    } finally {
      productionObserverCheck = null;
      getSkyframeExecutor().closeSkyWalkerPackageValuePaging();
    }
  }

  private InMemoryNodeEntry productionNode(PackageIdentifier id) {
    return checkNotNull(getSkyframeExecutor().getEvaluator().getInMemoryGraph().getIfPresent(id));
  }

  private ProductionObservation observeProductionPackage(PackageIdentifier id) {
    var node = productionNode(id);
    var raw = node.getValueMaybeWithMetadataNonBlocking();
    var handle = (SkyWalkerPackageValuePager.Handle) ValueWithMetadata.justValue(raw);
    try (var lease = checkNotNull(handle.acquireResident())) {
      var value = lease.value();
      var pkg = value.getPackage();
      var labels = ImmutableMap.<String, Label>builder();
      pkg.getTargets().forEach(target -> labels.put(target.getName(), target.getLabel()));
      return new ProductionObservation(
          handle,
          node,
          node.getVersion(),
          ImmutableSet.copyOf(node.getDirectDeps()),
          ValueWithMetadata.getEvents(raw),
          ImmutableList.of(
              new WeakReference<>(value),
              new WeakReference<>(pkg),
              new WeakReference<>(pkg.getTargetOrNull("produce")),
              new WeakReference<>(pkg.getTargetOrNull("source.txt")),
              new WeakReference<>(pkg.getTargetOrNull("produced.txt"))),
          labels.buildOrThrow());
    }
  }

  private record ProductionObservation(
      SkyWalkerPackageValuePager.Handle handle,
      InMemoryNodeEntry node,
      Version version,
      ImmutableSet<SkyKey> deps,
      Object events,
      ImmutableList<WeakReference<?>> original,
      ImmutableMap<String, Label> labels) {}

  @Test(timeout = 180000)
  public void dependencyPackageClosureIsCollectedAndLateSiblingUsesHydratedGeneration()
      throws Exception {
    runPackageLifetimeProbe(/* discoveredPackage= */ false, /* holdConfiguredEvent= */ false);
  }

  @Test(timeout = 180000)
  public void discoveredPackageIsReleasedAfterCursorExhaustionAndLateSiblingHydrates()
      throws Exception {
    runPackageLifetimeProbe(/* discoveredPackage= */ true, /* holdConfiguredEvent= */ false);
  }

  @Test(timeout = 180000)
  public void discoveredPackageIsCollectedWhileBepTransportRetainsConfiguredEvent()
      throws Exception {
    runPackageLifetimeProbe(/* discoveredPackage= */ true, /* holdConfiguredEvent= */ true);
  }

  @Test(timeout = 180000)
  public void resultTargetPackageIsPinnedThroughFinalRuntimeObserversThenReleased()
      throws Exception {
    runResultHandoffProbe(
        /* resetInObserver= */ false, /* failInObserver= */ false, /* failCleanup= */ false);
  }

  @Test(timeout = 180000)
  public void resultTargetPinsSurviveGraphResetUntilFinalRuntimeObserver() throws Exception {
    runResultHandoffProbe(
        /* resetInObserver= */ true, /* failInObserver= */ false, /* failCleanup= */ false);
  }

  @Test(timeout = 180000)
  public void finalRuntimeObserverFailureStillReleasesResultTargetPins() throws Exception {
    runResultHandoffProbe(
        /* resetInObserver= */ false, /* failInObserver= */ true, /* failCleanup= */ false);
  }

  @Test(timeout = 180000)
  public void observerFailureRemainsPrimaryWhenResultLeaseCleanupAlsoFails() throws Exception {
    runResultHandoffProbe(
        /* resetInObserver= */ false, /* failInObserver= */ true, /* failCleanup= */ true);
  }

  private void runResultHandoffProbe(
      boolean resetInObserver, boolean failInObserver, boolean failCleanup) throws Exception {
    enableLifecycleOptions();
    PackageIdentifier packageId = PackageIdentifier.createInMainRepo("roots/a");
    writeFixture(packageId, true);
    var callbackFailure = new AtomicReference<Throwable>();
    var gateCount = new AtomicInteger();
    try (var session = new PackageTestSession(packageId)) {
      session.enablePublications(true);
      handoffObserver = new HandoffObserver(session, resetInObserver, failInObserver, failCleanup);
      runtimeWrapper.registerSubscriber(
          new Object() {
            @Subscribe
            public void completed(ProgressEvent event) {
              if (!event.event().equals("request_completed")) {
                return;
              }
              try {
                StoredPackage stored = session.generation(0);
                stored.durable.get(30, TimeUnit.SECONDS);
                assertThat(stored.tryEvict()).isTrue();
                for (WeakReference<?> original : stored.originalClosure) {
                  GcFinalization.awaitClear(original);
                }
                gateCount.incrementAndGet();
              } catch (Exception | AssertionError failure) {
                callbackFailure.compareAndSet(null, failure);
              }
            }
          });
      if (failInObserver) {
        assertThat(assertThrows(IllegalStateException.class, () -> buildTarget(EARLY, LATE)))
            .isSameInstanceAs(handoffObserver.injectedFailure);
        if (failCleanup) {
          assertThat(handoffObserver.injectedFailure.getSuppressed())
              .asList()
              .containsExactly(handoffObserver.injectedCleanupFailure);
        } else {
          assertThat(handoffObserver.injectedFailure.getSuppressed()).isEmpty();
        }
      } else {
        buildTarget(EARLY, LATE);
      }
      if (callbackFailure.get() != null) {
        throw new AssertionError("Cold result-handoff gate failed", callbackFailure.get());
      }
      assertThat(gateCount.get()).isEqualTo(1);
      assertThat(handoffObserver.visits)
          .containsExactly("afterCommand", "commandComplete")
          .inOrder();
      StoredPackage stored = session.generation(0);
      assertThat(stored.hydrations.get()).isEqualTo(1);
      assertThat(stored.synchronousColdReads.get()).isEqualTo(0);
      assertThat(stored.residentReaders()).isEqualTo(0);
      if (failCleanup) {
        // A thrown close cannot certify release. The fixture throws after releasing its pin;
        // retain the ambiguous owner until an idempotent lifecycle retry confirms retirement.
        assertThat(getSkyframeExecutor().getSkyWalkerResultTargetsForTesting())
            .isSameInstanceAs(handoffObserver.owner);
        assertThat(checkNotNull(handoffObserver.owner).isClosedForTesting()).isFalse();
        getSkyframeExecutor().finishSkyWalkerResultTargets();
      }
      assertThat(getSkyframeExecutor().getSkyWalkerResultTargetsForTesting()).isNull();
      assertThat(checkNotNull(handoffObserver.owner).isClosedForTesting()).isTrue();
      // A redundant lifecycle cleanup is harmless and cannot decrement the released lease twice.
      getSkyframeExecutor().finishSkyWalkerResultTargets();
      assertThat(stored.residentReaders()).isEqualTo(0);
      assertThat(stored.tryEvict()).isTrue();
      for (WeakReference<?> decoded : handoffObserver.decodedClosure) {
        GcFinalization.awaitClear(decoded);
      }
    } finally {
      handoffObserver = null;
    }
  }

  /**
   * An actual runtime module observer, retaining the native handoff's Target until its last call.
   */
  private final class HandoffObserver {
    private final PackageTestSession session;
    private final boolean resetInObserver;
    private final boolean failInObserver;
    private final boolean failCleanup;
    private final IllegalStateException injectedFailure =
        new IllegalStateException("observer failure");
    private final IllegalStateException injectedCleanupFailure =
        new IllegalStateException("lease cleanup failure");
    private final List<String> visits = new ArrayList<>();
    private ImmutableList<WeakReference<?>> decodedClosure = ImmutableList.of();
    @Nullable private ResultTargets owner;
    @Nullable private Target target;

    HandoffObserver(
        PackageTestSession session,
        boolean resetInObserver,
        boolean failInObserver,
        boolean failCleanup) {
      this.session = session;
      this.resetInObserver = resetInObserver;
      this.failInObserver = failInObserver;
      this.failCleanup = failCleanup;
    }

    void afterCommand() {
      owner = checkNotNull(getSkyframeExecutor().getSkyWalkerResultTargetsForTesting());
      target = checkNotNull(owner.targetsForTesting().get(Label.parseCanonicalUnchecked(EARLY)));
      assertPinned();
      visits.add("afterCommand");
    }

    void commandComplete() {
      try {
        if (resetInObserver) {
          // Runtime can reset the graph before module.commandComplete. Result ownership is
          // independent of that graph, and cannot end while this observer still owns the Target.
          getSkyframeExecutor().resetEvaluator();
        }
        assertPinned();
        visits.add("commandComplete");
        if (failCleanup) {
          session.generation(0).leaseCloseFailureForTesting = injectedCleanupFailure;
        }
        if (failInObserver) {
          throw injectedFailure;
        }
      } finally {
        target = null;
      }
    }

    private void assertPinned() {
      StoredPackage stored = session.generation(0);
      assertThat(getSkyframeExecutor().getSkyWalkerRequest()).isNull();
      assertThat(checkNotNull(owner).isClosedForTesting()).isFalse();
      // Both native callers of request.targets() must reuse a single package lease.
      assertThat(stored.residentReaders()).isEqualTo(1);
      assertThat(stored.tryEvict()).isFalse();
      try (var lease = checkNotNull(stored.acquireResident())) {
        PackageValue value = (PackageValue) lease.value();
        Package pkg = value.getPackage();
        assertThat(checkNotNull(target).getPackage()).isSameInstanceAs(pkg);
        assertThat(owner.targetsForTesting().get(target.getLabel())).isSameInstanceAs(target);
        decodedClosure =
            ImmutableList.of(
                new WeakReference<>(value),
                new WeakReference<>(pkg),
                new WeakReference<>(pkg.getTargetOrNull("produce")),
                new WeakReference<>(pkg.getTargetOrNull("source.txt")),
                new WeakReference<>(pkg.getTargetOrNull("produced.txt")));
      }
      assertThat(stored.residentReaders()).isEqualTo(1);
    }
  }

  @Test(timeout = 180000)
  public void coldPackageRemainsReadableAcrossSkyWalkerAndPublicationHookOnOffOn()
      throws Exception {
    enableLifecycleOptions();
    writeLifecycleFixture();
    AtomicInteger spawns = countPayloadProducerSpawns();
    try (var session = new PackageTestSession()) {
      session.enablePublications(true);
      buildTarget(EARLY);
      StoredPackage stored = session.generation(0);
      InMemoryNodeEntry originalNode = payloadNode();
      Version originalVersion = originalNode.getVersion();
      stored.durable.get(30, TimeUnit.SECONDS);
      assertThat(stored.tryEvict()).isTrue();
      for (WeakReference<?> original : stored.originalClosure) {
        GcFinalization.awaitClear(original);
      }

      int beforeDisabled = stored.hydrations.get();
      session.enablePublications(false);
      addOptions("--noexperimental_skywalker");
      buildTarget(LATE);
      assertThat(stored.hydrations.get()).isGreaterThan(beforeDisabled);
      assertThat(payloadNode()).isSameInstanceAs(originalNode);
      assertThat(payloadNode().getVersion()).isEqualTo(originalVersion);
      assertThat(ValueWithMetadata.justValue(payloadNode().getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(stored);

      assertThat(stored.tryEvict()).isTrue();
      int beforeEnabled = stored.hydrations.get();
      session.enablePublications(true);
      addOptions("--experimental_skywalker");
      buildTarget("//roots/zz:latest");
      assertThat(stored.hydrations.get()).isGreaterThan(beforeEnabled);
      assertThat(session.generationCount()).isEqualTo(1);
      assertThat(payloadNode()).isSameInstanceAs(originalNode);
      assertThat(payloadNode().getVersion()).isEqualTo(originalVersion);
      assertThat(ValueWithMetadata.justValue(payloadNode().getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(stored);
      assertThat(spawns.get()).isEqualTo(1);
      for (String target : List.of(EARLY, LATE, "//roots/zz:latest")) {
        assertOutput(target, "package-payload\n");
      }
    }
  }

  @Test(timeout = 180000)
  public void dirtyBuildFilePublishesNewPackageGenerationAndNeverRestoresRetiredGeneration()
      throws Exception {
    enableLifecycleOptions();
    writeLifecycleFixture();
    AtomicInteger spawns = countPayloadProducerSpawns();
    try (var session = new PackageTestSession()) {
      session.enablePublications(true);
      buildTarget(EARLY);
      StoredPackage first = session.generation(0);
      Version firstVersion = payloadNode().getVersion();
      first.durable.get(30, TimeUnit.SECONDS);
      assertThat(first.tryEvict()).isTrue();
      for (WeakReference<?> original : first.originalClosure) {
        GcFinalization.awaitClear(original);
      }

      // The native filesystem differencer, package loader and analysis invalidation own this
      // transition. Do not delete graph nodes or inject a synthetic dirty mark to make it pass.
      write("payload/BUILD", lifecyclePackageContents("echo generation-two > $@"));
      buildTarget(EARLY);
      assertThat(session.generationCount()).isEqualTo(2);
      StoredPackage second = session.generation(1);
      assertThat(second).isNotSameInstanceAs(first);
      assertThat(second.storeKey).isNotEqualTo(first.storeKey);
      assertThat(payloadNode().getVersion()).isNotEqualTo(firstVersion);
      assertThat(ValueWithMetadata.justValue(payloadNode().getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(second);
      second.durable.get(30, TimeUnit.SECONDS);
      assertOutput(EARLY, "generation-two\n");
      assertThat(spawns.get()).isEqualTo(2);

      // Native evaluation has replaced the old package generation. Retiring its test handle makes
      // any subsequent stale-reference read fail, rather than quietly reviving the old BUILD data.
      first.close();
      Version secondVersion = payloadNode().getVersion();
      assertThat(second.tryEvict()).isTrue();
      for (WeakReference<?> original : second.originalClosure) {
        GcFinalization.awaitClear(original);
      }
      buildTarget(LATE);
      assertThat(session.generationCount()).isEqualTo(2);
      assertThat(second.hydrations.get()).isGreaterThan(0);
      assertThat(payloadNode().getVersion()).isEqualTo(secondVersion);
      assertThat(ValueWithMetadata.justValue(payloadNode().getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(second);
      assertOutput(LATE, "generation-two\n");
      assertThat(spawns.get()).isEqualTo(2);
    }
  }

  private void enableLifecycleOptions() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
  }

  private void writeLifecycleFixture() throws Exception {
    writeFixture(PAYLOAD, false);
    write("payload/BUILD", lifecyclePackageContents("cat $(SRCS) > $@"));
    write(
        "roots/zz/BUILD",
        "genrule(name='latest', srcs=['//payload:third_files'], outs=['latest.txt'], cmd='cat"
            + " $(SRCS) > $@')");
  }

  private static String lifecyclePackageContents(String command) {
    return """
    package(default_visibility = ["//visibility:public"])
    genrule(name = "produce", srcs = ["source.txt"], outs = ["produced.txt"], cmd = "%s")
    filegroup(name = "early_files", srcs = [":produce"])
    filegroup(name = "late_files", srcs = [":produce"])
    filegroup(name = "third_files", srcs = [":produce"])
    """
        .formatted(command);
  }

  private AtomicInteger countPayloadProducerSpawns() {
    var count = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(output -> output.getExecPathString().endsWith("/payload/produced.txt"))) {
              count.incrementAndGet();
            }
          }
        });
    return count;
  }

  private InMemoryNodeEntry payloadNode() {
    return checkNotNull(
        getSkyframeExecutor().getEvaluator().getInMemoryGraph().getIfPresent(PAYLOAD));
  }

  private void assertOutput(String target, String expected) throws Exception {
    assertThat(
            FileSystemUtils.readContentAsLatin1(
                Iterables.getOnlyElement(getArtifacts(target)).getPath()))
        .isEqualTo(expected);
  }

  private ObjectCodecs packageCodecs() {
    var serializer =
        new NativePackageSerializer(
            runtimeWrapper.getRuntime().getRuleClassProvider(), "native-package-lifetime-test-v1");
    return new ObjectCodecs(
        AutoRegistry.get().getBuilder().addReferenceConstant(fileSystem).build(),
        ImmutableClassToInstanceMap.builder()
            .put(FileSystem.class, fileSystem)
            .put(RootCodecDependencies.class, new RootCodecDependencies())
            .put(PackageCodecDependencies.class, new SimplePackageCodecDependencies(serializer))
            .build());
  }

  /**
   * Owns the test's store across commands; publication off never closes existing graph references.
   */
  private final class PackageTestSession implements AutoCloseable {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final SqliteCompletionStore store;
    private final ObjectCodecs codecs = packageCodecs();
    private final List<StoredPackage> generations = new ArrayList<>();
    private final PackageIdentifier packageId;

    PackageTestSession() throws IOException {
      this(PAYLOAD);
    }

    PackageTestSession(PackageIdentifier packageId) throws IOException {
      this.packageId = packageId;
      store =
          SqliteCompletionStore.open(
              java.nio.file.Path.of(
                  getOutputBase().getRelative("package-lifecycle-probe.sqlite").getPathString()),
              8L << 20,
              512);
    }

    void enablePublications(boolean enabled) {
      getSkyframeExecutor().setPackageValueDecoratorForTesting(enabled ? this::publish : null);
    }

    private synchronized SkyValue publish(PackageIdentifier id, PackageValue value) {
      if (!id.equals(packageId)) {
        return value;
      }
      var created =
          new StoredPackage(
              value, codecs, store, io, "test-generation-" + (generations.size() + 1));
      generations.add(created);
      created.publishAsync();
      return created;
    }

    synchronized StoredPackage generation(int index) {
      return generations.get(index);
    }

    synchronized int generationCount() {
      return generations.size();
    }

    @Override
    public void close() throws Exception {
      enablePublications(false);
      getSkyframeExecutor().resetEvaluator();
      io.shutdown();
      boolean terminated =
          Uninterruptibles.awaitTerminationUninterruptibly(io, 30, TimeUnit.SECONDS);
      if (!terminated) {
        io.shutdownNow();
        throw new AssertionError(
            "Package lifecycle I/O did not drain; SQLite remains owned by worker");
      }
      for (StoredPackage generation : generations) {
        generation.close();
      }
      store.close();
    }
  }

  private void runPackageLifetimeProbe(boolean discoveredPackage, boolean holdConfiguredEvent)
      throws Exception {
    PackageIdentifier packageId =
        discoveredPackage ? PackageIdentifier.createInMainRepo("roots/a") : PAYLOAD;
    String sibling = "//" + packageId.getPackageFragment() + ":late_files";
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
    writeFixture(packageId, discoveredPackage);
    HeldConfiguredEventTransport transport =
        holdConfiguredEvent ? installHeldConfiguredEventTransport() : null;
    var codecs = packageCodecs();
    ExecutorService io = Executors.newSingleThreadExecutor();
    var reference = new AtomicReference<StoredPackage>();
    var packagePublications = new AtomicInteger();
    var producerSpawns = new AtomicInteger();
    var earlyCompleted = new AtomicBoolean();
    var gateCount = new AtomicInteger();
    var cursorPinChecks = new AtomicInteger();
    var callbackFailure = new AtomicReference<Throwable>();
    var originalNode = new AtomicReference<InMemoryNodeEntry>();
    var originalVersion = new AtomicReference<Version>();
    var originalDeps = new AtomicReference<ImmutableSet<SkyKey>>();
    var originalEvents = new AtomicReference<Object>();
    var store =
        SqliteCompletionStore.open(
            java.nio.file.Path.of(
                getOutputBase().getRelative("package-probe.sqlite").getPathString()),
            8L << 20,
            512);
    try {
      getSkyframeExecutor()
          .setPackageValueDecoratorForTesting(
              (id, value) -> {
                if (!id.equals(packageId)) {
                  return value;
                }
                packagePublications.incrementAndGet();
                StoredPackage created = new StoredPackage(value, codecs, store, io);
                assertThat(reference.compareAndSet(null, created)).isTrue();
                created.publishAsync();
                return created;
              });
      runtimeWrapper.registerSubscriber(
          new Object() {
            @Subscribe
            public void spawned(SpawnExecutedEvent event) {
              if (event.getSpawn().getOutputFiles().stream()
                  .anyMatch(
                      output ->
                          output
                              .getExecPathString()
                              .endsWith("/" + packageId.getPackageFragment() + "/produced.txt"))) {
                producerSpawns.incrementAndGet();
              }
            }

            @Subscribe
            public void progress(ProgressEvent event) {
              try {
                if (discoveredPackage
                    && event.event().equals("package_loaded")
                    && event.subject().equals(packageId.toString())) {
                  StoredPackage stored = checkNotNull(reference.get());
                  stored.durable.get(30, TimeUnit.SECONDS);
                  // This callback precedes target admission, so discovery is the sole native
                  // reader.
                  assertThat(stored.residentReaders()).isEqualTo(1);
                  assertThat(stored.tryEvict()).isFalse();
                  cursorPinChecks.incrementAndGet();
                }
                if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
                  earlyCompleted.set(true);
                }
                if (!event.event().equals("before_directory")
                    || !event.subject().equals("roots/z")) {
                  return;
                }
                gateCount.incrementAndGet();
                assertThat(earlyCompleted.get()).isTrue();
                if (transport != null) {
                  transport.assertHoldingEarlyEvent();
                }
                assertThat(hasConfiguredSibling(sibling)).isFalse();
                StoredPackage stored = checkNotNull(reference.get());
                stored.durable.get(30, TimeUnit.SECONDS);
                InMemoryNodeEntry node =
                    checkNotNull(
                        getSkyframeExecutor()
                            .getEvaluator()
                            .getInMemoryGraph()
                            .getIfPresent(packageId));
                assertThat(node.isDone()).isTrue();
                originalNode.set(node);
                originalVersion.set(node.getVersion());
                originalDeps.set(ImmutableSet.copyOf(node.getDirectDeps()));
                SkyValue raw = node.getValueMaybeWithMetadataNonBlocking();
                originalEvents.set(ValueWithMetadata.getEvents(raw));
                assertThat(ValueWithMetadata.justValue(raw)).isSameInstanceAs(stored);
                var reverseDeps = ImmutableSet.copyOf(node.getReverseDepsForDoneEntry());
                try (var lease = checkNotNull(stored.acquireResident())) {
                  assertThat(stored.tryEvict()).isFalse();
                }
                assertThat(stored.tryEvict()).isTrue();
                // Native consumers may retain labels after releasing every package-owned object.
                // A cold label lookup must preserve those identities without hydrating the package.
                stored.originalLabels.forEach(
                    (name, label) ->
                        assertThat(Label.createUnvalidated(packageId, name))
                            .isSameInstanceAs(label));
                // Every entry is weak: retaining even one Rule would keep the whole package alive.
                for (WeakReference<?> weak : stored.originalClosure) {
                  GcFinalization.awaitClear(weak);
                }
                assertThat(node.isDone()).isTrue();
                assertThat(node.getVersion()).isEqualTo(originalVersion.get());
                assertThat(ImmutableSet.copyOf(node.getDirectDeps())).isEqualTo(originalDeps.get());
                assertThat(ImmutableSet.copyOf(node.getReverseDepsForDoneEntry()))
                    .isEqualTo(reverseDeps);
                assertThat(ValueWithMetadata.getEvents(node.getValueMaybeWithMetadataNonBlocking()))
                    .isSameInstanceAs(originalEvents.get());
                assertThat(stored.hydrations.get()).isEqualTo(0);
                if (transport != null) {
                  // The native streamer already forwarded this event, but the transport has not
                  // converted it yet. Conversion must still produce exact fields after package GC.
                  transport.releaseAndCheckEarlyEvent();
                }
              } catch (Exception | AssertionError failure) {
                callbackFailure.compareAndSet(null, failure);
              }
            }
          });

      try {
        if (discoveredPackage) {
          buildTarget(EARLY, LATE);
        } else {
          buildTarget("//roots/...");
        }
        if (callbackFailure.get() != null) {
          throw new AssertionError("Package lifetime gate failed", callbackFailure.get());
        }
        StoredPackage stored = checkNotNull(reference.get());
        assertThat(gateCount.get()).isEqualTo(1);
        assertThat(cursorPinChecks.get()).isEqualTo(discoveredPackage ? 1 : 0);
        if (transport != null) {
          assertThat(transport.released.get()).isTrue();
          assertThat(transport.failure.get()).isNull();
        }
        assertThat(packagePublications.get()).isEqualTo(1);
        assertThat(producerSpawns.get()).isEqualTo(1);
        assertThat(stored.hydrations.get()).isEqualTo(1);
        assertThat(stored.synchronousColdReads.get()).isEqualTo(0);
        assertThat(hasConfiguredSibling(sibling)).isTrue();
        InMemoryNodeEntry node =
            getSkyframeExecutor().getEvaluator().getInMemoryGraph().getIfPresent(packageId);
        assertThat(node).isSameInstanceAs(originalNode.get());
        assertThat(node.isDone()).isTrue();
        assertThat(node.getVersion()).isEqualTo(originalVersion.get());
        assertThat(ImmutableSet.copyOf(node.getDirectDeps())).isEqualTo(originalDeps.get());
        assertThat(ValueWithMetadata.getEvents(node.getValueMaybeWithMetadataNonBlocking()))
            .isSameInstanceAs(originalEvents.get());
        try (var lease = checkNotNull(stored.acquireResident())) {
          Package pkg = ((PackageValue) lease.value()).getPackage();
          Rule producer = (Rule) pkg.getTarget("produce");
          OutputFile output = (OutputFile) pkg.getTarget("produced.txt");
          assertThat(output.getGeneratingRule()).isSameInstanceAs(producer);
          assertThat(Iterables.getOnlyElement(producer.getOutputFiles())).isSameInstanceAs(output);
          assertThat(pkg.getTarget("late_files").getPackageoid()).isSameInstanceAs(pkg);
          stored.originalLabels.forEach(
              (name, label) ->
                  assertThat(checkNotNull(pkg.getTargetOrNull(name)).getLabel())
                      .isSameInstanceAs(label));
        }
        for (String target : List.of(EARLY, LATE)) {
          assertThat(
                  FileSystemUtils.readContentAsLatin1(
                      Iterables.getOnlyElement(getArtifacts(target)).getPath()))
              .isEqualTo("package-payload\n");
        }
      } finally {
        // Retire this test-owned service only after discarding graph ownership.
        getSkyframeExecutor().setPackageValueDecoratorForTesting(null);
        getSkyframeExecutor().resetEvaluator();
        io.shutdown();
        assertThat(Uninterruptibles.awaitTerminationUninterruptibly(io, 30, TimeUnit.SECONDS))
            .isTrue();
        if (reference.get() != null) {
          reference.get().close();
        }
      }
    } finally {
      io.shutdownNow();
      // A timed-out operation still owns SQLite. Never close it underneath an active worker.
      if (io.isTerminated()) {
        store.close();
      }
    }
  }

  private boolean hasConfiguredSibling(String sibling) {
    return getSkyframeExecutor().getEvaluator().getInMemoryGraph().getAllNodeEntries().stream()
        .anyMatch(
            node ->
                node.getKey() instanceof ConfiguredTargetKey key
                    && key.getLabel().toString().equals(sibling)
                    && node.isDone());
  }

  private void writeFixture(PackageIdentifier packageId, boolean discoveredPackage)
      throws Exception {
    String path = packageId.getPackageFragment().getPathString();
    write(path + "/source.txt", "package-payload");
    String packageContents =
        """
        package(default_visibility = ["//visibility:public"])
        genrule(name = "produce", srcs = ["source.txt"], outs = ["produced.txt"], cmd = "cat $(SRCS) > $@")
        filegroup(name = "early_files", srcs = [":produce"])
        filegroup(name = "late_files", srcs = [":produce"])
        """;
    if (discoveredPackage) {
      packageContents +=
          "genrule(name='early', tags=['skywalker-observer', 'second-tag'], srcs=[':early_files'],"
              + " outs=['early.txt'], cmd='cat $(SRCS) > $@')\n";
    } else {
      write(
          "roots/a/BUILD",
          "genrule(name='early', srcs=['//payload:early_files'], outs=['early.txt'], cmd='cat"
              + " $(SRCS) > $@')");
    }
    write(path + "/BUILD", packageContents);
    write(
        "roots/z/BUILD",
        "genrule(name='late', srcs=['//"
            + path
            + ":late_files'], outs=['late.txt'], cmd='cat $(SRCS) > $@')");
  }

  private HeldConfiguredEventTransport installHeldConfiguredEventTransport() {
    var namer = new CountingArtifactGroupNamer();
    var transport = new HeldConfiguredEventTransport(namer);
    var streamer =
        new BuildEventStreamer.Builder()
            .artifactGroupNamer(namer)
            .buildEventTransports(ImmutableSet.of(transport))
            .besStreamOptions(Options.getDefaults(BuildEventStreamOptions.class))
            .oomMessage("package lifetime test")
            .build();
    streamer.registerOutErrProvider(
        new BuildEventStreamer.OutErrProvider() {
          @Override
          public Iterable<String> getOut() {
            return ImmutableList.of();
          }

          @Override
          public Iterable<String> getErr() {
            return ImmutableList.of();
          }
        });
    runtimeWrapper.registerSubscriber(streamer);
    return transport;
  }

  /** A real native streamer sink that delays conversion of one event, without blocking a worker. */
  private static final class HeldConfiguredEventTransport implements BuildEventTransport {
    private final BuildEventContext context;
    private final AtomicBoolean released = new AtomicBoolean();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final SettableFuture<Void> closed = SettableFuture.create();
    private boolean closeRequested;
    @Nullable private TargetConfiguredEvent held;
    private ImmutableList<BuildEventStreamProtos.BuildEventId> children;
    private ImmutableList<BuildEventStreamProtos.BuildEventId> configurations;

    HeldConfiguredEventTransport(CountingArtifactGroupNamer namer) {
      context =
          new BuildEventContext() {
            @Override
            public ArtifactGroupNamer artifactGroupNamer() {
              return namer;
            }

            @Override
            public PathConverter pathConverter() {
              return path -> path.getPathString();
            }

            @Override
            public BuildEventProtocolOptions getOptions() {
              return Options.getDefaults(BuildEventProtocolOptions.class);
            }
          };
    }

    @Override
    public String name() {
      return "held-configured-event";
    }

    @Override
    public boolean mayBeSlow() {
      return false;
    }

    @Override
    public BesUploadMode getBesUploadMode() {
      return BesUploadMode.WAIT_FOR_UPLOAD_COMPLETE;
    }

    @Override
    public BuildEventArtifactUploader getUploader() {
      return null;
    }

    @Override
    public synchronized ListenableFuture<Void> close() {
      closeRequested = true;
      if (held == null) {
        closed.set(null);
      }
      return Futures.nonCancellationPropagating(closed);
    }

    @Override
    public synchronized void sendBuildEvent(BuildEvent event) {
      try {
        if (event instanceof TargetConfiguredEvent configured
            && event
                .getEventId()
                .equals(BuildEventIdUtil.targetConfigured(Label.parseCanonicalUnchecked(EARLY)))) {
          assertThat(held).isNull();
          assertThat(released.get()).isFalse();
          held = configured;
          children = configured.getChildrenEvents();
          configurations =
              configured.getConfigurations().stream()
                  .map(BuildEvent::getEventId)
                  .collect(ImmutableList.toImmutableList());
          return;
        }
        // Do not introduce artificial retention of unrelated events or their native payloads.
        event.asStreamProto(context);
      } catch (Exception | AssertionError error) {
        failure.compareAndSet(null, error);
      }
    }

    synchronized void assertHoldingEarlyEvent() {
      assertThat(failure.get()).isNull();
      assertThat(held).isNotNull();
      assertThat(released.get()).isFalse();
    }

    synchronized void releaseAndCheckEarlyEvent() {
      TargetConfiguredEvent event = checkNotNull(held);
      var proto = event.asStreamProto(context);
      assertThat(proto.getId())
          .isEqualTo(BuildEventIdUtil.targetConfigured(Label.parseCanonicalUnchecked(EARLY)));
      assertThat(proto.getChildrenList()).containsExactlyElementsIn(children).inOrder();
      assertThat(event.getConfigurations().stream().map(BuildEvent::getEventId).toList())
          .containsExactlyElementsIn(configurations)
          .inOrder();
      assertThat(proto.getConfigured().getTargetKind()).isEqualTo("genrule rule");
      // Native tags are orderIndependent and normalized before the event reads RawAttributeMapper.
      assertThat(proto.getConfigured().getTagList())
          .containsExactly("second-tag", "skywalker-observer")
          .inOrder();
      assertThat(proto.getConfigured().getActual()).isEmpty();
      assertThat(proto.getConfigured().getTestSize())
          .isEqualTo(BuildEventStreamProtos.TestSize.UNKNOWN);
      held = null;
      released.set(true);
      if (closeRequested) {
        closed.set(null);
      }
    }
  }

  /**
   * Manual reference scoped to this fixture: no queue, automatic eviction, or memory-bound claim.
   */
  private static final class StoredPackage implements SkyValueReference, AutoCloseable {
    private final PackageIdentifier packageId;
    private final CandidateKey storeKey;
    private final byte[] binding;
    private final ObjectCodecs codecs;
    private final SqliteCompletionStore store;
    private final ExecutorService io;
    private final ImmutableList<WeakReference<?>> originalClosure;
    // Labels have no back-reference to the Package. Deliberately keep them live across eviction.
    private final ImmutableMap<String, Label> originalLabels;
    private final SettableFuture<Void> durable = SettableFuture.create();
    private final AtomicInteger hydrations = new AtomicInteger();
    private final AtomicInteger synchronousColdReads = new AtomicInteger();
    @Nullable private PackageValue resident;
    @Nullable private SettableFuture<Void> loading;
    @Nullable private ListenableFuture<Void> loadingView;
    @Nullable private ReadyResult retained;
    @Nullable private Throwable failure;
    private boolean graphPublished;
    private int readers;
    @Nullable private RuntimeException leaseCloseFailureForTesting;
    private boolean hydrateAfterReadinessListenerForTesting;

    StoredPackage(
        PackageValue value, ObjectCodecs codecs, SqliteCompletionStore store, ExecutorService io) {
      this(value, codecs, store, io, "test-generation-1");
    }

    StoredPackage(
        PackageValue value,
        ObjectCodecs codecs,
        SqliteCompletionStore store,
        ExecutorService io,
        String generation) {
      this.resident = value;
      this.codecs = codecs;
      this.store = store;
      this.io = io;
      Package pkg = value.getPackage();
      this.packageId = pkg.getPackageIdentifier();
      this.storeKey = new CandidateKey(packageId.toString(), generation, "native-package-v2");
      this.binding =
          (packageId + ":" + generation + ":native-package-v2").getBytes(StandardCharsets.UTF_8);
      var labels = ImmutableMap.<String, Label>builder();
      pkg.getTargets().forEach(target -> labels.put(target.getName(), target.getLabel()));
      originalLabels = labels.buildOrThrow();
      originalClosure =
          ImmutableList.of(
              new WeakReference<>(value),
              new WeakReference<>(pkg),
              new WeakReference<>(checkNotNull(pkg.getTargetOrNull("produce"))),
              new WeakReference<>(checkNotNull(pkg.getTargetOrNull("source.txt"))),
              new WeakReference<>(checkNotNull(pkg.getTargetOrNull("produced.txt"))));
    }

    void publishAsync() {
      io.execute(
          () -> {
            try (var lease = checkNotNull(acquireResident());
                var batch = store.newBatch()) {
              byte[] bytes = codecs.serializeMemoized(lease.value()).toByteArray();
              assertThat(bytes.length).isLessThan(1 << 20);
              var valueDigest = batch.put(bytes, List.of());
              var certificate = batch.put(binding, List.of(valueDigest));
              ReadyResult ready = batch.complete(storeKey, valueDigest, certificate);
              batch.commit();
              synchronized (this) {
                retained = ready;
              }
            } catch (Exception | AssertionError error) {
              synchronized (this) {
                failure = error;
              }
              durable.setException(error);
              return;
            }
            durable.set(null);
          });
    }

    @Override
    public synchronized Lease acquireResident() {
      if (failure != null) {
        throw new UnavailableException("package test reference failed", failure);
      }
      if (resident == null) {
        return null;
      }
      readers++;
      return new PackageLease(resident);
    }

    private final class PackageLease implements Lease {
      @Nullable private PackageValue value;

      PackageLease(PackageValue value) {
        this.value = value;
      }

      @Override
      public SkyValue value() {
        return checkNotNull(value);
      }

      @Override
      public void close() {
        synchronized (StoredPackage.this) {
          if (value != null) {
            value = null;
            readers--;
            if (leaseCloseFailureForTesting != null) {
              throw leaseCloseFailureForTesting;
            }
          }
        }
      }
    }

    @Override
    public synchronized ListenableFuture<Void> requestResident() {
      if (resident != null) {
        return Futures.immediateVoidFuture();
      }
      if (loading == null) {
        loading = SettableFuture.create();
        loadingView = Futures.nonCancellationPropagating(loading);
        if (hydrateAfterReadinessListenerForTesting) {
          var scheduled = new AtomicBoolean();
          loadingView =
              new SimpleForwardingListenableFuture<Void>(loadingView) {
                @Override
                public void addListener(Runnable listener, java.util.concurrent.Executor executor) {
                  super.addListener(listener, executor);
                  if (scheduled.compareAndSet(false, true)) {
                    io.execute(StoredPackage.this::hydrate);
                  }
                }
              };
        } else {
          io.execute(this::hydrate);
        }
      }
      return checkNotNull(loadingView);
    }

    private void hydrate() {
      try (var pin = store.lookup(storeKey).orElseThrow();
          var certificate = store.read(pin.candidate().certificate(), new ByteBudget(4096));
          var payload = store.read(pin.candidate().value(), new ByteBudget(2L << 20))) {
        byte[] observedBinding = new byte[certificate.bytes().remaining()];
        certificate.bytes().get(observedBinding);
        if (!Arrays.equals(observedBinding, binding)
            || !certificate.children().equals(List.of(pin.candidate().value()))
            || !payload.children().isEmpty()) {
          throw new IOException("package test binding mismatch");
        }
        byte[] bytes = new byte[payload.bytes().remaining()];
        payload.bytes().get(bytes);
        PackageValue value = (PackageValue) codecs.deserializeMemoized(bytes);
        synchronized (this) {
          resident = value;
          hydrations.incrementAndGet();
          checkNotNull(loading).set(null);
          loading = null;
        }
      } catch (Exception | AssertionError error) {
        synchronized (this) {
          failure = error;
          checkNotNull(loading).setException(error);
          loading = null;
        }
      }
    }

    @Override
    public synchronized void graphPublished(SkyKey key, Version version) {
      assertThat(key).isEqualTo(packageId);
      graphPublished = true;
    }

    boolean tryEvict() {
      var interner = Label.getLabelInterner();
      // Label-pool lookup takes its read lock before acquiring a resident lease. Take the write
      // lock before this monitor too; the reverse order could deadlock with a concurrent lookup.
      Lock transferLock = interner.getLockForLabelTransferToPool(packageId);
      transferLock.lock();
      try {
        synchronized (this) {
          if (!graphPublished
              || retained == null
              || !durable.isDone()
              || failure != null
              || readers != 0
              || resident == null) {
            return false;
          }
          // Publication removed these labels from the weak interner because the graph owned their
          // canonical instances. Transfer them back before making that owner cold. Any production
          // package paging policy must enforce this same ownership boundary, not just clear a
          // value.
          resident
              .getPackage()
              .getTargets()
              .forEach(
                  target ->
                      assertThat(interner.weakIntern(target.getLabel()))
                          .isSameInstanceAs(target.getLabel()));
          resident = null;
          return true;
        }
      } finally {
        transferLock.unlock();
      }
    }

    @Override
    public SkyValue readBlocking() {
      synchronized (this) {
        if (resident == null) {
          synchronousColdReads.incrementAndGet();
        }
      }
      return SkyValueReference.super.readBlocking();
    }

    synchronized int residentReaders() {
      return readers;
    }

    @Override
    public synchronized void close() {
      resident = null;
      if (retained != null) {
        retained.close();
        retained = null;
      }
      failure = new IOException("package test reference closed");
    }
  }
}
