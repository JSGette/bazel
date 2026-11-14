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
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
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
import com.google.devtools.build.lib.runtime.CountingArtifactGroupNamer;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ResultTargets;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skywalker.ByteBudget;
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

/** Manual ownership proofs for native packages; no production eviction policy. */
@RunWith(JUnit4.class)
public final class SkyWalkerPackagePagingIntegrationTest extends BuildIntegrationTestCase {
  private static final PackageIdentifier PAYLOAD = PackageIdentifier.createInMainRepo("payload");
  private static final String EARLY = "//roots/a:early";
  private static final String LATE = "//roots/z:late";
  @Nullable private HandoffObserver handoffObserver;

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder()
        .addBlazeModule(
            new BlazeModule() {
              @Override
              public void afterCommand() {
                if (handoffObserver != null) {
                  handoffObserver.afterCommand();
                }
              }

              @Override
              public void commandComplete() {
                if (handoffObserver != null) {
                  handoffObserver.commandComplete();
                }
              }
            });
  }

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
    @Nullable private ReadyResult retained;
    @Nullable private Throwable failure;
    private boolean graphPublished;
    private int readers;
    @Nullable private RuntimeException leaseCloseFailureForTesting;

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
        io.execute(this::hydrate);
      }
      return Futures.nonCancellationPropagating(loading);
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
