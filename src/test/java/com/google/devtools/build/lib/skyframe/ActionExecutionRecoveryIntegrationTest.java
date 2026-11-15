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
package com.google.devtools.build.lib.skyframe;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.packages.Attribute.attr;
import static com.google.devtools.build.lib.packages.BuildType.LABEL;
import static org.junit.Assert.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMultiset;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.AbstractAction;
import com.google.devtools.build.lib.actions.ActionConflictException;
import com.google.devtools.build.lib.actions.ActionExecutionContext;
import com.google.devtools.build.lib.actions.ActionExecutionException;
import com.google.devtools.build.lib.actions.ActionKeyContext;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionOwner;
import com.google.devtools.build.lib.actions.ActionResult;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.actions.InputMetadataProvider;
import com.google.devtools.build.lib.actions.LostInputsActionExecutionException;
import com.google.devtools.build.lib.actions.LostInputsExecException;
import com.google.devtools.build.lib.actions.ScanningActionEvent;
import com.google.devtools.build.lib.actions.StoppedScanningActionEvent;
import com.google.devtools.build.lib.analysis.ConfiguredRuleClassProvider;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.RuleConfiguredTargetBuilder;
import com.google.devtools.build.lib.analysis.RuleConfiguredTargetFactory;
import com.google.devtools.build.lib.analysis.RuleContext;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesProvider;
import com.google.devtools.build.lib.analysis.util.MockRule;
import com.google.devtools.build.lib.buildtool.buildevent.BuildStartingEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.packages.ImplicitOutputsFunction;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.skyframe.rewinding.RewindingTestsHelper;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager.Handle;
import com.google.devtools.build.lib.testutil.ActionEventRecorder;
import com.google.devtools.build.lib.util.FileTypeSet;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryNodeEntry;
import com.google.devtools.build.skyframe.MemoizingEvaluator.GraphTransformerForTesting;
import com.google.devtools.build.skyframe.NotifyingHelper;
import com.google.devtools.build.skyframe.NotifyingHelper.EventType;
import com.google.devtools.build.skyframe.NotifyingHelper.Order;
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HexFormat;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native indirect-input reads and lost-input recovery, with explicit readiness gates. */
@RunWith(JUnit4.class)
public final class ActionExecutionRecoveryIntegrationTest extends BuildIntegrationTestCase {
  private static final String PRODUCER = "//recovery:producer";
  private static final String CONSUMER = "//recovery:consumer";
  private static final String PRODUCER_DESCRIPTION = "Executing genrule " + PRODUCER;
  private static final String CONSUMER_DESCRIPTION = "Reading indirect input for recovery";
  private static final String CONSUMER_MNEMONIC = "RecoveryConsumer";

  private final ActionEventRecorder recorder = new ActionEventRecorder();
  private final RewindingTestsHelper helper = new RewindingTestsHelper(this, recorder);
  private static final AtomicReference<DiscoveryProbe> ACTIVE_DISCOVERY = new AtomicReference<>();
  private final DiscoveryProbe discovery = new DiscoveryProbe();

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder()
        .addBlazeModule(helper.makeControllableActionStrategyModule("standalone"))
        .addBlazeModule(
            new BlazeModule() {
              @Override
              public void initializeRuleClasses(ConfiguredRuleClassProvider.Builder builder) {
                builder.addRuleDefinition(
                    (MockRule)
                        () ->
                            MockRule.factory(DiscoveryRuleFactory.class)
                                .define(
                                    "discovery_consumer",
                                    (rule, unused) ->
                                        rule.add(attr("src", LABEL).allowedFileTypes())
                                            .add(
                                                attr("left", LABEL)
                                                    .allowedFileTypes(FileTypeSet.ANY_FILE))
                                            .add(
                                                attr("right", LABEL)
                                                    .allowedFileTypes(FileTypeSet.ANY_FILE))
                                            .setImplicitOutputsFunction(
                                                ImplicitOutputsFunction.fromTemplates(
                                                    "%{name}.out"))));
              }
            });
  }

  @Before
  public void configureExecution() {
    assertThat(ACTIVE_DISCOVERY.compareAndSet(null, discovery)).isTrue();
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_page_action_values",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs",
        "--rewind_lost_inputs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone",
        "--jobs=4");
    runtimeWrapper.registerSubscriber(recorder);
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void scanning(ScanningActionEvent event) {
            if (event.getActionMetadata() instanceof DiscoveryAction) {
              discovery.scanningEvents.incrementAndGet();
            }
          }

          @Subscribe
          public void stopped(StoppedScanningActionEvent event) {
            if (event.getAction() instanceof DiscoveryAction) {
              discovery.stoppedEvents.incrementAndGet();
            }
          }
        });
  }

  @After
  public void clearDiscoveryFixture() {
    ACTIVE_DISCOVERY.compareAndSet(discovery, null);
  }

  @Test(timeout = 120_000)
  public void physicallyColdIndirectInputYieldsBeforeConsumerExecution() throws Exception {
    writeFixture();
    AtomicReference<ColdRead> coldRead = new AtomicReference<>();
    AtomicInteger suspendedReads = new AtomicInteger();
    NotifyingHelper.Listener listener =
        (key, type, order, context) -> {
          ColdRead observed = coldRead.get();
          if (isAction(key, CONSUMER)
              && type == EventType.ADD_EXTERNAL_DEP
              && order == Order.AFTER
              && observed != null
              && observed.reference().requested.get()
              && !observed.reference().release.isDone()) {
            try {
              assertThat(spawnCount(CONSUMER_DESCRIPTION)).isEqualTo(0);
              suspendedReads.incrementAndGet();
            } finally {
              observed.reference().release.set(null);
            }
          }
        };
    installColdReadTransformer(listener, coldRead);

    try {
      buildTarget(CONSUMER);
    } finally {
      ColdRead observed = coldRead.get();
      if (observed != null) {
        observed.reference().release.set(null);
      }
    }

    ColdRead observed = checkNotNull(coldRead.get());
    assertThat(suspendedReads.get()).isEqualTo(1);
    assertThat(observed.pager().snapshot().deserializations())
        .isGreaterThan(observed.deserializationsBefore());
    assertThat(observed.pager().snapshot().synchronousColdReads())
        .isEqualTo(observed.synchronousColdReadsBefore());
    assertThat(observed.entry().isDone()).isTrue();
    assertThat(observed.entry().getVersion()).isEqualTo(observed.version());
    assertThat(observed.entry().toValueNonBlocking()).isSameInstanceAs(observed.handle());
    assertThat(spawnCount(PRODUCER_DESCRIPTION)).isEqualTo(1);
    assertThat(spawnCount(CONSUMER_DESCRIPTION)).isEqualTo(1);
    assertThat(recorder.getActionRewoundEvents()).isEmpty();
    assertOutput();
  }

  @Test(timeout = 120_000)
  public void executionLossSurvivesRecoveryYieldAndDiscoveryStateEviction() throws Exception {
    writeFixture();
    AtomicReference<OutputStream> originalOutput = failFirstConsumerAttempt();
    AtomicReference<LostInputsActionExecutionException> originalFailure = new AtomicReference<>();
    AtomicInteger recoveryVisits = new AtomicInteger();
    AtomicBoolean dropped = new AtomicBoolean();
    SettableFuture<Void> recoveryReady = SettableFuture.create();
    getSkyframeExecutor().skyframeActionExecutor.lostInputRecoveryObserverForTesting =
        (failure, env) -> {
          assertThat(failure.isFromInputDiscovery()).isFalse();
          if (recoveryVisits.getAndIncrement() == 0) {
            originalFailure.set(failure);
            // This is a synthetic rewind-planning wait, not another physical page eviction.
            env.dependOnFuture(Futures.nonCancellationPropagating(recoveryReady));
          } else {
            assertThat(failure).isSameInstanceAs(originalFailure.get());
            assertThat(dropped.get()).isTrue();
          }
        };
    injectListenerAtStartOfNextBuild(
        (key, type, order, context) -> {
          if (isAction(key, CONSUMER)
              && type == EventType.ADD_EXTERNAL_DEP
              && order == Order.AFTER
              && recoveryVisits.get() == 1
              && dropped.compareAndSet(false, true)) {
            try {
              assertThat(spawnCount(CONSUMER_DESCRIPTION)).isEqualTo(1);
              assertThat(recorder.getActionRewoundEvents()).isEmpty();
              assertContextStillOpen(checkNotNull(originalOutput.get()));
              getSkyframeExecutor().dropUnnecessaryTemporarySkyframeState();
            } finally {
              recoveryReady.set(null);
            }
          }
        });

    try {
      buildTarget(CONSUMER);
    } finally {
      recoveryReady.set(null);
    }

    helper.verifyAllSpawnShimsConsumed();
    assertThat(dropped.get()).isTrue();
    assertThat(recoveryVisits.get()).isEqualTo(2);
    assertThat(spawnCount(PRODUCER_DESCRIPTION)).isEqualTo(2);
    assertThat(spawnCount(CONSUMER_DESCRIPTION)).isEqualTo(2);
    assertThat(recorder.getActionRewoundEvents()).hasSize(1);
    assertThat(recorder.getActionRewoundEvents().get(0).getRelativeActionStartTimeNanos())
        .isEqualTo(
            recorder.getActionStartedEvents().stream()
                .filter(event -> event.getAction().getMnemonic().equals(CONSUMER_MNEMONIC))
                .findFirst()
                .orElseThrow()
                .getNanoTimeStart());
    assertThat(recorder.getActionRewoundEvents().get(0).getFailedRewoundAction().getMnemonic())
        .isEqualTo(CONSUMER_MNEMONIC);
    assertContextClosed(checkNotNull(originalOutput.get()));
    assertOutput();
  }

  @Test(timeout = 120_000)
  public void failedRecoveryReadinessAbandonsAttemptWithoutReplay() throws Exception {
    writeFixture();
    AtomicReference<OutputStream> originalOutput = failFirstConsumerAttempt();
    AtomicReference<LostInputsActionExecutionException> originalFailure = new AtomicReference<>();
    AtomicInteger recoveryVisits = new AtomicInteger();
    AtomicBoolean failedReadiness = new AtomicBoolean();
    SettableFuture<Void> readiness = SettableFuture.create();
    SkyValueReference unavailable =
        new SkyValueReference() {
          @Override
          public Lease acquireResident() {
            return null;
          }

          @Override
          public ListenableFuture<Void> requestResident() {
            return Futures.nonCancellationPropagating(readiness);
          }

          @Override
          public void graphPublished(SkyKey key, Version version) {
            throw new AssertionError("Readiness fixture must not be published into the graph");
          }
        };
    getSkyframeExecutor().skyframeActionExecutor.lostInputRecoveryObserverForTesting =
        (failure, env) -> {
          assertThat(failure.isFromInputDiscovery()).isFalse();
          if (recoveryVisits.getAndIncrement() == 0) {
            originalFailure.set(failure);
          } else {
            assertThat(failure).isSameInstanceAs(originalFailure.get());
          }
          // No payload is stored here: this separately tests the evaluator's failed-read cleanup.
          assertThat(env.getValueFromReference(unavailable)).isNull();
        };
    injectListenerAtStartOfNextBuild(
        (key, type, order, context) -> {
          if (isAction(key, CONSUMER)
              && type == EventType.ADD_EXTERNAL_DEP
              && order == Order.AFTER
              && recoveryVisits.get() == 1
              && failedReadiness.compareAndSet(false, true)) {
            try {
              assertThat(spawnCount(CONSUMER_DESCRIPTION)).isEqualTo(1);
              assertContextStillOpen(checkNotNull(originalOutput.get()));
              getSkyframeExecutor().dropUnnecessaryTemporarySkyframeState();
            } finally {
              readiness.setException(new IOException("injected recovery read failure"));
            }
          }
        });

    try {
      assertThrows(BuildFailedException.class, () -> buildTarget(CONSUMER));
    } finally {
      readiness.setException(new IOException("test ended"));
    }

    helper.verifyAllSpawnShimsConsumed();
    assertThat(failedReadiness.get()).isTrue();
    assertThat(recoveryVisits.get()).isEqualTo(2);
    assertThat(spawnCount(PRODUCER_DESCRIPTION)).isEqualTo(1);
    assertThat(spawnCount(CONSUMER_DESCRIPTION)).isEqualTo(1);
    assertThat(recorder.getActionRewoundEvents()).isEmpty();
    assertThat(
            recorder.getActionCompletionEvents().stream()
                .filter(event -> event.getAction().getMnemonic().equals(CONSUMER_MNEMONIC))
                .count())
        .isEqualTo(1);
    assertContextClosed(checkNotNull(originalOutput.get()));
    assertThat(getSkyframeExecutor().skyframeActionExecutor.lostInputRecoveryObserverForTesting)
        .isNull();
  }

  private AtomicReference<OutputStream> failFirstConsumerAttempt() {
    AtomicReference<OutputStream> originalOutput = new AtomicReference<>();
    helper.addSpawnShim(
        CONSUMER_DESCRIPTION,
        (spawn, context) -> {
          assertThat(spawn.getResourceOwner().discoversInputs()).isTrue();
          OutputStream stream = context.getFileOutErr().getOutputStream();
          stream.write(new byte[] {'r'});
          stream.flush();
          originalOutput.set(stream);
          return helper.createLostInputsExecException(spawn, context, "producer.out");
        });
    return originalOutput;
  }

  @Test(timeout = 120_000)
  public void discoveryLossSurvivesStateEvictionAndPhysicalInputRestoration() throws Exception {
    exerciseDiscoveryRecovery(/* failReadiness= */ false);
  }

  @Test(timeout = 120_000)
  public void failedPhysicalDiscoveryRecoveryAbandonsWithoutExecutionEvents() throws Exception {
    exerciseDiscoveryRecovery(/* failReadiness= */ true);
  }

  private void exerciseDiscoveryRecovery(boolean failReadiness) throws Exception {
    write("recovery/left", "");
    write("recovery/right", "");
    write(
        "recovery/BUILD",
        """
        genrule(name = "producer", outs = ["producer.out"], cmd = "printf indirect-payload > $@")
        discovery_consumer(name = "consumer", src = ":producer", left = "left", right = "right")
        """);
    AtomicBoolean armed = new AtomicBoolean();
    AtomicBoolean dropped = new AtomicBoolean();
    AtomicBoolean restored = new AtomicBoolean();
    AtomicInteger visits = new AtomicInteger();
    AtomicReference<ColdRead> cold = new AtomicReference<>();
    AtomicReference<ActionExecutionState> owned = new AtomicReference<>();
    SettableFuture<Void> allowRecovery = SettableFuture.create();
    getSkyframeExecutor().skyframeActionExecutor.lostInputRecoveryObserverForTesting =
        (failure, env) -> {
          assertThat(failure).isSameInstanceAs(discovery.failure.get());
          assertThat(failure.isFromInputDiscovery()).isTrue();
          assertThat(failure.isActionStartedEventAlreadyEmitted()).isFalse();
          assertContextClosed(checkNotNull(discovery.output.get()));
          ActionExecutionState state =
              getSkyframeExecutor()
                  .skyframeActionExecutor
                  .probeActionExecution(checkNotNull(discovery.action.get()));
          assertThat(state.ownsLostInputFailure(state.executionOwner(), failure)).isTrue();
          int visit = visits.incrementAndGet();
          if (visit == 1) {
            owned.set(state);
            // First evict compute state; the next activation must hydrate an actual cold input.
            env.dependOnFuture(Futures.nonCancellationPropagating(allowRecovery));
          } else {
            assertThat(state).isSameInstanceAs(owned.get());
            assertThat(dropped.get()).isTrue();
            // The second catch reaches the cold lookup; the third observes its completed gate.
            assertThat(visit).isAtMost(3);
            assertThat(restored.get()).isEqualTo(visit == 3);
            if (visit == 2) {
              // Fixture setup: ordinary restarts retain generation-owned dependency leases even
              // after compute-state eviction. The discovery context is closed and its old input
              // state has now been dropped, so release this consumer's last producer-value pin
              // before forcing a physical cold read. This does not assert automatic production
              // retirement of recovery leases, or release another computation's ownership.
              Handle producer =
                  checkNotNull(
                      getSkyframeExecutor()
                          .getSkyWalkerActionValuePagerForTesting()
                          .find((ActionLookupData) Artifact.key(discovery.action.get().producer)));
              assertThat(producer.isResident()).isTrue();
              env.releaseValue(checkNotNull(env.getValueFromReference(producer)));
            }
          }
        };
    installColdReadTransformer(
        (key, type, order, context) -> {
          if (!isAction(key, CONSUMER)
              || type != EventType.ADD_EXTERNAL_DEP
              || order != Order.AFTER
              || visits.get() == 0
              || restored.get()) {
            return;
          }
          assertThat(discovery.scans.get()).isEqualTo(1);
          assertThat(discovery.executions.get()).isEqualTo(0);
          assertThat(discovery.scanningEvents.get()).isEqualTo(1);
          assertThat(discovery.stoppedEvents.get()).isEqualTo(1);
          assertThat(recorder.getActionRewoundEvents()).isEmpty();
          assertThat(
                  recorder.getActionStartedEvents().stream()
                      .filter(event -> event.getAction().getMnemonic().equals(CONSUMER_MNEMONIC))
                      .count())
              .isEqualTo(0);
          if (dropped.compareAndSet(false, true)) {
            getSkyframeExecutor().dropUnnecessaryTemporarySkyframeState();
            armed.set(true);
            allowRecovery.set(null);
            return;
          }
          ColdRead observed = cold.get();
          if (observed != null
              && observed.reference().requested.get()
              && restored.compareAndSet(false, true)) {
            assertThat(observed.entry().isDone()).isTrue();
            assertThat(observed.entry().getVersion()).isEqualTo(observed.version());
            assertThat(owned.get().hasPendingLostInputs(owned.get().executionOwner())).isTrue();
            getSkyframeExecutor().dropUnnecessaryTemporarySkyframeState();
            if (failReadiness) {
              observed
                  .reference()
                  .release
                  .setException(new IOException("discovery restore failed"));
            } else {
              // Do not substitute the old generation after the subsequent native rewind.
              armed.set(false);
              observed.reference().release.set(null);
            }
          }
        },
        cold,
        armed::get);
    try {
      if (failReadiness) {
        assertThrows(BuildFailedException.class, () -> buildTarget(CONSUMER));
      } else {
        buildTarget(CONSUMER);
      }
    } finally {
      armed.set(false);
      allowRecovery.set(null);
      if (cold.get() != null) {
        cold.get().reference().release.set(null);
      }
    }
    ColdRead observed = checkNotNull(cold.get());
    ActionExecutionState state = checkNotNull(owned.get());
    assertThat(dropped.get()).isTrue();
    assertThat(restored.get()).isTrue();
    if (!failReadiness) {
      assertThat(observed.pager().snapshot().deserializations())
          .isGreaterThan(observed.deserializationsBefore());
    }
    assertThat(observed.pager().snapshot().synchronousColdReads())
        .isEqualTo(observed.synchronousColdReadsBefore());
    assertThat(state.hasPendingLostInputs(state.executionOwner())).isFalse();
    assertThat(state.abandonLostInputRecovery()).isNull();
    assertContextClosed(checkNotNull(discovery.output.get()));
    assertThat(recorder.getActionRewoundEvents()).isEmpty();
    int executed = failReadiness ? 0 : 1;
    assertThat(discovery.executions.get()).isEqualTo(executed);
    assertThat(discovery.scans.get()).isEqualTo(failReadiness ? 1 : 2);
    assertThat(visits.get()).isEqualTo(3);
    assertThat(discovery.scanningEvents.get()).isEqualTo(discovery.scans.get());
    assertThat(discovery.stoppedEvents.get()).isEqualTo(discovery.scans.get());
    assertThat(spawnCount(PRODUCER_DESCRIPTION)).isEqualTo(failReadiness ? 1 : 2);
    assertThat(
            recorder.getActionStartedEvents().stream()
                .filter(event -> event.getAction().getMnemonic().equals(CONSUMER_MNEMONIC))
                .count())
        .isEqualTo(executed);
    assertThat(
            recorder.getActionCompletionEvents().stream()
                .filter(event -> event.getAction().getMnemonic().equals(CONSUMER_MNEMONIC))
                .count())
        .isEqualTo(executed);
    assertThat(getSkyframeExecutor().skyframeActionExecutor.lostInputRecoveryObserverForTesting)
        .isNull();
    if (!failReadiness) {
      assertOutput();
    }
  }

  private static void assertContextStillOpen(OutputStream stream) {
    try {
      stream.write(new byte[] {'w'});
      stream.flush();
    } catch (IOException e) {
      throw new AssertionError("Pending recovery closed its execution context prematurely", e);
    }
  }

  private static void assertContextClosed(OutputStream stream) {
    // FileOutErr's byte-array write propagates the underlying native stream's closed-file error.
    // This proves closure, not a close-call count; exact-once ownership is covered by state tests.
    assertThrows(IOException.class, () -> stream.write(new byte[] {'x'}));
  }

  private int spawnCount(String description) {
    return ImmutableMultiset.copyOf(helper.getExecutedSpawnDescriptions()).count(description);
  }

  private void assertOutput() throws Exception {
    assertThat(readContentAsLatin1String(Iterables.getOnlyElement(getArtifacts(CONSUMER))))
        .isEqualTo("indirect-payload");
  }

  private static boolean isAction(SkyKey key, String label) {
    return key instanceof ActionLookupData action
        && action.getLabel() != null
        && action.getLabel().toString().equals(label);
  }

  private void writeFixture() throws IOException {
    write(
        "recovery/defs.bzl",
        """
        def _consumer(ctx):
            other1 = ctx.actions.declare_file("other1")
            other2 = ctx.actions.declare_file("other2")
            ctx.actions.write(other1, "")
            ctx.actions.write(other2, "")
            out = ctx.actions.declare_file("consumer.out")
            unused = ctx.actions.declare_file("consumer.unused")
            script = ctx.actions.declare_file("consumer.sh")
            ctx.actions.write(
                script,
                '#!/bin/sh\\ncat "$1" "$2" "$3" > "$4"; : > "$5"\\n',
                is_executable = True,
            )
            producer = ctx.file.src
            ctx.actions.run(
                inputs = depset([other1], transitive = [depset([other2, producer])]),
                outputs = [out, unused],
                unused_inputs_list = unused,
                mnemonic = "RecoveryConsumer",
                progress_message = "Reading indirect input for recovery",
                executable = script,
                toolchain = None,
                arguments = [other1.path, other2.path, producer.path, out.path, unused.path],
            )
            return DefaultInfo(files = depset([out]))
        consumer = rule(implementation = _consumer, attrs = {"src": attr.label(allow_single_file = True)})
        """);
    write(
        "recovery/BUILD",
        """
        load(":defs.bzl", "consumer")
        genrule(name = "producer", outs = ["producer.out"], cmd = "printf indirect-payload > $@")
        consumer(name = "consumer", src = ":producer")
        """);
  }

  private static final class DiscoveryProbe {
    final AtomicInteger scans = new AtomicInteger();
    final AtomicInteger executions = new AtomicInteger();
    final AtomicInteger scanningEvents = new AtomicInteger();
    final AtomicInteger stoppedEvents = new AtomicInteger();
    final AtomicReference<DiscoveryAction> action = new AtomicReference<>();
    final AtomicReference<LostInputsActionExecutionException> failure = new AtomicReference<>();
    final AtomicReference<OutputStream> output = new AtomicReference<>();
  }

  /** A native test rule exercises Action.discoverInputs without a production discovery hook. */
  public static final class DiscoveryRuleFactory implements RuleConfiguredTargetFactory {
    @Override
    public ConfiguredTarget create(RuleContext context)
        throws InterruptedException, RuleErrorException, ActionConflictException {
      Artifact producer = checkNotNull(context.getPrerequisiteArtifact("src"));
      Artifact left = checkNotNull(context.getPrerequisiteArtifact("left"));
      Artifact right = checkNotNull(context.getPrerequisiteArtifact("right"));
      Artifact output = Iterables.getOnlyElement(context.getOutputArtifacts());
      NestedSet<Artifact> inputs =
          NestedSetBuilder.<Artifact>stableOrder()
              .add(left)
              .addTransitive(
                  NestedSetBuilder.<Artifact>stableOrder().add(right).add(producer).build())
              .build();
      DiscoveryProbe probe = checkNotNull(ACTIVE_DISCOVERY.get());
      DiscoveryAction action =
          new DiscoveryAction(context.getActionOwner(), inputs, producer, output, probe);
      probe.action.set(action);
      context.registerAction(action);
      return new RuleConfiguredTargetBuilder(context)
          .setFilesToBuild(NestedSetBuilder.<Artifact>stableOrder().add(output).build())
          .setRunfilesSupport(null, null)
          .add(RunfilesProvider.class, RunfilesProvider.simple(Runfiles.EMPTY))
          .build();
    }
  }

  private static final class DiscoveryAction extends AbstractAction {
    private final NestedSet<Artifact> originalInputs;
    private final Artifact producer;
    private final DiscoveryProbe probe;
    private boolean discovered;

    DiscoveryAction(
        ActionOwner owner,
        NestedSet<Artifact> inputs,
        Artifact producer,
        Artifact output,
        DiscoveryProbe probe) {
      super(owner, inputs, ImmutableList.of(output));
      originalInputs = inputs;
      this.producer = producer;
      this.probe = probe;
    }

    @Override
    public boolean discoversInputs() {
      return true;
    }

    @Override
    protected boolean inputsDiscovered() {
      return discovered;
    }

    @Override
    protected void setInputsDiscovered(boolean value) {
      discovered = value;
    }

    @Override
    public NestedSet<Artifact> getOriginalInputs() {
      return originalInputs;
    }

    @Override
    public NestedSet<Artifact> getMandatoryInputs() {
      return originalInputs;
    }

    @Override
    public NestedSet<Artifact> getAllowedDerivedInputs() {
      return originalInputs;
    }

    @Override
    public NestedSet<Artifact> discoverInputs(ActionExecutionContext context)
        throws ActionExecutionException {
      if (probe.scans.incrementAndGet() == 1) {
        try {
          OutputStream output = context.getFileOutErr().getOutputStream();
          output.write(new byte[] {'d'});
          output.flush();
          probe.output.set(output);
          String digest =
              HexFormat.of()
                  .formatHex(
                      checkNotNull(context.getInputMetadataProvider().getInputMetadata(producer))
                          .getDigest());
          LostInputsActionExecutionException failure =
              (LostInputsActionExecutionException)
                  ActionExecutionException.fromExecException(
                      new LostInputsExecException(ImmutableSetMultimap.of(digest, producer)), this);
          probe.failure.set(failure);
          throw failure;
        } catch (IOException unexpected) {
          throw new AssertionError(unexpected);
        }
      }
      updateInputs(originalInputs);
      return originalInputs;
    }

    @Override
    public ActionResult execute(ActionExecutionContext context) {
      probe.executions.incrementAndGet();
      try {
        FileSystemUtils.copyFile(
            context.getInputPath(producer), context.getInputPath(getPrimaryOutput()));
      } catch (IOException unexpected) {
        throw new AssertionError(unexpected);
      }
      return ActionResult.EMPTY;
    }

    @Override
    public String getMnemonic() {
      return CONSUMER_MNEMONIC;
    }

    @Override
    protected void computeKey(
        ActionKeyContext actionKeyContext,
        @Nullable InputMetadataProvider inputMetadataProvider,
        Fingerprint fingerprint) {
      fingerprint.addString("skywalker-native-discovery-recovery-v1");
    }
  }

  private record ColdRead(
      SkyWalkerActionValuePager pager,
      Handle handle,
      InMemoryNodeEntry entry,
      InMemoryNodeEntry gatedEntry,
      Version version,
      GatedReference reference,
      long deserializationsBefore,
      long synchronousColdReadsBefore) {}

  private void installColdReadTransformer(
      NotifyingHelper.Listener listener, AtomicReference<ColdRead> observation) {
    installColdReadTransformer(listener, observation, () -> true);
  }

  private void installColdReadTransformer(
      NotifyingHelper.Listener listener,
      AtomicReference<ColdRead> observation,
      BooleanSupplier armed) {
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void buildStarting(BuildStartingEvent event) {
            getSkyframeExecutor()
                .getEvaluator()
                .injectGraphTransformerForTesting(
                    new GraphTransformerForTesting() {
                      @Override
                      public InMemoryGraph transform(InMemoryGraph graph) {
                        InMemoryGraph notifying =
                            NotifyingHelper.makeNotifyingTransformer(listener).transform(graph);
                        InMemoryGraph wrapped = mock(InMemoryGraph.class, delegatesTo(notifying));
                        doAnswer(
                                invocation -> {
                                  SkyKey key = invocation.getArgument(0);
                                  InMemoryNodeEntry entry = notifying.getIfPresent(key);
                                  if (!armed.getAsBoolean()
                                      || !isAction(key, PRODUCER)
                                      || entry == null
                                      || !entry.isDone()) {
                                    return entry;
                                  }
                                  synchronized (observation) {
                                    if (observation.get() == null) {
                                      SkyWalkerActionValuePager pager =
                                          checkNotNull(
                                              getSkyframeExecutor()
                                                  .getSkyWalkerActionValuePagerForTesting());
                                      Handle handle =
                                          checkNotNull(pager.find((ActionLookupData) key));
                                      assertThat(entry.toValueNonBlocking())
                                          .isSameInstanceAs(handle);
                                      handle.durableReady().get(30, TimeUnit.SECONDS);
                                      GcFinalization.awaitDone(
                                          () -> handle.tryEvict() || !handle.isResident());
                                      assertThat(handle.isResident()).isFalse();
                                      GatedReference reference = new GatedReference(handle);
                                      InMemoryNodeEntry gated =
                                          mock(InMemoryNodeEntry.class, delegatesTo(entry));
                                      doAnswer(unused -> reference)
                                          .when(gated)
                                          .toValueNonBlocking();
                                      observation.set(
                                          new ColdRead(
                                              pager,
                                              handle,
                                              entry,
                                              gated,
                                              entry.getVersion(),
                                              reference,
                                              pager.snapshot().deserializations(),
                                              pager.snapshot().synchronousColdReads()));
                                    }
                                    return observation.get().gatedEntry();
                                  }
                                })
                            .when(wrapped)
                            .getIfPresent(any());
                        return wrapped;
                      }

                      @Override
                      public ProcessableGraph transform(ProcessableGraph graph) {
                        throw new AssertionError("Fixture requires the native in-memory graph");
                      }
                    });
          }
        });
  }

  /** Delays readiness after a verified physical eviction without retaining any decoded payload. */
  private static final class GatedReference implements SkyValueReference {
    private final Handle handle;
    private final SettableFuture<Void> release = SettableFuture.create();
    private final AtomicBoolean requested = new AtomicBoolean();

    GatedReference(Handle handle) {
      this.handle = handle;
      assertThat(handle.usesReadScopes()).isFalse();
    }

    @Override
    public Lease acquireResident() {
      if (!release.isDone()) {
        return null;
      }
      try {
        Futures.getDone(release);
        return handle.acquireResident();
      } catch (ExecutionException | CancellationException failure) {
        return null;
      }
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      requested.set(true);
      return Futures.nonCancellationPropagating(
          Futures.whenAllSucceed(handle.requestResident(), release)
              .call(() -> null, MoreExecutors.directExecutor()));
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      throw new AssertionError("Read wrapper must not replace the native graph reference");
    }
  }
}
