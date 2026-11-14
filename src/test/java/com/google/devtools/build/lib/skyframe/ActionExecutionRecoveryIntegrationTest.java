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
import static org.junit.Assert.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableMultiset;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.BuildFailedException;
import com.google.devtools.build.lib.actions.LostInputsActionExecutionException;
import com.google.devtools.build.lib.buildtool.buildevent.BuildStartingEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.skyframe.rewinding.RewindingTestsHelper;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager;
import com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePager.Handle;
import com.google.devtools.build.lib.testutil.ActionEventRecorder;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native indirect-input reads and execution-loss recovery, with explicit readiness gates. */
@RunWith(JUnit4.class)
public final class ActionExecutionRecoveryIntegrationTest extends BuildIntegrationTestCase {
  private static final String PRODUCER = "//recovery:producer";
  private static final String CONSUMER = "//recovery:consumer";
  private static final String PRODUCER_DESCRIPTION = "Executing genrule " + PRODUCER;
  private static final String CONSUMER_DESCRIPTION = "Reading indirect input for recovery";
  private static final String CONSUMER_MNEMONIC = "RecoveryConsumer";

  private final ActionEventRecorder recorder = new ActionEventRecorder();
  private final RewindingTestsHelper helper = new RewindingTestsHelper(this, recorder);

  @Override
  protected BlazeRuntime.Builder getRuntimeBuilder() throws Exception {
    return super.getRuntimeBuilder()
        .addBlazeModule(helper.makeControllableActionStrategyModule("standalone"));
  }

  @Before
  public void configureExecution() {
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
                                  if (!isAction(key, PRODUCER)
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
      return release.isDone() ? handle.acquireResident() : null;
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
