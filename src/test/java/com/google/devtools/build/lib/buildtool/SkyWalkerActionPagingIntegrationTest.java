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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionCompletionEvent;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.SharedActionEvent;
import com.google.devtools.build.lib.actions.SpawnExecutedEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.server.FailureDetails.Execution;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager.Handle;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.Version;
import java.lang.ref.WeakReference;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Actual native consumers of a cold action result, while the original build is still active. */
@RunWith(JUnit4.class)
public final class SkyWalkerActionPagingIntegrationTest extends BuildIntegrationTestCase {
  private static final String PRIMARY = "//paging/shared:owner_a";
  private static final String SECONDARY = "//paging/shared:owner_b";
  private static final String EARLY = "//paging/roots/a:early";
  private static final String LATE = "//paging/roots/z:late";
  private static final String SHARED_SUFFIX = "/paging/shared/shared.out";

  /** Strings and scalars only: the oracle must not retain decoded artifacts or metadata. */
  private record Fingerprint(String execPath, String owner, String digest, long size) {
    static Fingerprint of(Artifact artifact, FileArtifactValue value) {
      return new Fingerprint(
          artifact.getExecPathString(),
          ((DerivedArtifact) artifact).getGeneratingActionKey().getLabel().toString(),
          HexFormat.of().formatHex(checkNotNull(value.getDigest())),
          value.getSize());
    }

    static Fingerprint of(ActionExecutionValue value) {
      var output = Iterables.getOnlyElement(value.getAllFileValues().entrySet());
      return of(output.getKey(), output.getValue());
    }

    void assertSameFileAs(Fingerprint other) {
      assertThat(execPath).isEqualTo(other.execPath);
      assertThat(digest).isEqualTo(other.digest);
      assertThat(size).isEqualTo(other.size);
    }
  }

  private record WeakObservation(
      WeakReference<ActionExecutionValue> original, Fingerprint fingerprint) {}

  private record Eviction(
      SkyWalkerActionValuePager pager,
      Handle handle,
      NodeEntry entry,
      Version version,
      WeakObservation observation,
      long deserializationsBefore,
      long synchronousColdReadsBefore) {}

  @Before
  public void enablePaging() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_page_action_values",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
  }

  @Test(timeout = 120000)
  public void lateConsumerHydratesDoneGraphNodeWithoutRepeatingProducer() throws Exception {
    runLateConsumerScenario(/* distinctSharedOwner= */ false);
  }

  @Test(timeout = 120000)
  public void lateSharedOwnerHydratesFinishedActionStateWithoutRepeatingProducer()
      throws Exception {
    runLateConsumerScenario(/* distinctSharedOwner= */ true);
  }

  @Test(timeout = 120000)
  public void pressureEvictedGraphResultIsReclaimedAndRestoredWithoutRepeatingProducer()
      throws Exception {
    runLateConsumerScenario(
        /* distinctSharedOwner= */ false, /* retireBeforeLate= */ false, /* automatic= */ true);
  }

  @Test(timeout = 120000)
  public void pressureEvictedSharedStateIsReclaimedAndRestoredWithoutRepeatingProducer()
      throws Exception {
    runLateConsumerScenario(
        /* distinctSharedOwner= */ true, /* retireBeforeLate= */ false, /* automatic= */ true);
  }

  @Test(timeout = 120000)
  public void zeroPayloadTargetBuildsWithContinuousPressure() throws Exception {
    addOptions("--experimental_skywalker_action_payload_target_bytes=0");
    writeFixture(/* distinctSharedOwner= */ false);
    AtomicInteger producerSpawns = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(output -> output.getExecPathString().endsWith(SHARED_SUFFIX))) {
              producerSpawns.incrementAndGet();
            }
          }
        });
    buildTarget("//paging/roots/...");
    var pager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    GcFinalization.awaitDone(() -> pager.snapshot().evictions() > 0);
    assertThat(producerSpawns.get()).isEqualTo(1);
    for (String target : new String[] {EARLY, LATE}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("shared-payload\n");
    }
  }

  @Test(timeout = 120000)
  public void zeroPayloadTargetDiamondDoesNotAlternateHydrationIndefinitely() throws Exception {
    addOptions("--experimental_skywalker_action_payload_target_bytes=0", "--jobs=1");
    write(
        "diamond/BUILD",
        """
        genrule(name='shared', outs=['shared.txt'], cmd="printf 'shared\\n' > $@")
        genrule(name='left', srcs=[':shared'], outs=['left.txt'], cmd='cat $(SRCS) > $@')
        genrule(name='right', srcs=[':shared'], outs=['right.txt'], cmd='cat $(SRCS) > $@')
        genrule(name='top', srcs=[':left', ':right'], outs=['top.txt'], cmd='cat $(SRCS) > $@')
        """);
    AtomicInteger spawns = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(output -> output.getExecPathString().contains("/diamond/"))) {
              spawns.incrementAndGet();
            }
          }
        });
    buildTarget("//diamond:top");
    var snapshot =
        checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).snapshot();
    assertThat(snapshot.evictions()).isGreaterThan(0);
    // The packaged regression previously performed 132,337 restorations for nine action pages.
    // This is a generous progress oracle, not a latency or total-memory performance gate.
    assertThat(snapshot.deserializations()).isAtMost(64);
    assertThat(spawns.get()).isEqualTo(4);
    assertThat(
            FileSystemUtils.readContentAsLatin1(
                Iterables.getOnlyElement(getArtifacts("//diamond:top")).getPath()))
        .isEqualTo("shared\nshared\n");
  }

  @Test(timeout = 120000)
  public void retiredColdResultFailsNormallyWithoutRepeatingProducer() throws Exception {
    RecordingBugReporter bugReporter = recordBugReportsAndReinitialize();
    runLateConsumerScenario(/* distinctSharedOwner= */ false, /* retireBeforeLate= */ true);
    assertThat(bugReporter.getExceptions()).isEmpty();
  }

  @Test(timeout = 180000)
  public void graphResetAndExplicitCloseReleaseStoreOwnershipForLaterCommands() throws Exception {
    writeFixture(/* distinctSharedOwner= */ false);
    buildTarget(EARLY);
    var firstPager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());

    getSkyframeExecutor().resetEvaluator();
    assertStoreOwnershipReleased();
    buildTarget(EARLY);
    var secondPager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    assertThat(secondPager).isNotSameInstanceAs(firstPager);

    Thread.currentThread().interrupt();
    try {
      getSkyframeExecutor().closeSkyWalkerActionValuePaging();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      // Keep the deliberately injected interrupt out of the remainder of the test runner.
      Thread.interrupted();
    }
    assertStoreOwnershipReleased();
    buildTarget(EARLY);
    var thirdPager = checkNotNull(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting());
    assertThat(thirdPager).isNotSameInstanceAs(secondPager);
    assertThat(
            FileSystemUtils.readContentAsLatin1(
                Iterables.getOnlyElement(getArtifacts(EARLY)).getPath()))
        .isEqualTo("shared-payload\n");
  }

  private void assertStoreOwnershipReleased() throws Exception {
    assertThat(getSkyframeExecutor().getSkyWalkerActionValuePagerForTesting()).isNull();
    java.nio.file.Path database =
        java.nio.file.Path.of(
            getOutputBase().getRelative("skywalker/action-values.sqlite").getPathString());
    // Opening this exact database would fail if the previous pager still owned its daemon lock.
    try (var reopened = SqliteCompletionStore.open(database, 16L << 20, 1024)) {
      assertThat(reopened).isNotNull();
    }
  }

  @Test(timeout = 180000)
  public void retainedColdReferenceSurvivesPagingDisabledThenEnabledOnLaterCommands()
      throws Exception {
    writeFixture(/* distinctSharedOwner= */ false);
    write(
        "paging/roots/zz/BUILD",
        "genrule(name='latest', srcs=['"
            + PRIMARY
            + "'], outs=['latest.txt'], cmd='cat $(SRCS) > $@')");
    AtomicReference<ActionLookupData> producerKey = new AtomicReference<>();
    AtomicReference<Eviction> firstEviction = new AtomicReference<>();
    AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
    AtomicInteger producerSpawns = new AtomicInteger();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getActionLookupData().getLabel() != null
                && event.getActionLookupData().getLabel().toString().equals(PRIMARY)
                && event.getOutputMetadataStore() != null) {
              producerKey.set(event.getActionLookupData());
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            if (event.getSpawn().getOutputFiles().stream()
                .anyMatch(output -> output.getExecPathString().endsWith(SHARED_SUFFIX))) {
              producerSpawns.incrementAndGet();
            }
          }

          @Subscribe
          public void progress(ProgressEvent event) {
            if (event.event().equals("target_completed")
                && event.subject().equals(EARLY)
                && firstEviction.get() == null) {
              try {
                // The first collection assertion still happens inside the active build.
                firstEviction.set(evictPrimary(checkNotNull(producerKey.get())));
              } catch (Exception | AssertionError failure) {
                callbackFailure.compareAndSet(null, failure);
              }
            }
          }
        });

    buildTarget(EARLY);
    if (callbackFailure.get() != null) {
      throw new AssertionError("Initial command's paging callback failed", callbackFailure.get());
    }
    Eviction observed = checkNotNull(firstEviction.get());
    assertThat(observed.observation().original().get()).isNull();

    // Reporting is allowed to rehydrate after the causal gate. Make each next command start cold.
    evictAgainIfResident(observed.handle());
    long beforeDisabled = observed.pager().snapshot().deserializations();
    addOptions("--noexperimental_skywalker_page_action_values");
    buildTarget(LATE);
    assertThat(observed.pager().snapshot().deserializations()).isGreaterThan(beforeDisabled);

    evictAgainIfResident(observed.handle());
    long beforeEnabled = observed.pager().snapshot().deserializations();
    addOptions("--experimental_skywalker_page_action_values");
    buildTarget("//paging/roots/zz:latest");
    assertThat(observed.pager().snapshot().deserializations()).isGreaterThan(beforeEnabled);
    assertThat(producerSpawns.get()).isEqualTo(1);
    for (String target : new String[] {EARLY, LATE, "//paging/roots/zz:latest"}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("shared-payload\n");
    }
  }

  private static void evictAgainIfResident(Handle handle) {
    if (handle.isResident()) {
      WeakObservation observation = observeWithoutRetainingPayload(handle);
      assertThat(handle.tryEvict()).isTrue();
      GcFinalization.awaitClear(observation.original());
    }
    assertThat(handle.isResident()).isFalse();
  }

  private void writeFixture(boolean distinctSharedOwner) throws Exception {
    write("paging/shared/source.txt", "shared-payload");
    write(
        "paging/shared/shared.bzl",
        """
        def _impl(ctx):
            out = ctx.actions.declare_file("shared.out")
            ctx.actions.run_shell(
                inputs = [ctx.file.src],
                outputs = [out],
                command = "cp %s %s" % (ctx.file.src.path, out.path),
                progress_message = "Shared producer " + ctx.label.name,
            )
            return DefaultInfo(files = depset([out]))

        shared = rule(implementation = _impl, attrs = {
            "src": attr.label(allow_single_file = True),
        })
        """);
    write(
        "paging/shared/BUILD",
        """
        load(":shared.bzl", "shared")
        package(default_visibility = ["//visibility:public"])
        shared(name = "owner_a", src = "source.txt")
        shared(name = "owner_b", src = "source.txt")
        """);
    write(
        "paging/roots/a/BUILD",
        "genrule(name='early', srcs=['"
            + PRIMARY
            + "'], outs=['early.txt'], cmd='cat $(SRCS) > $@')");
    write(
        "paging/roots/z/BUILD",
        "genrule(name='late', srcs=['"
            + (distinctSharedOwner ? SECONDARY : PRIMARY)
            + "'], outs=['late.txt'], cmd='cat $(SRCS) > $@')");
  }

  /** This helper's frame and its lease have gone away before the caller requests collection. */
  private static WeakObservation observeWithoutRetainingPayload(Handle handle) {
    try (var lease = checkNotNull(handle.acquireResident())) {
      ActionExecutionValue value = (ActionExecutionValue) lease.value();
      return new WeakObservation(new WeakReference<>(value), Fingerprint.of(value));
    }
  }

  private Eviction evictPrimary(ActionLookupData key) throws Exception {
    return evictPrimary(key, /* automatic= */ false);
  }

  private Eviction evictPrimary(ActionLookupData key, boolean automatic) throws Exception {
    var executor = getSkyframeExecutor();
    var pager = checkNotNull(executor.getSkyWalkerActionValuePagerForTesting());
    Handle handle = checkNotNull(pager.find(key));
    NodeEntry entry =
        checkNotNull(executor.getEvaluator().getExistingEntryAtCurrentlyEvaluatingVersion(key));
    assertThat(entry.isDone()).isTrue();
    Version version = entry.getVersion();
    assertThat(executor.referencesCompletedActionValueForTesting(key, handle)).isTrue();
    handle.durableReady().get(30, TimeUnit.SECONDS);
    WeakObservation observation = observeWithoutRetainingPayload(handle);
    if (automatic) {
      pager.setEncodedResidentTargetBytes(0);
      GcFinalization.awaitDone(() -> !handle.isResident());
      // Isolate this causal gate from unrelated reporting reads later in the build. The separate
      // zero-target test keeps pressure enabled continuously through the whole command.
      pager.setEncodedResidentTargetBytes(Long.MAX_VALUE);
    } else {
      assertThat(handle.tryEvict()).isTrue();
    }
    assertThat(handle.isResident()).isFalse();
    assertThat(executor.referencesCompletedActionValueForTesting(key, handle)).isTrue();
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getVersion()).isEqualTo(version);
    // Checking only a pager field would miss a strong alias in the native graph or Finished.
    GcFinalization.awaitClear(observation.original());
    assertThat(handle.isResident()).isFalse();
    return new Eviction(
        pager,
        handle,
        entry,
        version,
        observation,
        pager.snapshot().deserializations(),
        pager.snapshot().synchronousColdReads());
  }

  private void runLateConsumerScenario(boolean distinctSharedOwner) throws Exception {
    runLateConsumerScenario(distinctSharedOwner, /* retireBeforeLate= */ false);
  }

  private void runLateConsumerScenario(boolean distinctSharedOwner, boolean retireBeforeLate)
      throws Exception {
    runLateConsumerScenario(distinctSharedOwner, retireBeforeLate, /* automatic= */ false);
  }

  private void runLateConsumerScenario(
      boolean distinctSharedOwner, boolean retireBeforeLate, boolean automatic) throws Exception {
    writeFixture(distinctSharedOwner);
    AtomicReference<ActionLookupData> producerKey = new AtomicReference<>();
    AtomicReference<Eviction> eviction = new AtomicReference<>();
    AtomicReference<Fingerprint> lateInput = new AtomicReference<>();
    AtomicReference<Fingerprint> sharedOriginal = new AtomicReference<>();
    AtomicReference<Fingerprint> sharedTransformed = new AtomicReference<>();
    AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
    AtomicBoolean earlyCompleted = new AtomicBoolean();
    AtomicInteger producerSpawns = new AtomicInteger();
    AtomicInteger lateSpawns = new AtomicInteger();
    AtomicInteger sharedEvents = new AtomicInteger();
    AtomicInteger gates = new AtomicInteger();
    AtomicLong earlySequence = new AtomicLong();
    AtomicLong lateSequence = new AtomicLong();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void completed(ActionCompletionEvent event) {
            if (event.getActionLookupData().getLabel() != null
                && event.getActionLookupData().getLabel().toString().equals(PRIMARY)
                && event.getOutputMetadataStore() != null) {
              producerKey.set(event.getActionLookupData());
            }
          }

          @Subscribe
          public void spawn(SpawnExecutedEvent event) {
            try {
              if (event.getSpawn().getOutputFiles().stream()
                  .anyMatch(output -> output.getExecPathString().endsWith(SHARED_SUFFIX))) {
                assertThat(event.getSpawnResult().isCacheHit()).isFalse();
                producerSpawns.incrementAndGet();
              }
              var owner = event.getActionMetadata().getOwner();
              if (owner != null
                  && owner.getLabel() != null
                  && owner.getLabel().toString().equals(LATE)) {
                lateSpawns.incrementAndGet();
                for (ActionInput input : event.getSpawn().getInputFiles().flatten()) {
                  if (input instanceof Artifact artifact
                      && artifact.getExecPathString().endsWith(SHARED_SUFFIX)) {
                    lateInput.set(
                        Fingerprint.of(
                            artifact,
                            checkNotNull(
                                event.getInputMetadataProvider().getInputMetadata(input))));
                  }
                }
              }
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }

          @Subscribe
          public void shared(SharedActionEvent event) {
            try {
              if (event.getExecuted().getAllFileValues().keySet().stream()
                  .noneMatch(artifact -> artifact.getExecPathString().endsWith(SHARED_SUFFIX))) {
                return;
              }
              Fingerprint original = Fingerprint.of(event.getExecuted());
              if (original.execPath().endsWith(SHARED_SUFFIX)) {
                sharedEvents.incrementAndGet();
                sharedOriginal.set(original);
                sharedTransformed.set(Fingerprint.of(event.getTransformed()));
              }
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }

          @Subscribe
          public void discovery(ProgressEvent event) {
            try {
              if (event.event().equals("target_completed") && event.subject().equals(EARLY)) {
                earlyCompleted.set(true);
                earlySequence.set(event.sequence());
              }
              if (event.event().equals("before_directory")
                  && event.subject().equals("paging/roots/z")) {
                gates.incrementAndGet();
                lateSequence.set(event.sequence());
                assertThat(earlyCompleted.get()).isTrue();
                eviction.set(evictPrimary(checkNotNull(producerKey.get()), automatic));
                if (retireBeforeLate) {
                  eviction.get().handle().close();
                }
              }
              if (event.event().equals("target_completed") && event.subject().equals(LATE)) {
                Eviction observed = checkNotNull(eviction.get());
                assertThat(
                        getSkyframeExecutor()
                            .getEvaluator()
                            .getExistingEntryAtCurrentlyEvaluatingVersion(producerKey.get()))
                    .isSameInstanceAs(observed.entry());
                assertThat(observed.entry().isDone()).isTrue();
                assertThat(observed.entry().getVersion()).isEqualTo(observed.version());
              }
            } catch (Exception | AssertionError failure) {
              callbackFailure.compareAndSet(null, failure);
            }
          }
        });

    if (retireBeforeLate) {
      BuildFailedException failure =
          assertThrows(BuildFailedException.class, () -> buildTarget("//paging/roots/..."));
      assertThat(failure).hasMessageThat().contains("retained Skyframe value");
      assertThat(failure.getDetailedExitCode().getFailureDetail().getExecution().getCode())
          .isEqualTo(Execution.Code.ACTION_INPUT_READ_IO_EXCEPTION);
    } else {
      buildTarget("//paging/roots/...");
    }

    if (callbackFailure.get() != null) {
      throw new AssertionError("Native paging callback failed", callbackFailure.get());
    }
    Eviction observed = checkNotNull(eviction.get());
    assertThat(gates.get()).isEqualTo(1);
    assertThat(earlySequence.get()).isLessThan(lateSequence.get());
    assertThat(observed.observation().original().get()).isNull();
    assertThat(producerSpawns.get()).isEqualTo(1);
    if (retireBeforeLate) {
      assertThat(lateSpawns.get()).isEqualTo(0);
      assertThat(lateInput.get()).isNull();
      assertThat(sharedEvents.get()).isEqualTo(0);
      return;
    }
    assertThat(lateSpawns.get()).isEqualTo(1);
    if (!distinctSharedOwner) {
      assertThat(observed.pager().snapshot().synchronousColdReads())
          .isEqualTo(observed.synchronousColdReadsBefore());
    }
    assertThat(observed.pager().snapshot().deserializations())
        .isGreaterThan(observed.deserializationsBefore());
    Fingerprint consumed = checkNotNull(lateInput.get());
    consumed.assertSameFileAs(observed.observation().fingerprint());
    assertThat(consumed.owner()).isEqualTo(distinctSharedOwner ? SECONDARY : PRIMARY);
    assertThat(sharedEvents.get()).isEqualTo(distinctSharedOwner ? 1 : 0);
    if (distinctSharedOwner) {
      checkNotNull(sharedOriginal.get()).assertSameFileAs(observed.observation().fingerprint());
      checkNotNull(sharedTransformed.get()).assertSameFileAs(observed.observation().fingerprint());
      assertThat(sharedOriginal.get().owner()).isEqualTo(PRIMARY);
      assertThat(sharedTransformed.get().owner()).isEqualTo(SECONDARY);
    }
    for (String target : new String[] {EARLY, LATE}) {
      assertThat(
              FileSystemUtils.readContentAsLatin1(
                  Iterables.getOnlyElement(getArtifacts(target)).getPath()))
          .isEqualTo("shared-payload\n");
    }
  }
}
