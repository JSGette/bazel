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
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import com.google.devtools.build.skyframe.SkyFunction.Environment.ClassToInstanceMapSkyKeyComputeState;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

/**
 * Native evaluator/controller proof. The file ledger is a test implementation, not a cache engine.
 */
@RunWith(TestParameterInjector.class)
public final class InvocationDependencyTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  private final InMemoryGraph graph = new InMemoryGraphImpl();
  private final GraphTester tester = new GraphTester();
  private final StoredEventHandler events = new StoredEventHandler();
  private int version;

  @Test
  public void nativeControllerRetiresHistoryAndSurvivesCursorEviction(
      @TestParameter({"8", "128"}) int size, @TestParameter boolean keepsEdges) throws Exception {
    InMemoryGraph activeGraph =
        keepsEdges
            ? graph
            : new InMemoryGraphImpl.EdgelessInMemoryGraphImpl(/* usePooledInterning= */ false);
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 2);
      AtomicInteger computes = new AtomicInteger();
      List<SkyKey> children = children(size, computes);
      AtomicBoolean dropped = new AtomicBoolean();
      AtomicReference<ParallelEvaluator> evaluator = new AtomicReference<>();
      AtomicInteger maxEdges = new AtomicInteger();
      controller(
          key,
          children,
          env -> {
            maxEdges.accumulateAndGet(env.getTemporaryDirectDeps().numElements(), Math::max);
            if (ledger.records.get() >= size / 2
                && evaluator
                        .get()
                        .evaluatorContext
                        .invocationController(key)
                        .pendingCountForTesting()
                    == 2
                && dropped.compareAndSet(false, true)) {
              // Required receipts must survive this independently of the caller's evictable cursor.
              evaluator.get().stateCache.invalidateAll();
            }
          });
      evaluator.set(
          evaluator(
              EvaluationProgressReceiver.NULL,
              activeGraph,
              keepsEdges ? IntVersion.of(version++) : Version.constant()));

      EvaluationResult<SkyValue> result = evaluate(key, evaluator.get());

      assertThat(result.hasError()).isFalse();
      assertThat(dropped.get()).isTrue();
      assertThat(computes.get()).isEqualTo(size);
      assertThat(ledger.records.get()).isEqualTo(size);
      assertThat(maxEdges.get()).isAtMost(2);
      InMemoryNodeEntry controllerEntry = activeGraph.getIfPresent(key);
      assertThat(controllerEntry.isDone()).isTrue();
      assertThat(controllerEntry.keepsEdges()).isEqualTo(keepsEdges);
      if (keepsEdges) {
        assertThat(controllerEntry.getDirectDeps()).isEmpty();
      } else {
        assertThat(controllerEntry).isInstanceOf(NonIncrementalInMemoryNodeEntry.class);
      }
      InvocationDependencyState state = evaluator.get().evaluatorContext.invocationController(key);
      assertThat(state.peakPendingForTesting()).isAtMost(2);
      assertThat(state.pendingCountForTesting()).isEqualTo(0);
      assertThat(state.retiredForTesting()).isEqualTo(size);
      for (SkyKey child : children) {
        InMemoryNodeEntry childEntry = activeGraph.getIfPresent(child);
        assertThat(childEntry.isDone()).isTrue();
        assertThat(childEntry.keepsEdges()).isEqualTo(keepsEdges);
        // DONE edgeless nodes deliberately reject inspection of their discarded reverse deps.
        if (keepsEdges) {
          assertThat(childEntry.getReverseDepsForDoneEntry()).doesNotContain(key);
        } else {
          assertThat(childEntry).isInstanceOf(NonIncrementalInMemoryNodeEntry.class);
        }
      }
    }
  }

  @Test
  public void windowRefillsPastSlowFirstChildIncludingCachedDone(
      @TestParameter boolean cachedSecond, @TestParameter boolean keepsEdges) throws Exception {
    InMemoryGraph activeGraph =
        keepsEdges
            ? graph
            : new InMemoryGraphImpl.EdgelessInMemoryGraphImpl(/* usePooledInterning= */ false);
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 2);
      SkyKey slow = GraphTester.skyKey("slow");
      SkyKey fast = GraphTester.skyKey("fast");
      SkyKey refill = GraphTester.skyKey("refill");
      SettableFuture<Void> releaseSlow = SettableFuture.create();
      AtomicInteger fastCalls = new AtomicInteger();
      Event replayableEvent = Event.error("fast-child-event");
      assertThat(replayableEvent.storeForReplay()).isTrue();
      tester
          .getOrCreate(slow)
          .setBuilder(
              (unused, env) -> {
                if (!releaseSlow.isDone()) {
                  env.dependOnFuture(releaseSlow);
                  return null;
                }
                return new StringValue("slow");
              });
      tester
          .getOrCreate(fast)
          .setBuilder(
              (unused, env) -> {
                fastCalls.incrementAndGet();
                env.getListener().handle(replayableEvent);
                env.getListener().handle(Event.warn("fast-child-warning"));
                return new StringValue("fast");
              });
      if (cachedSecond) {
        assertThat(
                evaluate(
                        fast,
                        evaluator(
                            EvaluationProgressReceiver.NULL,
                            activeGraph,
                            keepsEdges ? IntVersion.of(version++) : Version.constant()))
                    .hasError())
            .isFalse();
        events.clear();
      }
      tester
          .getOrCreate(refill)
          .setBuilder(
              (unused, env) -> {
                assertThat(releaseSlow.isDone()).isFalse();
                releaseSlow.set(null);
                return new StringValue("refill");
              });
      controller(key, List.of(slow, fast, refill), unused -> {});

      ParallelEvaluator activeEvaluator =
          evaluator(
              EvaluationProgressReceiver.NULL,
              activeGraph,
              keepsEdges ? IntVersion.of(version++) : Version.constant());
      assertThat(evaluate(key, activeEvaluator).hasError()).isFalse();
      assertThat(fastCalls.get()).isEqualTo(1);
      assertThat(
              events.getEvents().stream()
                  .filter(event -> event.getMessage().equals("fast-child-event"))
                  .count())
          .isEqualTo(1);
      // Native warnings are deliberately not stored for replay, unlike the event above.
      assertThat(
              events.getEvents().stream()
                  .filter(event -> event.getMessage().equals("fast-child-warning"))
                  .count())
          .isEqualTo(cachedSecond ? 0 : 1);
      assertThat(ledger.records.get()).isEqualTo(3);
      assertThat(activeEvaluator.evaluatorContext.invocationController(key).retiredForTesting())
          .isEqualTo(3);
    }
  }

  @Test
  public void edgelessChildErrorIsPropagatedWithoutSuccessfulReceipt() throws Exception {
    var edgeless = new InMemoryGraphImpl.EdgelessInMemoryGraphImpl(/* usePooledInterning= */ false);
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 1);
      SkyKey child = GraphTester.skyKey("edgeless-failed-child");
      AtomicInteger computes = new AtomicInteger();
      tester
          .getOrCreate(child)
          .setBuilder(
              (unused, env) -> {
                computes.incrementAndGet();
                throw new TestFailure("edgeless child failure");
              });
      controller(key, List.of(child), unused -> {});

      EvaluationResult<SkyValue> result =
          evaluate(key, evaluator(EvaluationProgressReceiver.NULL, edgeless, Version.constant()));

      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException())
          .hasMessageThat()
          .contains("edgeless child failure");
      assertThat(computes.get()).isEqualTo(1);
      assertThat(ledger.records.get()).isEqualTo(0);
      assertThat(ledger.contains(child).get()).isFalse();
    }
  }

  @Test
  public void doneBeforeSignalCannotRetireOrRefillUntilSignalDelivered() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 2);
      SkyKey slow = GraphTester.skyKey("slow");
      SkyKey fast = GraphTester.skyKey("fast");
      SkyKey refill = GraphTester.skyKey("refill");
      SettableFuture<Void> releaseSlow = SettableFuture.create();
      CountDownLatch fastPublished = new CountDownLatch(1);
      CountDownLatch releaseSignal = new CountDownLatch(1);
      CountDownLatch durable = new CountDownLatch(1);
      ledger.onRecord =
          child -> {
            if (child.equals(fast)) {
              durable.countDown();
            }
          };
      tester
          .getOrCreate(slow)
          .setBuilder(
              (unused, env) -> {
                if (!releaseSlow.isDone()) {
                  env.dependOnFuture(releaseSlow);
                  return null;
                }
                return new StringValue("slow");
              });
      tester.getOrCreate(fast).setConstantValue(new StringValue("fast"));
      tester
          .getOrCreate(refill)
          .setBuilder(
              (unused, env) -> {
                assertThat(releaseSignal.getCount()).isEqualTo(0);
                releaseSlow.set(null);
                return new StringValue("refill");
              });
      controller(key, List.of(slow, fast, refill), unused -> {});
      AtomicReference<ParallelEvaluator> active = new AtomicReference<>();
      EvaluationProgressReceiver receiver =
          new EvaluationProgressReceiver() {
            @Override
            public void evaluated(
                SkyKey child,
                EvaluationState state,
                SkyValue value,
                ErrorInfo error,
                GroupedDeps deps) {
              if (child.equals(fast)) {
                fastPublished.countDown();
                active.get().evaluatorContext.getVisitor().enqueueEvaluation(key, null, true);
                assertThat(
                        Uninterruptibles.awaitUninterruptibly(releaseSignal, 10, TimeUnit.SECONDS))
                    .isTrue();
              }
            }
          };
      active.set(evaluator(receiver));
      AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
      TestThread thread = new TestThread(() -> result.set(active.get().eval(List.of(key))));
      thread.start();
      try {
        assertThat(fastPublished.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(durable.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(entry(key).getTemporaryDirectDeps().contains(fast)).isTrue();
        assertThat(entry(fast).getReverseDepsForDoneEntry()).contains(key);
        assertThat(graph.get(null, QueryableGraph.Reason.OTHER, refill)).isNull();
        releaseSignal.countDown();
        thread.joinAndAssertState(20_000);
        assertThat(result.get().hasError()).isFalse();
      } finally {
        releaseSignal.countDown();
        releaseSlow.set(null);
        thread.interrupt();
        thread.join(10_000);
      }
    }
  }

  @Test
  public void lateChildFailurePreservesRootCauseWithoutBubblingLedgerIo(
      @TestParameter boolean cachedFailure) throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 2);
      List<SkyKey> children = children(20, new AtomicInteger());
      SkyKey failure = GraphTester.skyKey("failure");
      tester
          .getOrCreate(failure)
          .setBuilder(
              (unused, env) -> {
                throw new TestFailure("late child");
              });
      if (cachedFailure) {
        assertThat(evaluate(failure, evaluator(EvaluationProgressReceiver.NULL)).hasError())
            .isTrue();
      }
      children.add(failure);
      controller(key, children, env -> assertThat(env.inErrorBubbling()).isFalse());

      EvaluationResult<SkyValue> result = evaluate(key, evaluator(EvaluationProgressReceiver.NULL));

      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException()).hasMessageThat().contains("late child");
      assertThat(ledger.contains(failure).get()).isFalse();
      assertThat(ledger.records.get()).isAtLeast(18);
    }
  }

  @Test
  public void ledgerFailureIsCheckedAndDoesNotAcknowledgeChild() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 2);
      List<SkyKey> children = children(8, new AtomicInteger());
      ledger.failRecord = children.get(3);
      controller(key, children, unused -> {});
      EvaluationResult<SkyValue> result = evaluate(key, evaluator(EvaluationProgressReceiver.NULL));
      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException()).hasMessageThat().contains("ledger failed");
      assertThat(ledger.contains(children.get(3)).get()).isFalse();
    }
  }

  @Test
  public void failedReceiptAbortsWithoutWaitingForUnrelatedChild() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 2);
      SkyKey blocked = GraphTester.skyKey("blocked-child");
      SkyKey failedReceipt = GraphTester.skyKey("failed-receipt");
      SettableFuture<Void> neverCompletes = SettableFuture.create();
      tester
          .getOrCreate(blocked)
          .setBuilder(
              (unused, env) -> {
                env.dependOnFuture(neverCompletes);
                return null;
              });
      tester.getOrCreate(failedReceipt).setConstantValue(new StringValue("completed action"));
      ledger.failRecord = failedReceipt;
      controller(key, List.of(blocked, failedReceipt), unused -> {});
      ParallelEvaluator evaluator = evaluator(EvaluationProgressReceiver.NULL);

      EvaluationResult<SkyValue> result = evaluate(key, evaluator);

      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException()).hasMessageThat().contains("ledger failed");
      assertThat(entry(key).isDone()).isFalse();
      assertThat(evaluator.evaluatorContext.invocationController(key).pendingCountForTesting())
          .isEqualTo(0);
      assertThat(ledger.records.get()).isEqualTo(0);
      neverCompletes.set(null);
      assertThat(evaluator.stateCache.getIfPresent(key)).isNull();
    }
  }

  @Test
  public void resetFailsClosedBeforeNativeRewind() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 1);
      SkyKey child = GraphTester.skyKey("reset");
      tester.getOrCreate(child).setBuilder((unused, env) -> SkyFunction.Reset.selfOnly(child));
      controller(key, List.of(child), unused -> {});
      EvaluationResult<SkyValue> result = evaluate(key, evaluator(EvaluationProgressReceiver.NULL));
      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException()).hasMessageThat().contains("Reset and rewind");
      assertThat(ledger.records.get()).isEqualTo(0);
    }
  }

  @Test
  public void ordinaryParentKeepsItsSemanticEdge() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 1);
      SkyKey child = GraphTester.skyKey("shared");
      SkyKey parent = GraphTester.skyKey("ordinary-parent");
      tester.getOrCreate(child).setConstantValue(new StringValue("shared"));
      tester.getOrCreate(parent).addDependency(child).setComputedValue(GraphTester.COPY);
      assertThat(evaluate(parent, evaluator(EvaluationProgressReceiver.NULL)).hasError()).isFalse();
      controller(key, List.of(child), unused -> {});
      assertThat(evaluate(key, evaluator(EvaluationProgressReceiver.NULL)).hasError()).isFalse();
      assertThat(entry(parent).getDirectDeps()).containsExactly(child);
      assertThat(entry(child).getReverseDepsForDoneEntry()).containsExactly(parent);
      assertThat(entry(child).markDirty(NodeEntry.DirtyType.CHANGE).getReverseDepsUnsafe())
          .containsExactly(parent);
    }
  }

  @Test
  public void mixedControllerRetainsSemanticDependencyAcrossCompletionRetirement(
      @TestParameter boolean cachedSemantic) throws Exception {
    try (FileLedger ledger = ledger()) {
      SkyKey semantic = GraphTester.skyKey("semantic-configuration");
      tester.getOrCreate(semantic).setConstantValue(new StringValue("configuration"));
      if (cachedSemantic) {
        assertThat(evaluate(semantic, evaluator(EvaluationProgressReceiver.NULL)).hasError())
            .isFalse();
      }
      MixedController key = new MixedController(ledger.id, ledger, 2, semantic);
      AtomicInteger computes = new AtomicInteger();
      List<SkyKey> children = children(64, computes);
      AtomicInteger maximumEdges = new AtomicInteger();
      controller(
          key,
          children,
          env -> {
            maximumEdges.accumulateAndGet(env.getTemporaryDirectDeps().numElements(), Math::max);
            SkyValue value = env.getValuesAndExceptions(List.of(semantic)).get(semantic);
            if (value != null) {
              assertThat(value).isEqualTo(new StringValue("configuration"));
              assertThat(env.getLookupHandleForPreviouslyRequestedDeps().get(semantic))
                  .isSameInstanceAs(value);
              assertThat(
                      env.getLookupHandleForPreviouslyRequestedDeps()
                          .queryDep(
                              semantic,
                              (unused, result) -> assertThat(result).isSameInstanceAs(value)))
                  .isTrue();
            }
          });
      ParallelEvaluator evaluator = evaluator(EvaluationProgressReceiver.NULL);

      assertThat(evaluate(key, evaluator).hasError()).isFalse();

      assertThat(computes.get()).isEqualTo(64);
      assertThat(ledger.records.get()).isEqualTo(64);
      assertThat(ledger.contains(semantic).get()).isFalse();
      assertThat(maximumEdges.get()).isAtMost(3);
      assertThat(entry(key).getDirectDeps()).containsExactly(semantic);
      assertThat(entry(semantic).getReverseDepsForDoneEntry()).containsExactly(key);
      for (SkyKey child : children) {
        assertThat(entry(child).getReverseDepsForDoneEntry()).doesNotContain(key);
      }
    }
  }

  @Test
  public void mixedControllerHydratesAndPinsOrdinaryDependency() throws Exception {
    try (FileLedger ledger = ledger()) {
      SkyKey semantic = GraphTester.skyKey("cold-semantic-package");
      SkyKey completion = GraphTester.skyKey("completion-unblocks-hydration");
      MixedController key = new MixedController(ledger.id, ledger, 1, semantic);
      SettableFuture<Void> hydrated = SettableFuture.create();
      AtomicInteger acquires = new AtomicInteger();
      AtomicInteger closes = new AtomicInteger();
      StringValue payload = new StringValue("restored package");
      SkyValueReference reference =
          new SkyValueReference() {
            @Override
            public Lease acquireResident() {
              if (!hydrated.isDone()) {
                return null;
              }
              acquires.incrementAndGet();
              return new Lease() {
                private boolean closed;

                @Override
                public SkyValue value() {
                  return payload;
                }

                @Override
                public void close() {
                  if (!closed) {
                    closed = true;
                    closes.incrementAndGet();
                  }
                }
              };
            }

            @Override
            public ListenableFuture<Void> requestResident() {
              return Futures.nonCancellationPropagating(hydrated);
            }

            @Override
            public void graphPublished(SkyKey publishedKey, Version publishedVersion) {}
          };
      install(semantic, reference);
      tester.getOrCreate(completion).setConstantValue(new StringValue("action done"));
      ledger.onRecord = unused -> hydrated.set(null);
      controller(
          key,
          List.of(completion),
          env -> {
            SkyValue value = env.getValue(semantic);
            if (value != null) {
              assertThat(value).isSameInstanceAs(payload);
              assertThat(env.getDependencyValueReference(semantic, value))
                  .isSameInstanceAs(reference);
            }
          });

      assertThat(evaluate(key, evaluator(EvaluationProgressReceiver.NULL)).hasError()).isFalse();

      assertThat(acquires.get()).isEqualTo(1);
      assertThat(closes.get()).isEqualTo(1);
      assertThat(ledger.records.get()).isEqualTo(1);
      assertThat(entry(key).getDirectDeps()).containsExactly(semantic);
    }
  }

  @Test
  public void semanticDependencyCannotBeRetiredOrAcknowledged() throws Exception {
    try (FileLedger ledger = ledger()) {
      SkyKey semantic = GraphTester.skyKey("retained-semantic");
      MixedController key = new MixedController(ledger.id, ledger, 1, semantic);
      tester.getOrCreate(semantic).setConstantValue(new StringValue("metadata"));
      tester
          .getOrCreate(key)
          .setBuilder(
              (unused, env) -> {
                if (env.getValue(semantic) == null) {
                  return null;
                }
                assertThrows(
                    IllegalStateException.class, () -> env.requestInvocationCompletion(semantic));
                assertThrows(
                    IllegalStateException.class,
                    () -> entry(key).retireInvocationDependencies(java.util.Set.of(semantic)));
                return new StringValue("complete");
              });

      assertThat(evaluate(key, evaluator(EvaluationProgressReceiver.NULL)).hasError()).isFalse();
      assertThat(entry(key).getDirectDeps()).containsExactly(semantic);
      assertThat(ledger.records.get()).isEqualTo(0);
    }
  }

  @Test
  public void ordinaryDependencyFailurePreservesRootCauseInMixedController() throws Exception {
    try (FileLedger ledger = ledger()) {
      SkyKey semantic = GraphTester.skyKey("failed-semantic");
      MixedController key = new MixedController(ledger.id, ledger, 1, semantic);
      tester
          .getOrCreate(semantic)
          .setBuilder(
              (unused, env) -> {
                throw new TestFailure("package failure");
              });
      controller(key, children(1, new AtomicInteger()), env -> env.getValue(semantic));

      EvaluationResult<SkyValue> result = evaluate(key, evaluator(EvaluationProgressReceiver.NULL));

      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException()).hasMessageThat().contains("package failure");
      assertThat(ledger.contains(semantic).get()).isFalse();
    }
  }

  @Test
  public void mixedControllerMayRetryAfterReturningBeforeOrdinarySignal() throws Exception {
    try (FileLedger ledger = ledger()) {
      SkyKey semantic = GraphTester.skyKey("delayed-semantic-signal");
      SkyKey completion = GraphTester.skyKey("completion-with-earlier-signal");
      MixedController key = new MixedController(ledger.id, ledger, 1, semantic);
      CountDownLatch published = new CountDownLatch(1);
      CountDownLatch releaseSignal = new CountDownLatch(1);
      CountDownLatch returnedWithoutSignal = new CountDownLatch(1);
      CountDownLatch pendingSignalObserved = new CountDownLatch(1);
      AtomicInteger successfulReturns = new AtomicInteger();
      tester.getOrCreate(semantic).setConstantValue(new StringValue("semantic value"));
      tester.getOrCreate(completion).setConstantValue(new StringValue("completed action"));
      tester
          .getOrCreate(key)
          .setBuilder(
              (unused, env) -> {
                PartialReevaluationMailbox.from(
                        env.getState(ClassToInstanceMapSkyKeyComputeState::new))
                    .getMail();
                SkyValue value = env.getValue(semantic);
                if (env.requestInvocationCompletion(completion) && value != null) {
                  successfulReturns.incrementAndGet();
                  if (releaseSignal.getCount() != 0) {
                    returnedWithoutSignal.countDown();
                  }
                  return new StringValue("complete");
                }
                return null;
              });
      EvaluationProgressReceiver receiver =
          new EvaluationProgressReceiver() {
            @Override
            public void evaluated(
                SkyKey child,
                EvaluationState state,
                SkyValue value,
                ErrorInfo error,
                GroupedDeps deps) {
              if (child.equals(semantic)) {
                published.countDown();
                assertThat(
                        Uninterruptibles.awaitUninterruptibly(releaseSignal, 10, TimeUnit.SECONDS))
                    .isTrue();
              }
            }
          };
      NotifyingHelper helper =
          new NotifyingHelper((unusedKey, unusedType, unusedOrder, unusedContext) -> {}) {
            @Override
            NotifyingNodeEntry wrapEntry(SkyKey nodeKey, NodeEntry delegate) {
              if (delegate == null || !nodeKey.equals(key)) {
                return super.wrapEntry(nodeKey, delegate);
              }
              return new NotifyingNodeEntry(nodeKey, delegate) {
                @Override
                public boolean hasUnsignaledDeps() {
                  boolean pending = super.hasUnsignaledDeps();
                  // The function-return latch alone permits the signal to win before the
                  // evaluator checks readiness. Observe its actual pending result instead.
                  if (pending && successfulReturns.get() > 0) {
                    pendingSignalObserved.countDown();
                  }
                  return pending;
                }
              };
            }
          };
      ParallelEvaluator evaluator =
          evaluator(receiver, new NotifyingHelper.NotifyingProcessableGraph(graph, helper));
      AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
      TestThread thread = new TestThread(() -> result.set(evaluator.eval(List.of(key))));
      thread.start();
      try {
        assertThat(published.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(returnedWithoutSignal.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(pendingSignalObserved.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(entry(key).isDone()).isFalse();
        releaseSignal.countDown();
        thread.joinAndAssertState(20_000);
        assertThat(result.get().hasError()).isFalse();
        assertThat(successfulReturns.get()).isAtLeast(2);
        assertThat(ledger.records.get()).isEqualTo(1);
        assertThat(entry(key).getDirectDeps()).containsExactly(semantic);
      } finally {
        releaseSignal.countDown();
        thread.interrupt();
        thread.join(10_000);
      }
    }
  }

  @Test
  public void completedControllerAndLedgerCannotBeReused() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 1);
      controller(key, children(1, new AtomicInteger()), unused -> {});
      assertThat(evaluate(key, evaluator(EvaluationProgressReceiver.NULL)).hasError()).isFalse();
      assertThrows(
          IllegalStateException.class,
          () -> evaluator(EvaluationProgressReceiver.NULL).eval(List.of(key)));
      graph.remove(key);
      assertThrows(
          IllegalStateException.class,
          () -> evaluator(EvaluationProgressReceiver.NULL).eval(List.of(key)));
    }
  }

  @Test
  public void cancelledLedgerCannotResurrectOldInvocation() throws Exception {
    try (FileLedger backing = ledger()) {
      SettableFuture<Boolean> blocked = SettableFuture.create();
      CountDownLatch requested = new CountDownLatch(1);
      InvocationDependencyLedger ledger =
          new InvocationDependencyLedger() {
            @Override
            public void claim(UUID id) {
              backing.claim(id);
            }

            @Override
            public ListenableFuture<Boolean> contains(SkyKey child) {
              requested.countDown();
              return Futures.nonCancellationPropagating(blocked);
            }

            @Override
            public ListenableFuture<Void> record(SkyKey child) {
              return backing.record(child);
            }
          };
      Controller key = new Controller(backing.id, ledger, 1);
      controller(key, children(1, new AtomicInteger()), unused -> {});
      AtomicInteger enqueues = new AtomicInteger();
      ParallelEvaluator evaluator =
          evaluator(
              new EvaluationProgressReceiver() {
                @Override
                public void enqueueing(SkyKey queued) {
                  if (queued.equals(key)) {
                    enqueues.incrementAndGet();
                  }
                }
              });
      TestThread thread =
          new TestThread(
              () -> assertThrows(InterruptedException.class, () -> evaluator.eval(List.of(key))));
      thread.start();
      assertThat(requested.await(10, TimeUnit.SECONDS)).isTrue();
      thread.interrupt();
      thread.joinAndAssertState(10_000);
      assertThat(evaluator.evaluatorContext.invocationController(key).pendingCountForTesting())
          .isEqualTo(0);
      int stoppedEnqueues = enqueues.get();
      SkyKey ordinary = GraphTester.skyKey("after-cancellation");
      tester.getOrCreate(ordinary).setConstantValue(new StringValue("next evaluation"));
      assertThat(evaluate(ordinary, evaluator(EvaluationProgressReceiver.NULL)).hasError())
          .isFalse();
      blocked.set(false);
      assertThat(enqueues.get()).isEqualTo(stoppedEnqueues);
      assertThat(backing.records.get()).isEqualTo(0);
    }
  }

  @Test
  public void prematureRootReturnIsCheckedFailure() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 1);
      SkyKey child = children(1, new AtomicInteger()).getFirst();
      tester
          .getOrCreate(key)
          .setBuilder(
              (unused, env) -> {
                env.requestInvocationCompletion(child);
                return new StringValue("incorrectly complete");
              });
      EvaluationResult<SkyValue> result = evaluate(key, evaluator(EvaluationProgressReceiver.NULL));
      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException()).hasMessageThat().contains("before consuming");
    }
  }

  @Test
  public void ordinaryValueReadCannotUseControllerRetirement(
      @TestParameter({
            "GET_VALUE",
            "PREVIOUS_LOOKUP",
            "REFERENCE",
            "BATCH",
            "QUERY",
            "REGISTER",
            "DEPENDENCY_REFERENCE"
          })
          String path,
      @TestParameter boolean mixed)
      throws Exception {
    try (FileLedger ledger = ledger()) {
      // Reach the invocation guard even for manual registration, which hermetic functions forbid.
      InvocationControllerKey key =
          new NonHermeticController(
              ledger.id, ledger, mixed ? GraphTester.skyKey("ordinary-semantic") : null);
      SkyKey child = children(1, new AtomicInteger()).getFirst();
      tester
          .getOrCreate(key)
          .setBuilder(
              (unused, env) -> {
                if (path.equals("GET_VALUE")) {
                  return env.getValue(child);
                }
                if (path.equals("REFERENCE")) {
                  return env.getValueFromReference(coldReference());
                }
                if (path.equals("BATCH")) {
                  return env.getValuesAndExceptions(List.of(child)).get(child);
                }
                if (path.equals("QUERY")) {
                  env.getLookupHandleForPreviouslyRequestedDeps()
                      .queryDep(child, (ignored, value) -> {});
                  return null;
                }
                if (path.equals("REGISTER")) {
                  env.registerDependencies(List.of(child));
                  return null;
                }
                if (path.equals("DEPENDENCY_REFERENCE")) {
                  env.getDependencyValueReference(child, new StringValue("unowned"));
                  return null;
                }
                env.requestInvocationCompletion(child);
                if (!env.getTemporaryDirectDeps().isEmpty()) {
                  return env.getLookupHandleForPreviouslyRequestedDeps().get(child);
                }
                return null;
              });
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () -> evaluator(EvaluationProgressReceiver.NULL).eval(List.of(key)));
      assertThat(failure).hasCauseThat().hasMessageThat().contains("not semantic values");
      assertThat(ledger.records.get()).isEqualTo(0);
    }
  }

  @Test
  public void valueWithErrorNeverGetsSuccessfulReceipt() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 1);
      SkyKey child = GraphTester.skyKey("value-with-error");
      ErrorInfo error =
          ErrorInfo.fromException(
              new SkyFunctionException.ReifiedSkyFunctionException(
                  new TestFailure("error with value")),
              false);
      install(
          child,
          ValueWithMetadata.normal(
              new StringValue("partial"), error, NestedSetBuilder.emptySet(Order.STABLE_ORDER)));
      controller(key, List.of(child), unused -> {});
      EvaluationResult<SkyValue> result = evaluate(key, evaluator(EvaluationProgressReceiver.NULL));
      assertThat(result.hasError()).isTrue();
      assertThat(result.getError(key).getException()).hasMessageThat().contains("error with value");
      assertThat(ledger.records.get()).isEqualTo(0);
    }
  }

  @Test
  public void completionDoesNotHydrateColdSuccessfulPayload() throws Exception {
    try (FileLedger ledger = ledger()) {
      Controller key = new Controller(ledger.id, ledger, 1);
      SkyKey child = GraphTester.skyKey("cold-completion");
      SkyValueReference reference = coldReference();
      install(child, reference);
      controller(key, List.of(child), unused -> {});
      assertThat(evaluate(key, evaluator(EvaluationProgressReceiver.NULL)).hasError()).isFalse();
      assertThat(ledger.records.get()).isEqualTo(1);
      assertThat(ValueWithMetadata.justValue(entry(child).getValueMaybeWithMetadataNonBlocking()))
          .isSameInstanceAs(reference);
    }
  }

  private void install(SkyKey key, SkyValue value) throws InterruptedException {
    NodeEntry entry =
        graph.createIfAbsentBatch(null, QueryableGraph.Reason.OTHER, List.of(key)).get(key);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(value, IntVersion.of(version++), null);
  }

  private static SkyValueReference coldReference() {
    return new SkyValueReference() {
      @Override
      public Lease acquireResident() {
        throw new AssertionError("Payload acquisition");
      }

      @Override
      public ListenableFuture<Void> requestResident() {
        throw new AssertionError("Payload I/O");
      }

      @Override
      public void graphPublished(SkyKey publishedKey, Version publishedVersion) {}
    };
  }

  private List<SkyKey> children(int size, AtomicInteger computes) {
    ArrayList<SkyKey> keys = new ArrayList<>();
    for (int i = 0; i < size; i++) {
      SkyKey key = GraphTester.skyKey("child-" + i);
      keys.add(key);
      tester
          .getOrCreate(key)
          .setBuilder(
              (unused, env) -> {
                computes.incrementAndGet();
                return new StringValue("child");
              });
    }
    return keys;
  }

  private interface ControllerObserver {
    void accept(Environment env) throws InterruptedException;
  }

  private void controller(
      InvocationControllerKey key, List<SkyKey> children, ControllerObserver observer) {
    tester
        .getOrCreate(key)
        .setBuilder(
            (unused, env) -> {
              observer.accept(env);
              ClassToInstanceMapSkyKeyComputeState states =
                  env.getState(ClassToInstanceMapSkyKeyComputeState::new);
              PartialReevaluationMailbox.from(states).getMail();
              Cursor cursor = states.getInstance(Cursor.class, Cursor::new);
              for (Iterator<SkyKey> iterator = cursor.pending.iterator(); iterator.hasNext(); ) {
                if (env.requestInvocationCompletion(iterator.next())) {
                  iterator.remove();
                  cursor.completed++;
                }
              }
              while (cursor.pending.size() < key.maxPendingCompletions()
                  && cursor.next < children.size()) {
                SkyKey child = children.get(cursor.next++);
                if (env.requestInvocationCompletion(child)) {
                  cursor.completed++;
                } else {
                  cursor.pending.add(child);
                }
              }
              return cursor.completed == children.size() && !env.valuesMissing()
                  ? new StringValue("complete")
                  : null;
            });
  }

  private static final class Cursor implements Environment.SkyKeyComputeState {
    int next;
    int completed;
    final LinkedHashSet<SkyKey> pending = new LinkedHashSet<>();
  }

  private record Controller(
      UUID invocationId, InvocationDependencyLedger completionLedger, int maxPendingCompletions)
      implements InvocationControllerKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }
  }

  private record MixedController(
      UUID invocationId,
      InvocationDependencyLedger completionLedger,
      int maxPendingCompletions,
      SkyKey semanticDependency)
      implements InvocationControllerKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }

    @Override
    public boolean isCompletionOnlyDependency(SkyKey child) {
      return !semanticDependency.equals(child);
    }
  }

  private record NonHermeticController(
      UUID invocationId,
      InvocationDependencyLedger completionLedger,
      @Nullable SkyKey semanticDependency)
      implements InvocationControllerKey {
    @Override
    public SkyFunctionName functionName() {
      return GraphTester.nonHermeticKey("invocation-read-denial").functionName();
    }

    @Override
    public int maxPendingCompletions() {
      return 1;
    }

    @Override
    public boolean isCompletionOnlyDependency(SkyKey child) {
      return semanticDependency == null || !semanticDependency.equals(child);
    }
  }

  private NodeEntry entry(SkyKey key) throws InterruptedException {
    return graph.get(null, QueryableGraph.Reason.OTHER, key);
  }

  private ParallelEvaluator evaluator(EvaluationProgressReceiver receiver) {
    return evaluator(receiver, graph);
  }

  private ParallelEvaluator evaluator(EvaluationProgressReceiver receiver, ProcessableGraph graph) {
    return evaluator(receiver, graph, IntVersion.of(version++));
  }

  private ParallelEvaluator evaluator(
      EvaluationProgressReceiver receiver, ProcessableGraph graph, Version graphVersion) {
    return new ParallelEvaluator(
        graph,
        graphVersion,
        Version.minimal(),
        tester.getSkyFunctionMap(),
        events,
        new EmittedEventState(),
        EventFilter.FULL_STORAGE,
        ErrorInfoManager.UseChildErrorInfoIfNecessary.INSTANCE,
        new DirtyAndInflightTrackingProgressReceiver(receiver),
        GraphInconsistencyReceiver.THROWING,
        AbstractQueueVisitor.create(
            "invocation-test", 2, ParallelEvaluatorErrorClassifier.instance()),
        new SimpleCycleDetector(true),
        UnnecessaryTemporaryStateDropperReceiver.NULL,
        unused -> false);
  }

  private EvaluationResult<SkyValue> evaluate(SkyKey key, ParallelEvaluator evaluator)
      throws Exception {
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread thread = new TestThread(() -> result.set(evaluator.eval(ImmutableList.of(key))));
    thread.start();
    try {
      thread.joinAndAssertState(30_000);
    } finally {
      if (thread.isAlive()) {
        thread.interrupt();
        thread.join(10_000);
      }
    }
    return result.get();
  }

  private FileLedger ledger() throws IOException {
    return new FileLedger(temporary.newFile().toPath());
  }

  /** Exact, asynchronous append ledger with fsync; deliberately no resident completed-key index. */
  private static final class FileLedger implements InvocationDependencyLedger, AutoCloseable {
    final UUID id = UUID.randomUUID();
    final AtomicInteger records = new AtomicInteger();
    final Path path;
    final AtomicBoolean claimed = new AtomicBoolean();
    final ListeningExecutorService io =
        MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
    @Nullable volatile SkyKey failRecord;
    volatile Consumer<SkyKey> onRecord = unused -> {};

    FileLedger(Path path) {
      this.path = path;
    }

    @Override
    public void claim(UUID invocationId) {
      if (!id.equals(invocationId) || !claimed.compareAndSet(false, true)) {
        throw new IllegalStateException("Invocation ledger session cannot be reused");
      }
    }

    private byte[] encode(SkyKey key) {
      if (!(key instanceof GraphTester.Key)) {
        throw new IllegalArgumentException("Test ledger supports only exact GraphTester keys");
      }
      return (id + "\n" + key.functionName() + "\n" + key.argument())
          .getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public ListenableFuture<Boolean> contains(SkyKey key) {
      byte[] expected = encode(key);
      return io.submit(() -> containsBytes(expected));
    }

    private boolean containsBytes(byte[] expected) throws IOException {
      try (DataInputStream input = new DataInputStream(Files.newInputStream(path))) {
        while (input.available() != 0) {
          int size = input.readInt();
          if (size <= 0 || size > 4096) {
            throw new IOException("Invalid exact receipt size");
          }
          byte[] stored = input.readNBytes(size);
          if (stored.length != size) {
            throw new EOFException("Incomplete receipt");
          }
          if (Arrays.equals(expected, stored)) {
            return true;
          }
        }
        return false;
      }
    }

    @Override
    public ListenableFuture<Void> record(SkyKey key) {
      byte[] bytes = encode(key);
      return io.submit(
          () -> {
            if (key.equals(failRecord)) {
              throw new IOException("Injected receipt write failure");
            }
            if (!containsBytes(bytes)) {
              ByteBuffer buffer =
                  ByteBuffer.allocate(Integer.BYTES + bytes.length).putInt(bytes.length).put(bytes);
              buffer.flip();
              try (FileChannel channel =
                  FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                while (buffer.hasRemaining()) {
                  channel.write(buffer);
                }
                channel.force(true);
              }
              records.incrementAndGet();
              onRecord.accept(key);
            }
            return null;
          });
    }

    @Override
    public void close() throws InterruptedException {
      io.shutdownNow();
      assertThat(io.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static final class TestFailure extends SkyFunctionException {
    TestFailure(String message) {
      super(new IOException(message), Transience.PERSISTENT);
    }
  }
}
