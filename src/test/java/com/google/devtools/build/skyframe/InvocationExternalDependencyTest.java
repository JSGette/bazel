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
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor.ExceptionHandlingMode;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.SkyFunction.Environment.ClassToInstanceMapSkyKeyComputeState;
import com.google.devtools.build.skyframe.SkyFunction.Environment.SkyKeyComputeState;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native scheduling regressions for ordinary hydration inside an invocation controller. */
@RunWith(JUnit4.class)
public final class InvocationExternalDependencyTest {
  @Test
  public void ordinaryHydrationAdmitsNewWorkWhileCompletionChildRemainsBlocked() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.startAndAwaitBlocked();

      fixture.reference.resident.set(true);
      fixture.reference.ready.set(null);

      assertThat(fixture.nextStarted.await(10, SECONDS)).isTrue();
      assertThat(fixture.blockedReady.isDone()).isFalse();
      assertThat(fixture.reference.acquires.get()).isEqualTo(1);
      assertThat(fixture.reference.closes.get()).isEqualTo(0);
      fixture.blockedReady.set(null);
      fixture.evaluation.joinAndAssertState(20_000);

      assertThat(fixture.result.get().hasError()).isFalse();
      assertThat(fixture.nextComputes.get()).isEqualTo(1);
      assertThat(fixture.ledger.completed).containsExactly(fixture.blocked, fixture.next);
      assertThat(fixture.entry(fixture.key).getDirectDeps()).containsExactly(fixture.semantic);
      assertThat(fixture.entry(fixture.blocked).getReverseDepsForDoneEntry())
          .doesNotContain(fixture.key);
      assertThat(fixture.entry(fixture.next).getReverseDepsForDoneEntry())
          .doesNotContain(fixture.key);
      assertThat(fixture.reference.closes.get()).isEqualTo(1);
      assertThat(fixture.evaluator.evaluatorContext.existingValueLeases(fixture.key)).isNull();
    }
  }

  @Test
  public void ordinaryHydrationFailureAbortsWithoutWaitingForCompletionChild() throws Exception {
    try (Fixture fixture = new Fixture()) {
      fixture.startAndAwaitBlocked();
      IOException failure = new IOException("missing ordinary backing");

      fixture.reference.ready.setException(failure);
      fixture.evaluation.joinAndAssertState(20_000);

      assertThat(fixture.blockedReady.isDone()).isFalse();
      assertThat(fixture.result.get().hasError()).isTrue();
      Exception reported = fixture.result.get().getError(fixture.key).getException();
      assertThat(reported).isInstanceOf(SkyValueReference.ReadFailureException.class);
      assertThat(reported).hasCauseThat().hasCauseThat().isSameInstanceAs(failure);
      assertThat(fixture.ledger.completed).isEmpty();
      assertThat(fixture.nextComputes.get()).isEqualTo(0);
      assertThat(fixture.reference.acquires.get()).isEqualTo(0);
      assertThat(fixture.reference.closes.get()).isEqualTo(0);
      assertThat(fixture.entry(fixture.key).isDone()).isFalse();
      assertThat(
              fixture
                  .evaluator
                  .evaluatorContext
                  .invocationController(fixture.key)
                  .pendingCountForTesting())
          .isEqualTo(0);
      assertThat(fixture.evaluator.evaluatorContext.existingValueLeases(fixture.key)).isNull();
      assertThat(fixture.evaluator.stateCache.getIfPresent(fixture.key)).isNull();
    }
  }

  private static final class Fixture implements AutoCloseable {
    final InMemoryGraph graph = new InMemoryGraphImpl();
    final GraphTester tester = new GraphTester();
    final TestLedger ledger = new TestLedger();
    final SkyKey semantic = GraphTester.skyKey("ordinary-cold-package");
    final SkyKey blocked = GraphTester.skyKey("blocked-completion");
    final SkyKey next = GraphTester.skyKey("newly-discovered-completion");
    final Controller key = new Controller(ledger.id, ledger, semantic);
    final ColdReference reference = new ColdReference();
    final SettableFuture<Void> blockedReady = SettableFuture.create();
    final CountDownLatch blockedStarted = new CountDownLatch(1);
    final CountDownLatch nextStarted = new CountDownLatch(1);
    final AtomicInteger nextComputes = new AtomicInteger();
    // A FIFO single worker lets a barrier prove all initial lookup/native wakeups have drained.
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    final ParallelEvaluator evaluator;
    final AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    final TestThread evaluation;

    Fixture() throws InterruptedException {
      NodeEntry semanticEntry =
          graph
              .createIfAbsentBatch(null, QueryableGraph.Reason.OTHER, List.of(semantic))
              .get(semantic);
      semanticEntry.addReverseDepAndCheckIfDone(null);
      semanticEntry.markRebuilding();
      semanticEntry.setValue(reference, IntVersion.of(0), null);
      tester
          .getOrCreate(blocked)
          .setBuilder(
              (unused, env) -> {
                blockedStarted.countDown();
                if (!blockedReady.isDone()) {
                  env.dependOnFuture(Futures.nonCancellationPropagating(blockedReady));
                  return null;
                }
                return new StringValue("blocked action finished");
              });
      tester
          .getOrCreate(next)
          .setBuilder(
              (unused, env) -> {
                assertThat(blockedReady.isDone()).isFalse();
                nextComputes.incrementAndGet();
                nextStarted.countDown();
                return new StringValue("new action finished");
              });
      tester
          .getOrCreate(key)
          .setBuilder(
              (unused, env) -> {
                ClassToInstanceMapSkyKeyComputeState states =
                    env.getState(ClassToInstanceMapSkyKeyComputeState::new);
                PartialReevaluationMailbox.from(states).getMail();
                Progress progress = states.getInstance(Progress.class, Progress::new);
                if (!progress.blockedComplete) {
                  progress.blockedComplete = env.requestInvocationCompletion(blocked);
                }
                SkyValue value = env.getValue(semantic);
                if (value != null) {
                  assertThat(value).isSameInstanceAs(reference.payload);
                  assertThat(env.getDependencyValueReference(semantic, value))
                      .isSameInstanceAs(reference);
                  if (!progress.nextComplete) {
                    progress.nextComplete = env.requestInvocationCompletion(next);
                  }
                }
                return progress.blockedComplete && progress.nextComplete && !env.valuesMissing()
                    ? new StringValue("complete")
                    : null;
              });
      evaluator =
          new ParallelEvaluator(
              graph,
              IntVersion.of(1),
              Version.minimal(),
              tester.getSkyFunctionMap(),
              new StoredEventHandler(),
              new EmittedEventState(),
              EventFilter.FULL_STORAGE,
              ErrorInfoManager.UseChildErrorInfoIfNecessary.INSTANCE,
              new DirtyAndInflightTrackingProgressReceiver(EvaluationProgressReceiver.NULL),
              GraphInconsistencyReceiver.THROWING,
              AbstractQueueVisitor.createWithExecutorService(
                  worker,
                  ExceptionHandlingMode.FAIL_FAST,
                  ParallelEvaluatorErrorClassifier.instance()),
              new SimpleCycleDetector(true),
              UnnecessaryTemporaryStateDropperReceiver.NULL,
              unused -> false);
      evaluation = new TestThread(() -> result.set(evaluator.eval(List.of(key))));
    }

    void startAndAwaitBlocked() throws Exception {
      evaluation.start();
      assertThat(reference.requested.await(10, SECONDS)).isTrue();
      assertThat(blockedStarted.await(10, SECONDS)).isTrue();
      worker.submit(() -> {}).get(10, SECONDS);
      assertThat(entry(key).getTemporaryDirectDeps().toSet()).containsAtLeast(semantic, blocked);
      assertThat(entry(key).hasUnsignaledDeps()).isTrue();
      assertThat(reference.resident.get()).isFalse();
      assertThat(nextComputes.get()).isEqualTo(0);
    }

    NodeEntry entry(SkyKey skyKey) throws InterruptedException {
      return graph.get(null, QueryableGraph.Reason.OTHER, skyKey);
    }

    @Override
    public void close() throws InterruptedException {
      reference.ready.cancel(true);
      blockedReady.set(null);
      evaluation.interrupt();
      evaluation.join(10_000);
      worker.shutdownNow();
      assertThat(worker.awaitTermination(10, SECONDS)).isTrue();
      assertThat(evaluation.isAlive()).isFalse();
    }
  }

  private static final class Progress implements SkyKeyComputeState {
    boolean blockedComplete;
    boolean nextComplete;
  }

  private record Controller(
      UUID invocationId, InvocationDependencyLedger completionLedger, SkyKey semantic)
      implements InvocationControllerKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }

    @Override
    public int maxPendingCompletions() {
      return 2;
    }

    @Override
    public boolean isCompletionOnlyDependency(SkyKey child) {
      return !semantic.equals(child);
    }
  }

  private static final class ColdReference implements SkyValueReference {
    final StringValue payload = new StringValue("restored ordinary package");
    final SettableFuture<Void> ready = SettableFuture.create();
    final CountDownLatch requested = new CountDownLatch(1);
    final AtomicBoolean resident = new AtomicBoolean();
    final AtomicInteger acquires = new AtomicInteger();
    final AtomicInteger closes = new AtomicInteger();

    @Override
    public Lease acquireResident() {
      if (!resident.get()) {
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
      requested.countDown();
      return Futures.nonCancellationPropagating(ready);
    }

    @Override
    public SkyValue readBlocking() {
      throw new AssertionError("Ordinary hydration must suspend the evaluator");
    }

    @Override
    public void graphPublished(SkyKey publishedKey, Version publishedVersion) {}
  }

  /** Immediate receipt test double: these tests qualify scheduling, not durable storage. */
  private static final class TestLedger implements InvocationDependencyLedger {
    final UUID id = UUID.randomUUID();
    final Set<SkyKey> completed = ConcurrentHashMap.newKeySet();
    final AtomicBoolean claimed = new AtomicBoolean();

    @Override
    public void claim(UUID invocationId) {
      if (!id.equals(invocationId) || !claimed.compareAndSet(false, true)) {
        throw new IllegalStateException("Invocation ledger session cannot be reused");
      }
    }

    @Override
    public ListenableFuture<Boolean> contains(SkyKey child) {
      return Futures.immediateFuture(completed.contains(child));
    }

    @Override
    public ListenableFuture<Void> record(SkyKey child) {
      completed.add(child);
      return Futures.immediateVoidFuture();
    }
  }
}
