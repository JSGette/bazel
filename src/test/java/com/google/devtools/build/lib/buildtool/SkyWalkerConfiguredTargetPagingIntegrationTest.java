// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.skyframe.serialization.SerializationRegistrySetupHelpers.initializeAnalysisCodecRegistryBuilder;
import static com.google.devtools.build.lib.skyframe.serialization.SerializationRegistrySetupHelpers.makeReferenceConstants;
import static com.google.devtools.build.lib.skyframe.serialization.testutils.RoundTripping.fromBytesWithSkyframe;
import static com.google.devtools.build.lib.skyframe.serialization.testutils.RoundTripping.toBytesMemoizedAndBlocking;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.EventBus;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.ArtifactSerializationContext;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.SpawnExecutedEvent;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.analysis.PlatformOptions;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.configuredtargets.RuleConfiguredTarget;
import com.google.devtools.build.lib.buildtool.buildevent.BuildCompleteEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.compress.CompressionServiceImpl;
import com.google.devtools.build.lib.concurrent.safeexecutor.SafeExecutorOwner;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.RuleClassProvider;
import com.google.devtools.build.lib.pkgcache.PackagePathCodecDependencies;
import com.google.devtools.build.lib.skyframe.BuildDriverKey;
import com.google.devtools.build.lib.skyframe.BuildDriverValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skyframe.serialization.AsyncDeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.DeferredObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueCache;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueService;
import com.google.devtools.build.lib.skyframe.serialization.InMemoryFingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.PlatformConfigurationProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.analysis.DefaultPlatformConfigurationProvider;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ReadyResult;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.skyframe.InMemoryNodeEntry;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.build.skyframe.Version;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native delegation with a manual canonical filegroup page; no production CT serialization. */
@RunWith(JUnit4.class)
public final class SkyWalkerConfiguredTargetPagingIntegrationTest extends BuildIntegrationTestCase {
  private static final Label FILES = Label.parseCanonicalUnchecked("//payload:files");
  private static final String EARLY = "//roots/a:early";
  private static final String LATE = "//roots/z:late";

  @Test(timeout = 180000)
  public void dependencyFilegroupAndAliasesHydrateAfterOriginalClosureIsCollected()
      throws Exception {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--trim_test_configuration",
        "--experimental_retain_test_configuration_across_testonly",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
    writeFixture();
    ExecutorService io = Executors.newSingleThreadExecutor();
    var serializationExecutor = new SafeExecutorOwner(Executors.newFixedThreadPool(2));
    var compression = new CompressionServiceImpl();
    var reference = new AtomicReference<StoredConfiguredTarget>();
    var earlyCompleted = new AtomicBoolean();
    var gateCount = new AtomicInteger();
    var producerSpawns = new AtomicInteger();
    var callbackFailure = new AtomicReference<Throwable>();
    var originals = new LinkedHashMap<SkyKey, NodeObservation>();
    var store =
        SqliteCompletionStore.open(
            java.nio.file.Path.of(
                getOutputBase().getRelative("configured-target-probe.sqlite").getPathString()),
            8L << 20,
            512);
    try {
      getSkyframeExecutor()
          .setConfiguredTargetValueDecoratorForTesting(
              (key, value) -> {
                if (!key.getLabel().equals(FILES)) {
                  return value;
                }
                try {
                  synchronized (reference) {
                    // Only the canonical computation reaches this decorator with a raw value.
                    // Native delegated nodes must publish their own reference wrappers instead.
                    assertThat(key).isEqualTo(value.getConfiguredTarget().getLookupKey());
                    assertThat(reference.get()).isNull();
                    var stored =
                        new StoredConfiguredTarget(
                            (RuleConfiguredTargetValue) value,
                            staticCodecs(key),
                            store,
                            io,
                            serializationExecutor,
                            compression);
                    reference.set(stored);
                    stored.publishAsync();
                    return stored;
                  }
                } catch (Exception error) {
                  throw new AssertionError("Cannot publish native filegroup reference", error);
                }
              });
      runtimeWrapper.registerSubscriber(
          new Object() {
            @Subscribe
            public void spawned(SpawnExecutedEvent event) {
              if (event.getSpawn().getOutputFiles().stream()
                  .anyMatch(output -> output.getExecPathString().endsWith("/payload/later.txt"))) {
                producerSpawns.incrementAndGet();
              }
            }

            @Subscribe
            public void progress(ProgressEvent event) {
              try {
                if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
                  earlyCompleted.set(true);
                }
                if (!event.event().equals("before_directory")
                    || !event.subject().equals("roots/z")) {
                  return;
                }
                gateCount.incrementAndGet();
                assertThat(earlyCompleted.get()).isTrue();
                assertThat(hasConfiguredTarget(LATE)).isFalse();
                assertThat(producerSpawns.get()).isEqualTo(0);
                assertRegisteredProducerIsUnexecuted();
                StoredConfiguredTarget stored = checkNotNull(reference.get());
                stored.durable.get(30, TimeUnit.SECONDS);
                for (var entry :
                    getSkyframeExecutor().getEvaluator().getInMemoryGraph().getAllNodeEntries()) {
                  if (entry.getKey() instanceof ConfiguredTargetKey key
                      && key.getLabel().equals(FILES)) {
                    assertThat(entry.isDone()).isTrue();
                    var raw =
                        ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking());
                    if (key.equals(stored.canonicalKey)) {
                      assertThat(raw).isSameInstanceAs(stored);
                    } else {
                      assertThat(raw).isInstanceOf(SkyValueReference.class);
                      assertThat(raw).isNotSameInstanceAs(stored);
                      assertThat(key.getConfigurationKey())
                          .isNotEqualTo(stored.canonicalKey.getConfigurationKey());
                    }
                    originals.put(key, NodeObservation.of(entry));
                  }
                }
                assertThat(originals).containsKey(stored.canonicalKey);
                assertThat(originals.size()).isGreaterThan(1);
                assertDelegationChains(originals, stored.canonicalKey);
                assertThat(stored.publications.get()).isEqualTo(1);
                try (var lease = checkNotNull(stored.acquireResident())) {
                  assertThat(stored.tryEvict()).isFalse();
                }
                assertThat(stored.tryEvict()).isTrue();
                // Shared artifacts and nested sets remain legitimate action inputs. The enclosing
                // value, configured target, provider map and independent FileProvider must not.
                for (WeakReference<?> weak : stored.originalClosure) {
                  GcFinalization.awaitClear(weak);
                }
                originals.forEach((key, observation) -> observation.assertUnchanged());
                assertThat(stored.hydrations.get()).isEqualTo(0);
              } catch (Exception | AssertionError error) {
                callbackFailure.compareAndSet(null, error);
              }
            }
          });
      try {
        assertThat(buildTarget("//roots/...").getSuccess()).isTrue();
        if (callbackFailure.get() != null) {
          throw new AssertionError("Configured-target lifetime gate failed", callbackFailure.get());
        }
        StoredConfiguredTarget stored = checkNotNull(reference.get());
        assertThat(gateCount.get()).isEqualTo(1);
        assertThat(producerSpawns.get()).isEqualTo(1);
        assertThat(stored.hydrations.get()).isEqualTo(1);
        assertThat(stored.synchronousColdReads.get()).isEqualTo(0);
        assertThat(stored.deniedLookups.get()).isEqualTo(0);
        assertThat(stored.publications.get()).isEqualTo(1);
        assertThat(hasConfiguredTarget(LATE)).isTrue();
        originals.forEach((key, observation) -> observation.assertUnchanged());
        try (var lease = checkNotNull(stored.acquireResident())) {
          var value = (RuleConfiguredTargetValue) lease.value();
          var target = value.getConfiguredTarget();
          assertThat(target.getLookupKey()).isSameInstanceAs(stored.canonicalKey);
          assertThat(target.getLabel()).isSameInstanceAs(FILES);
          assertThat(value.getActions()).isEmpty();
          assertThat(value.getActions()).isSameInstanceAs(target.getActions());
          var artifact =
              Iterables.getOnlyElement(
                  target.getProvider(FileProvider.class).getFilesToBuild().toList());
          assertThat(artifact.getExecPathString()).isEqualTo("payload/source.txt");
        }
        for (String target : List.of(EARLY, LATE)) {
          assertThat(
                  FileSystemUtils.readContentAsLatin1(
                      Iterables.getOnlyElement(getArtifacts(target)).getPath()))
              .isEqualTo("configured-payload\n");
        }
      } finally {
        getSkyframeExecutor().setConfiguredTargetValueDecoratorForTesting(null);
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
      if (io.isTerminated()) {
        store.close();
      }
      serializationExecutor.shutdownNow();
      assertThat(serializationExecutor.awaitTermination(Duration.ofSeconds(30))).isTrue();
    }
  }

  @Test(timeout = 180000)
  public void restoredTopLevelTargetAndItsDelegationAliasesSurviveNativeDiscard() throws Exception {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--trim_test_configuration",
        "--experimental_retain_test_configuration_across_testonly",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
    writeFixture();
    ExecutorService io = Executors.newSingleThreadExecutor();
    var serializationExecutor = new SafeExecutorOwner(Executors.newFixedThreadPool(2));
    var compression = new CompressionServiceImpl();
    var reference = new AtomicReference<StoredConfiguredTarget>();
    var store =
        SqliteCompletionStore.open(
            java.nio.file.Path.of(
                getOutputBase().getRelative("configured-target-discard.sqlite").getPathString()),
            8L << 20,
            512);
    try {
      getSkyframeExecutor()
          .setConfiguredTargetValueDecoratorForTesting(
              (key, value) -> {
                if (!key.getLabel().equals(FILES)) {
                  return value;
                }
                try {
                  assertThat(key).isEqualTo(value.getConfiguredTarget().getLookupKey());
                  assertThat(reference.get()).isNull();
                  var stored =
                      new StoredConfiguredTarget(
                          (RuleConfiguredTargetValue) value,
                          staticCodecs(key),
                          store,
                          io,
                          serializationExecutor,
                          compression);
                  reference.set(stored);
                  stored.publishAsync();
                  return stored;
                } catch (Exception error) {
                  throw new AssertionError("Cannot publish filegroup discard fixture", error);
                }
              });
      var discardFailure = new AtomicReference<Throwable>();
      var discardCalls = new AtomicInteger();
      runtimeWrapper.registerSubscriber(
          new Object() {
            @Subscribe
            public void buildComplete(BuildCompleteEvent event) {
              try {
                StoredConfiguredTarget stored = checkNotNull(reference.get());
                stored.durable.get(30, TimeUnit.SECONDS);
                // Final native result consumers still own this exact generation during events.
                assertThat(stored.readers).isGreaterThan(0);
                assertThat(stored.tryEvict()).isFalse();
                discardCalls.incrementAndGet();
              } catch (Exception | AssertionError failure) {
                discardFailure.compareAndSet(null, failure);
              }
            }
          });
      assertThat(buildTarget(FILES.toString(), EARLY).getSuccess()).isTrue();
      if (discardFailure.get() != null) {
        throw new AssertionError(
            "Native configured-target discard gate failed", discardFailure.get());
      }
      assertThat(discardCalls.get()).isEqualTo(1);
      StoredConfiguredTarget stored = checkNotNull(reference.get());
      assertThat(stored.readers).isEqualTo(0);
      // The command has retired its result leases. Separately prove that restored aliases still
      // use the canonical configured-target key for native discard classification.
      EventBus previousEvents = getSkyframeExecutor().getEventBus();
      getSkyframeExecutor().setEventBus(new EventBus());
      try {
        assertRestoredTopLevelDiscard(stored);
      } finally {
        getSkyframeExecutor().setEventBus(previousEvents);
      }
    } finally {
      getSkyframeExecutor().setConfiguredTargetValueDecoratorForTesting(null);
      getSkyframeExecutor().resetEvaluator();
      io.shutdown();
      assertThat(Uninterruptibles.awaitTerminationUninterruptibly(io, 30, TimeUnit.SECONDS))
          .isTrue();
      if (reference.get() != null) {
        reference.get().close();
      }
      store.close();
      serializationExecutor.shutdownNow();
      assertThat(serializationExecutor.awaitTermination(Duration.ofSeconds(30))).isTrue();
    }
  }

  @Test(timeout = 180000)
  public void completedTopLevelDriverReleasesOriginalValueAndRestoresOnlyForCoordinator()
      throws Exception {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--trim_test_configuration",
        "--experimental_retain_test_configuration_across_testonly",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
    writeFixture();
    ExecutorService io = Executors.newSingleThreadExecutor();
    var serializationExecutor = new SafeExecutorOwner(Executors.newFixedThreadPool(2));
    var compression = new CompressionServiceImpl();
    var reference = new AtomicReference<StoredConfiguredTarget>();
    var store =
        SqliteCompletionStore.open(
            java.nio.file.Path.of(
                getOutputBase().getRelative("configured-target-driver.sqlite").getPathString()),
            8L << 20,
            512);
    try {
      getSkyframeExecutor()
          .setConfiguredTargetValueDecoratorForTesting(
              (key, value) -> {
                if (!key.getLabel().equals(FILES)) {
                  return value;
                }
                try {
                  assertThat(key).isEqualTo(value.getConfiguredTarget().getLookupKey());
                  assertThat(reference.get()).isNull();
                  var stored =
                      new StoredConfiguredTarget(
                          (RuleConfiguredTargetValue) value,
                          staticCodecs(key),
                          store,
                          io,
                          serializationExecutor,
                          compression);
                  reference.set(stored);
                  stored.publishAsync();
                  return stored;
                } catch (Exception error) {
                  throw new AssertionError("Cannot publish filegroup driver fixture", error);
                }
              });
      assertThat(buildTarget(FILES.toString(), EARLY).getSuccess()).isTrue();
      StoredConfiguredTarget stored = checkNotNull(reference.get());
      stored.durable.get(30, TimeUnit.SECONDS);
      var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
      var driverEntry =
          graph.getAllNodeEntries().stream()
              .filter(InMemoryNodeEntry::isDone)
              .filter(
                  entry ->
                      entry.getKey() instanceof BuildDriverKey key
                          && key.getActionLookupKey().getLabel().equals(FILES))
              .findFirst()
              .orElseThrow();
      var driver = (BuildDriverValue) driverEntry.getValue();
      var observation = NodeObservation.of(driverEntry);
      assertThat(driver.getConfiguredTargetKey()).isEqualTo(stored.canonicalKey);
      assertThat(
              graph.getAllNodeEntries().stream()
                  .filter(InMemoryNodeEntry::isDone)
                  .filter(
                      entry ->
                          entry.getKey() instanceof ConfiguredTargetKey key
                              && key.getLabel().equals(FILES))
                  .count())
          .isGreaterThan(1);
      assertThrows(IllegalStateException.class, driver::getWrappedSkyValue);
      assertThat(stored.tryEvict()).isTrue();
      // BuildResultListener and eager result collections still retain target/provider objects.
      // This gate proves only that the completed driver no longer owns the original value wrapper.
      GcFinalization.awaitClear(stored.originalClosure.get(0));
      assertThat(stored.hydrations.get()).isEqualTo(0);
      assertThat(driver.getConfiguredTargetKey()).isEqualTo(stored.canonicalKey);
      assertThrows(IllegalStateException.class, driver::getWrappedSkyValue);
      assertThat(stored.hydrations.get()).isEqualTo(0);

      var restored = (ConfiguredTargetValue) driver.readWrappedValueForResult();
      assertThat(restored.getConfiguredTarget().getLookupKey()).isEqualTo(stored.canonicalKey);
      assertThat(
              restored
                  .getConfiguredTarget()
                  .getProvider(FileProvider.class)
                  .getFilesToBuild()
                  .toList())
          .hasSize(1);
      assertThat(stored.hydrations.get()).isEqualTo(1);
      assertThat(stored.synchronousColdReads.get()).isEqualTo(1);
      assertThat(stored.readers).isEqualTo(0);
      observation.assertUnchanged();
      java.lang.ref.Reference.reachabilityFence(driver);
    } finally {
      getSkyframeExecutor().setConfiguredTargetValueDecoratorForTesting(null);
      getSkyframeExecutor().resetEvaluator();
      io.shutdown();
      assertThat(Uninterruptibles.awaitTerminationUninterruptibly(io, 30, TimeUnit.SECONDS))
          .isTrue();
      if (reference.get() != null) {
        reference.get().close();
      }
      store.close();
      serializationExecutor.shutdownNow();
      assertThat(serializationExecutor.awaitTermination(Duration.ofSeconds(30))).isTrue();
    }
  }

  private void assertRestoredTopLevelDiscard(StoredConfiguredTarget stored) throws Exception {
    stored.durable.get(30, TimeUnit.SECONDS);
    RuleConfiguredTarget originalTarget;
    try (var lease = checkNotNull(stored.acquireResident())) {
      originalTarget = ((RuleConfiguredTargetValue) lease.value()).getConfiguredTarget();
    }
    var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    var aliases =
        graph.getAllNodeEntries().stream()
            .filter(InMemoryNodeEntry::isDone)
            .filter(
                entry ->
                    entry.getKey() instanceof ConfiguredTargetKey key
                        && key.getLabel().equals(FILES))
            .toList();
    assertThat(aliases.size()).isGreaterThan(1);
    assertThat(aliases.stream().map(InMemoryNodeEntry::getKey).toList())
        .contains(stored.canonicalKey);
    var dependency =
        (ConfiguredTargetValue)
            graph.getAllNodeEntries().stream()
                .filter(InMemoryNodeEntry::isDone)
                .filter(
                    entry ->
                        entry.getKey() instanceof ConfiguredTargetKey key
                            && key.getLabel().toString().equals(EARLY))
                .findFirst()
                .orElseThrow()
                .getValue();
    assertThat(dependency.isCleared()).isFalse();
    assertThat(stored.tryEvict()).isTrue();
    // Native result consumers retain the original target identity while the page may hydrate a
    // different object. This gate concerns discard classification, not complete caller retention.
    stored.requestResident().get(30, TimeUnit.SECONDS);
    try (var lease = checkNotNull(stored.acquireResident())) {
      var restored = (RuleConfiguredTargetValue) lease.value();
      var restoredTarget = restored.getConfiguredTarget();
      assertThat(restoredTarget).isNotSameInstanceAs(originalTarget);
      assertThat(restoredTarget.getLookupKey()).isEqualTo(originalTarget.getLookupKey());
      assertThat(restored.getTransitivePackages()).isNotNull();
      getSkyframeExecutor().clearAnalysisCache(ImmutableSet.of(originalTarget), ImmutableSet.of());
      assertThat(restored.getConfiguredTarget()).isSameInstanceAs(restoredTarget);
      assertThat(restored.getTransitivePackages()).isNull();
      assertThat(restored.isCleared()).isFalse();
      assertThat(dependency.isCleared()).isTrue();
      for (var alias : aliases) {
        var value = (ConfiguredTargetValue) alias.getValue();
        assertThat(value.getConfiguredTarget()).isSameInstanceAs(restoredTarget);
        assertThat(value.getTransitivePackages()).isNull();
      }
    }
    assertThat(stored.hydrations.get()).isEqualTo(1);
    java.lang.ref.Reference.reachabilityFence(originalTarget);
  }

  private record NodeObservation(
      InMemoryNodeEntry entry,
      Version version,
      SkyValue reference,
      ImmutableSet<SkyKey> deps,
      ImmutableSet<SkyKey> reverseDeps,
      Object events) {
    static NodeObservation of(InMemoryNodeEntry entry) {
      return new NodeObservation(
          entry,
          entry.getVersion(),
          ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking()),
          ImmutableSet.copyOf(entry.getDirectDeps()),
          ImmutableSet.copyOf(entry.getReverseDepsForDoneEntry()),
          ValueWithMetadata.getEvents(entry.getValueMaybeWithMetadataNonBlocking()));
    }

    void assertUnchanged() {
      assertThat(entry.isDone()).isTrue();
      assertThat(entry.getVersion()).isEqualTo(version);
      assertThat(ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(reference);
      assertThat(ImmutableSet.copyOf(entry.getDirectDeps())).isEqualTo(deps);
      // Later consumers legitimately add reverse edges, but none of the old edges may disappear.
      assertThat(ImmutableSet.copyOf(entry.getReverseDepsForDoneEntry()))
          .containsAtLeastElementsIn(reverseDeps);
      assertThat(ValueWithMetadata.getEvents(entry.getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(events);
    }
  }

  private static void assertDelegationChains(
      Map<SkyKey, NodeObservation> nodes, ConfiguredTargetKey canonical) {
    for (SkyKey start : nodes.keySet()) {
      var visited = new HashSet<SkyKey>();
      SkyKey current = start;
      while (!current.equals(canonical)) {
        assertThat(visited.add(current)).isTrue();
        // A native delegation may contain multiple transition steps. Every alias retains its
        // actual one-step semantic edge, and every chain must terminate at this canonical page.
        var delegates =
            checkNotNull(nodes.get(current)).deps().stream()
                .filter(
                    dep -> dep instanceof ConfiguredTargetKey key && key.getLabel().equals(FILES))
                .toList();
        assertThat(delegates).hasSize(1);
        current = Iterables.getOnlyElement(delegates);
      }
    }
  }

  private boolean hasConfiguredTarget(String label) {
    return getSkyframeExecutor().getEvaluator().getInMemoryGraph().getAllNodeEntries().stream()
        .anyMatch(
            node ->
                node.getKey() instanceof ConfiguredTargetKey key
                    && key.getLabel().toString().equals(label)
                    && node.isDone());
  }

  private void assertRegisteredProducerIsUnexecuted() throws IOException {
    boolean found = false;
    var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    for (var entry : graph.getAllNodeEntries()) {
      if (entry.getKey() instanceof ConfiguredTargetKey key
          && key.getLabel().toString().equals("//payload:unused")
          && entry.isDone()) {
        var value = (RuleConfiguredTargetValue) entry.getValue();
        assertThat(value.getActions()).hasSize(1);
        var action = value.getActions().getFirst();
        assertThat(action.getPrimaryOutput().getPath().exists()).isFalse();
        assertThat(
                graph.getIfPresent(
                    ActionLookupData.create(
                        (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey(), 0)))
            .isNull();
        found = true;
      }
    }
    assertThat(found).isTrue();
  }

  private void writeFixture() throws Exception {
    write("payload/source.txt", "configured-payload");
    write(
        "payload/BUILD",
        """
        package(default_visibility = ["//visibility:public"])
        genrule(name = "exec_tool", outs = ["tool.sh"], executable = True,
                cmd = "echo '#!/bin/sh' > $@; echo 'exit 0' >> $@; chmod +x $@")
        genrule(name = "unused", tools = [":exec_tool"], outs = ["later.txt"], cmd = "echo later > $@")
        filegroup(name = "filtered", srcs = [":unused"], output_group = "unrequested")
        filegroup(name = "files", srcs = ["source.txt", ":filtered"])
        """);
    write(
        "roots/a/BUILD",
        // Retain TestOptions in the consumers. The non-testonly filegroup must perform the
        // native trimming transition itself, creating a genuine dependency-only alias.
        "genrule(name='early', testonly=True, srcs=['//payload:files'], outs=['early.txt'],"
            + " cmd='cat $(SRCS) > $@')");
    write(
        "roots/z/BUILD",
        "genrule(name='late', testonly=True, srcs=['//payload:files', '//payload:unused'],"
            + " outs=['late.txt'], cmd='cat $(location //payload:files) > $@')");
  }

  private ObjectCodecs staticCodecs(ConfiguredTargetKey key) throws Exception {
    var ruleClasses = runtimeWrapper.getRuntime().getRuleClassProvider();
    var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    BuildOptions targetOptions =
        ((BuildConfigurationValue)
                checkNotNull(graph.getIfPresent(key.getConfigurationKey())).getValue())
            .getOptions()
            .clone();
    BuildOptions execOptions =
        graph.getAllNodeEntries().stream()
            .filter(InMemoryNodeEntry::isDone)
            .map(InMemoryNodeEntry::getValueMaybeWithMetadataNonBlocking)
            .map(ValueWithMetadata::justValue)
            .filter(BuildConfigurationValue.class::isInstance)
            .map(BuildConfigurationValue.class::cast)
            .filter(BuildConfigurationValue::isExecConfiguration)
            .map(value -> value.getOptions().clone())
            .findFirst()
            .orElseThrow(() -> new AssertionError("fixture did not create an exec configuration"));
    var platforms =
        new DefaultPlatformConfigurationProvider(
            targetOptions.get(PlatformOptions.class).computeTargetPlatform(),
            targetOptions,
            execOptions);
    ImmutableList<Root> roots = ImmutableList.copyOf(getSkyframeExecutor().getPackagePathEntries());
    ArtifactSerializationContext freshArtifacts =
        (execPath, root, owner) -> new SourceArtifact(root, execPath, owner);
    var dependencies =
        ImmutableClassToInstanceMap.builder()
            .put(FileSystem.class, fileSystem)
            .put(ArtifactSerializationContext.class, freshArtifacts)
            .put(RuleClassProvider.class, ruleClasses)
            .put(Root.RootCodecDependencies.class, new Root.RootCodecDependencies())
            .put(PackagePathCodecDependencies.class, () -> roots)
            .put(BuildOptions.class, targetOptions)
            .put(PlatformConfigurationProvider.class, platforms)
            .build();
    var constructor =
        Class.forName(NestedSet.class.getName() + "_AutoCodec").getDeclaredConstructor();
    constructor.setAccessible(true);
    var registry =
        initializeAnalysisCodecRegistryBuilder(
                ruleClasses,
                makeReferenceConstants(getDirectories(), ruleClasses, getWorkspace().getBaseName()))
            .add((ObjectCodec<?>) constructor.newInstance())
            .add(new FullNativeValueCodec())
            .build();
    return new ObjectCodecs(registry, dependencies);
  }

  /** Test-local full wrapper, independently audited against the successful native codec probe. */
  private static final class FullNativeValueCodec
      extends DeferredObjectCodec<ConfiguredTargetValue> {
    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<ConfiguredTargetValue> getEncodedClass() {
      return ConfiguredTargetValue.class;
    }

    @Override
    public ImmutableSet<Class<? extends ConfiguredTargetValue>> additionalEncodedClasses() {
      return ImmutableSet.of(RuleConfiguredTargetValue.class);
    }

    @Override
    public void serialize(
        SerializationContext context, ConfiguredTargetValue value, CodedOutputStream out)
        throws SerializationException, IOException {
      if (!(value instanceof RuleConfiguredTargetValue)
          || !value.getConfiguredTarget().getLabel().equals(FILES)
          || !((RuleConfiguredTargetValue) value).getActions().isEmpty()) {
        throw new SerializationException(
            "lifetime probe supports only its actionless native filegroup");
      }
      context.serialize(value.getConfiguredTarget(), out);
      context.serialize(value.getTransitivePackages(), out);
    }

    @Override
    public DeferredValue<RuleConfiguredTargetValue> deserializeDeferred(
        AsyncDeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      var builder = new FullValueBuilder();
      context.deserialize(
          in, builder, (target, value) -> target.target = (RuleConfiguredTarget) value);
      context.deserialize(in, builder, FullValueBuilder::setPackages);
      return builder;
    }
  }

  private static final class FullValueBuilder
      implements DeferredObjectCodec.DeferredValue<RuleConfiguredTargetValue> {
    private RuleConfiguredTarget target;
    private NestedSet<Package.Metadata> packages;

    @Override
    public RuleConfiguredTargetValue call() {
      return new RuleConfiguredTargetValue(target, packages);
    }

    @SuppressWarnings("unchecked")
    static void setPackages(FullValueBuilder builder, Object value) {
      builder.packages = (NestedSet<Package.Metadata>) value;
    }
  }

  /**
   * Manual immutable generation; futures contain readiness only, and no decoder can query Skyframe.
   */
  private static final class StoredConfiguredTarget implements SkyValueReference, AutoCloseable {
    private static final int MAX_BYTES = 2 << 20;
    private final ConfiguredTargetKey canonicalKey;
    private final CandidateKey storeKey;
    private final byte[] binding;
    private final ObjectCodecs codecs;
    private final SqliteCompletionStore store;
    private final ExecutorService io;
    private final SafeExecutorOwner serializationExecutor;
    private final CompressionServiceImpl compression;
    private final ImmutableList<WeakReference<?>> originalClosure;
    private final SettableFuture<Void> durable = SettableFuture.create();
    private final AtomicInteger publications = new AtomicInteger();
    private final AtomicInteger hydrations = new AtomicInteger();
    private final AtomicInteger synchronousColdReads = new AtomicInteger();
    private final AtomicInteger deniedLookups = new AtomicInteger();
    @Nullable private RuleConfiguredTargetValue resident;
    @Nullable private ReadyResult retained;
    @Nullable private SettableFuture<Void> loading;
    @Nullable private Throwable failure;
    private int readers;
    private boolean published;

    StoredConfiguredTarget(
        RuleConfiguredTargetValue value,
        ObjectCodecs codecs,
        SqliteCompletionStore store,
        ExecutorService io,
        SafeExecutorOwner serializationExecutor,
        CompressionServiceImpl compression) {
      this.resident = value;
      this.canonicalKey = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
      this.storeKey =
          new CandidateKey(
              canonicalKey.getCanonicalName(), "test-generation-1", "native-filegroup-v1");
      this.binding = canonicalKey.getCanonicalName().getBytes(StandardCharsets.UTF_8);
      this.codecs = codecs;
      this.store = store;
      this.io = io;
      this.serializationExecutor = serializationExecutor;
      this.compression = compression;
      var target = value.getConfiguredTarget();
      originalClosure =
          ImmutableList.of(
              new WeakReference<>(value),
              new WeakReference<>(target),
              new WeakReference<>(target.getProvidersForMetrics()),
              new WeakReference<>(target.getProvider(FileProvider.class)));
      assertThat(target.getProvider(FileProvider.class).getFilesToBuild().toList()).hasSize(1);
    }

    private FingerprintValueService service(InMemoryFingerprintValueStore chunks) {
      return new FingerprintValueService(
          serializationExecutor,
          chunks,
          new FingerprintValueCache(FingerprintValueCache.SyncMode.NOT_LINKED),
          FingerprintValueService.NONPROD_FINGERPRINTER);
    }

    void publishAsync() {
      io.execute(
          () -> {
            try (var lease = checkNotNull(acquireResident());
                var batch = store.newBatch()) {
              var chunks = new InMemoryFingerprintValueStore();
              ByteString root =
                  toBytesMemoizedAndBlocking(codecs, compression, service(chunks), lease.value());
              var bytes = new ByteArrayOutputStream();
              try (var out = new DataOutputStream(bytes)) {
                writeBytes(out, root);
                out.writeInt(chunks.fingerprintToContents.size());
                for (var chunk : chunks.fingerprintToContents.entrySet()) {
                  writeBytes(out, chunk.getKey());
                  writeBytes(out, chunk.getValue());
                }
              }
              assertThat(bytes.size()).isAtMost(MAX_BYTES);
              var payload = batch.put(bytes.toByteArray(), List.of());
              var certificate = batch.put(binding, List.of(payload));
              var ready = batch.complete(storeKey, payload, certificate);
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

    private static void writeBytes(DataOutputStream out, ByteString bytes) throws IOException {
      out.writeInt(bytes.size());
      bytes.writeTo(out);
    }

    private static ByteString readBytes(DataInputStream in) throws IOException {
      int length = in.readInt();
      if (length < 0 || length > MAX_BYTES || length > in.available()) {
        throw new IOException("invalid native filegroup bundle length");
      }
      return ByteString.copyFrom(in.readNBytes(length));
    }

    @Override
    public synchronized Lease acquireResident() {
      if (failure != null) {
        throw new UnavailableException("filegroup test reference failed", failure);
      }
      if (resident == null) {
        return null;
      }
      readers++;
      return new ValueLease(resident);
    }

    private final class ValueLease implements Lease {
      @Nullable private RuleConfiguredTargetValue value;

      ValueLease(RuleConfiguredTargetValue value) {
        this.value = value;
      }

      @Override
      public SkyValue value() {
        return checkNotNull(value);
      }

      @Override
      public void close() {
        synchronized (StoredConfiguredTarget.this) {
          if (value != null) {
            value = null;
            readers--;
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
          var payload = store.read(pin.candidate().value(), new ByteBudget(MAX_BYTES))) {
        byte[] observedBinding = new byte[certificate.bytes().remaining()];
        certificate.bytes().get(observedBinding);
        if (!Arrays.equals(binding, observedBinding)
            || !certificate.children().equals(List.of(pin.candidate().value()))
            || !payload.children().isEmpty()) {
          throw new IOException("native filegroup binding mismatch");
        }
        byte[] bytes = new byte[payload.bytes().remaining()];
        payload.bytes().get(bytes);
        var chunks = new InMemoryFingerprintValueStore();
        ByteString root;
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
          root = readBytes(in);
          int count = in.readInt();
          if (count < 0 || count > 4096) {
            throw new IOException("invalid native filegroup chunk count");
          }
          for (int i = 0; i < count; i++) {
            assertThat(chunks.fingerprintToContents.put(readBytes(in), readBytes(in))).isNull();
          }
          if (in.available() != 0) {
            throw new IOException("trailing native filegroup bundle data");
          }
        }
        var value =
            (RuleConfiguredTargetValue)
                fromBytesWithSkyframe(
                    codecs,
                    compression,
                    service(chunks),
                    key -> {
                      deniedLookups.incrementAndGet();
                      return null;
                    },
                    root);
        assertThat(value.getConfiguredTarget().getLookupKey()).isSameInstanceAs(canonicalKey);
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
      assertThat(key).isEqualTo(canonicalKey);
      assertThat(version).isNotNull();
      assertThat(published).isFalse();
      published = true;
      publications.incrementAndGet();
    }

    synchronized boolean tryEvict() {
      if (retained == null
          || !durable.isDone()
          || failure != null
          || readers != 0
          || resident == null
          || !published) {
        return false;
      }
      resident = null;
      return true;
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

    @Override
    public synchronized void close() {
      resident = null;
      if (retained != null) {
        retained.close();
        retained = null;
      }
      failure = new IOException("filegroup test reference closed");
    }
  }
}
