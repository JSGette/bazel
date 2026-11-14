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
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Tests native evaluator suspension and lifetime ownership independently of a storage codec. */
@RunWith(TestParameterInjector.class)
public final class SkyValueReferenceTest {
  private enum ReadPath {
    GET_VALUE,
    GET_OR_THROW,
    QUERY_DEP
  }

  @TestParameter private ReadPath readPath;
  @TestParameter private boolean skipBatchPrefetch;

  private final InMemoryGraph graph = new InMemoryGraphImpl();
  private final GraphTester tester = new GraphTester();
  private int version;

  private SkyKey key(String name) {
    return skipBatchPrefetch ? GraphTester.skipBatchPrefetchKey(name) : GraphTester.skyKey(name);
  }

  @Test
  public void nonresidentDependencyYieldsWorkerAndPreservesDoneNodeAndVersion() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    SkyKey helper = key("helper");
    StoredReference reference = install(leaf);
    NodeEntry entry = graph.get(null, QueryableGraph.Reason.OTHER, leaf);
    Version publishedVersion = entry.getVersion();
    reference.evict();
    AtomicInteger parentCalls = new AtomicInteger();
    tester
        .getOrCreate(helper)
        .setBuilder(
            (unused, env) -> {
              // There is only one evaluator worker. This node cannot run until the parent yields.
              assertThat(reference.requests()).isGreaterThan(0);
              assertThat(entry.isDone()).isTrue();
              assertThat(entry.getVersion()).isEqualTo(publishedVersion);
              reference.restore();
              return new StringValue("helper");
            });
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              parentCalls.incrementAndGet();
              env.getValuesAndExceptions(ImmutableList.of(leaf, helper));
              SkyValue value = read(env, leaf);
              if (value == null || env.getValue(helper) == null) {
                return null;
              }
              assertThat(reference.readers()).isEqualTo(1);
              assertThat(read(env, leaf)).isSameInstanceAs(value);
              assertThat(reference.readers()).isEqualTo(1);
              return new StringValue("parent");
            });

    EvaluationResult<SkyValue> result = evalWithDeadline(parent, false);

    assertThat(result.hasError()).isFalse();
    assertThat(result.get(parent)).isEqualTo(new StringValue("parent"));
    assertThat(parentCalls.get()).isAtLeast(2);
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(graph.get(null, QueryableGraph.Reason.OTHER, leaf)).isSameInstanceAs(entry);
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getVersion()).isEqualTo(publishedVersion);
    assertThat(ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking()))
        .isSameInstanceAs(reference);
    assertThat(reference.publications()).isEqualTo(1);
  }

  @Test
  public void computeFailureReleasesResidentLease() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    StoredReference reference = install(leaf);
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              assertThat(read(env, leaf)).isNotNull();
              assertThat(reference.readers()).isEqualTo(1);
              throw new TestFailure("expected compute failure");
            });

    EvaluationResult<SkyValue> result = evalWithDeadline(parent, true);

    assertThat(result.getError(parent).getException()).isInstanceOf(IOException.class);
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void interruptedComputeReleasesResidentLease() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    StoredReference reference = install(leaf);
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              assertThat(read(env, leaf)).isNotNull();
              assertThat(reference.readers()).isEqualTo(1);
              throw new InterruptedException("expected interruption");
            });

    assertThrows(InterruptedException.class, () -> evaluator(false).eval(ImmutableList.of(parent)));

    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void errorBubblingReleasesResidentLease() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    SkyKey failing = key("failing");
    StoredReference reference = install(leaf);
    tester
        .getOrCreate(failing)
        .setBuilder(
            (unused, env) -> {
              throw new TestFailure("expected child failure");
            });
    AtomicInteger parentCalls = new AtomicInteger();
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              parentCalls.incrementAndGet();
              assertThat(read(env, leaf)).isNotNull();
              assertThat(reference.readers()).isEqualTo(1);
              try {
                return env.getValueOrThrow(failing, IOException.class);
              } catch (IOException expected) {
                throw new TestFailure("expected bubbled failure");
              }
            });

    EvaluationResult<SkyValue> result = evalWithDeadline(parent, false);

    assertThat(result.hasError()).isTrue();
    assertThat(parentCalls.get()).isAtLeast(2);
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void terminalHydrationFailureProducesCheckedEvaluationError() throws Exception {
    assertTerminalHydrationFailure(false);
  }

  @Test
  public void terminalHydrationFailureInKeepGoingProducesCheckedEvaluationError() throws Exception {
    assertTerminalHydrationFailure(true);
  }

  @Test
  public void coldRootHydratesWithoutReexecutionOrChangingVersion() throws Exception {
    SkyKey leaf = key("leaf");
    StoredReference reference = install(leaf);
    NodeEntry entry = graph.get(null, QueryableGraph.Reason.OTHER, leaf);
    Version publishedVersion = entry.getVersion();
    reference.evict();
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread reader =
        new TestThread(() -> result.set(evaluator(false).eval(ImmutableList.of(leaf))));
    reader.start();
    try {
      reference.awaitRequest();
      assertThat(entry.isDone()).isTrue();
      assertThat(entry.getVersion()).isEqualTo(publishedVersion);
    } finally {
      reference.restore();
      reader.joinAndAssertState(30_000);
    }

    assertThat(result.get().get(leaf)).isEqualTo(new StringValue("stored leaf"));
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(reference.publications()).isEqualTo(1);
    assertThat(entry.getVersion()).isEqualTo(publishedVersion);
  }

  @Test
  public void coldRootFailureProducesCheckedEvaluationError() throws Exception {
    assertColdRootFailure(false);
  }

  @Test
  public void coldRootFailureInKeepGoingProducesCheckedEvaluationError() throws Exception {
    assertColdRootFailure(true);
  }

  private void assertColdRootFailure(boolean keepGoing) throws Exception {
    SkyKey leaf = key("leaf");
    StoredReference reference = install(leaf);
    reference.evict();
    IOException failure = new IOException("cold root payload is corrupt");
    reference.fail(failure);

    EvaluationResult<SkyValue> result = evalWithDeadline(leaf, keepGoing);

    assertThat(result.get(leaf)).isNull();
    assertThat(result.getError(leaf).getException())
        .isInstanceOf(SkyValueReference.ReadFailureException.class);
    assertThat(result.getCatastrophe()).isSameInstanceAs(result.getError(leaf).getException());
    assertThat(result.getCatastrophe().getCause()).hasCauseThat().isSameInstanceAs(failure);
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(reference.publications()).isEqualTo(1);
    assertThat(graph.get(null, QueryableGraph.Reason.OTHER, leaf).isDone()).isTrue();
  }

  @Test
  public void interruptedColdRootWaitDoesNotCancelSharedHydration() throws Exception {
    SkyKey leaf = key("leaf");
    StoredReference reference = install(leaf);
    reference.evict();
    TestThread reader =
        new TestThread(
            () ->
                assertThrows(
                    InterruptedException.class,
                    () -> evaluator(false).eval(ImmutableList.of(leaf))));
    reader.start();
    try {
      reference.awaitRequest();
      reader.interrupt();
      reader.joinAndAssertState(30_000);
      assertThat(reference.hydrationCancelled()).isFalse();
      assertThat(reference.readers()).isEqualTo(0);
    } finally {
      reference.restore();
      if (reader.isAlive()) {
        reader.interrupt();
        reader.join(30_000);
      }
    }

    assertThat(evaluator(false).eval(ImmutableList.of(leaf)).get(leaf))
        .isEqualTo(new StringValue("stored leaf"));
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(reference.publications()).isEqualTo(1);
  }

  @Test
  public void keyOnlyDeletionNeverReadsColdOrUnavailablePayloads() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey other = key("other");
    StoredReference reference = new StoredReference(new StringValue("stored leaf"));
    tester.set(leaf, reference);
    tester.set(other, new StringValue("other"));
    InMemoryMemoizingEvaluator evaluator =
        new InMemoryMemoizingEvaluator(
            tester.getSkyFunctionMap(), new SequencedRecordingDifferencer());
    EvaluationContext context =
        EvaluationContext.newBuilder()
            .setParallelism(1)
            .setEventHandler(new StoredEventHandler())
            .build();
    assertThat(evaluator.evaluate(ImmutableList.of(leaf, other), context).hasError()).isFalse();
    reference.evict();
    reference.fail(new IOException("payload unavailable during cleanup"));

    // Scanning to delete another key must not read this unrelated unavailable payload.
    evaluator.delete(candidate -> candidate.equals(other));
    evaluator.evaluate(ImmutableList.of(), context);
    assertThat(evaluator.getInMemoryGraph().get(null, QueryableGraph.Reason.OTHER, other)).isNull();
    assertThat(evaluator.getInMemoryGraph().get(null, QueryableGraph.Reason.OTHER, leaf))
        .isNotNull();
    assertThat(reference.requests()).isEqualTo(0);

    // The unavailable reference itself must be deletable without reading it either.
    evaluator.delete(candidate -> candidate.equals(leaf));
    evaluator.evaluate(ImmutableList.of(), context);
    assertThat(evaluator.getInMemoryGraph().get(null, QueryableGraph.Reason.OTHER, leaf)).isNull();
    assertThat(reference.requests()).isEqualTo(0);
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void valueSensitiveDeletionStillReceivesTypedPayload() throws Exception {
    SkyKey leaf = key("leaf");
    SkyValue payload = new StringValue("stored leaf");
    StoredReference reference = new StoredReference(payload);
    tester.set(leaf, reference);
    InMemoryMemoizingEvaluator evaluator =
        new InMemoryMemoizingEvaluator(
            tester.getSkyFunctionMap(), new SequencedRecordingDifferencer());
    EvaluationContext context =
        EvaluationContext.newBuilder()
            .setParallelism(1)
            .setEventHandler(new StoredEventHandler())
            .build();
    evaluator.evaluate(ImmutableList.of(leaf), context);
    AtomicInteger visits = new AtomicInteger();

    evaluator.delete(
        (candidate, value) -> {
          if (!candidate.equals(leaf)) {
            return false;
          }
          assertThat(value).isSameInstanceAs(payload);
          visits.incrementAndGet();
          return true;
        });
    evaluator.evaluate(ImmutableList.of(), context);

    assertThat(visits.get()).isEqualTo(1);
    assertThat(evaluator.getInMemoryGraph().get(null, QueryableGraph.Reason.OTHER, leaf)).isNull();
    assertThat(reference.readers()).isEqualTo(0);
  }

  private void assertTerminalHydrationFailure(boolean keepGoing) throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    SkyKey helper = key("helper");
    StoredReference reference = install(leaf);
    reference.evict();
    IOException storageFailure = new IOException("stored payload is corrupt");
    tester
        .getOrCreate(helper)
        .setBuilder(
            (unused, env) -> {
              assertThat(reference.requests()).isGreaterThan(0);
              reference.fail(storageFailure);
              return new StringValue("helper");
            });
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              env.getValuesAndExceptions(ImmutableList.of(leaf, helper));
              SkyValue value = read(env, leaf);
              return value == null ? null : new StringValue("unexpected success");
            });

    EvaluationResult<SkyValue> result = evalWithDeadline(parent, keepGoing);

    assertThat(result.hasError()).isTrue();
    assertThat(result.get(parent)).isNull();
    assertThat(result.getCatastrophe()).isInstanceOf(IOException.class);
    assertThat(result.getCatastrophe())
        .hasCauseThat()
        .isInstanceOf(SkyValueReference.UnavailableException.class);
    assertThat(result.getCatastrophe().getCause()).hasCauseThat().isSameInstanceAs(storageFailure);
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(graph.get(null, QueryableGraph.Reason.OTHER, leaf).isDone()).isTrue();
  }

  private StoredReference install(SkyKey leaf) throws Exception {
    StoredReference reference = new StoredReference(new StringValue("stored leaf"));
    tester.set(leaf, reference);
    assertThat(evaluator(false).eval(ImmutableList.of(leaf)).hasError()).isFalse();
    assertThat(reference.publications()).isEqualTo(1);
    assertThat(reference.readers()).isEqualTo(0);
    return reference;
  }

  @Nullable
  private SkyValue read(Environment env, SkyKey leaf)
      throws SkyFunctionException, InterruptedException {
    switch (readPath) {
      case GET_VALUE:
        return env.getValue(leaf);
      case GET_OR_THROW:
        try {
          return env.getValuesAndExceptions(ImmutableList.of(leaf))
              .getOrThrow(leaf, IOException.class);
        } catch (IOException e) {
          throw new TestFailure(e.getMessage());
        }
      case QUERY_DEP:
        AtomicReference<SkyValue> value = new AtomicReference<>();
        boolean available =
            env.getValuesAndExceptions(ImmutableList.of(leaf))
                .queryDep(leaf, (unused, result) -> value.set(result));
        assertThat(available).isEqualTo(value.get() != null);
        return value.get();
    }
    throw new AssertionError(readPath);
  }

  private ParallelEvaluator evaluator(boolean keepGoing) {
    return new ParallelEvaluator(
        graph,
        IntVersion.of(version++),
        Version.minimal(),
        tester.getSkyFunctionMap(),
        new StoredEventHandler(),
        new EmittedEventState(),
        EventFilter.FULL_STORAGE,
        ErrorInfoManager.UseChildErrorInfoIfNecessary.INSTANCE,
        new DirtyAndInflightTrackingProgressReceiver(EvaluationProgressReceiver.NULL),
        GraphInconsistencyReceiver.THROWING,
        AbstractQueueVisitor.create(
            "reference-test", 1, ParallelEvaluatorErrorClassifier.instance()),
        new SimpleCycleDetector(true),
        UnnecessaryTemporaryStateDropperReceiver.NULL,
        unused -> keepGoing);
  }

  private EvaluationResult<SkyValue> evalWithDeadline(SkyKey key, boolean keepGoing)
      throws Exception {
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread thread =
        new TestThread(() -> result.set(evaluator(keepGoing).eval(ImmutableList.of(key))));
    thread.start();
    try {
      thread.joinAndAssertState(30_000);
    } finally {
      if (thread.isAlive()) {
        thread.interrupt();
        thread.join(30_000);
      }
    }
    return result.get();
  }

  private static final class TestFailure extends SkyFunctionException {
    TestFailure(String message) {
      super(new IOException(message), Transience.PERSISTENT);
    }
  }

  private static final class StoredReference implements SkyValueReference {
    private final SkyValue payload;
    private boolean resident = true;
    private int readers;
    private int requests;
    private int publications;
    private SettableFuture<Void> ready = SettableFuture.create();
    private final CountDownLatch requested = new CountDownLatch(1);

    StoredReference(SkyValue payload) {
      this.payload = payload;
      ready.set(null);
    }

    synchronized void evict() {
      assertThat(readers).isEqualTo(0);
      assertThat(publications).isEqualTo(1);
      resident = false;
      ready = SettableFuture.create();
    }

    void restore() {
      SettableFuture<Void> completion;
      synchronized (this) {
        resident = true;
        completion = ready;
      }
      completion.set(null);
    }

    synchronized void fail(IOException failure) {
      ready.setException(failure);
    }

    synchronized int readers() {
      return readers;
    }

    synchronized int requests() {
      return requests;
    }

    synchronized int publications() {
      return publications;
    }

    void awaitRequest() throws InterruptedException {
      assertThat(requested.await(30, TimeUnit.SECONDS)).isTrue();
    }

    synchronized boolean hydrationCancelled() {
      return ready.isCancelled();
    }

    @Override
    public synchronized Lease acquireResident() {
      if (!resident) {
        return null;
      }
      readers++;
      return new Lease() {
        private boolean closed;

        @Override
        public SkyValue value() {
          return payload;
        }

        @Override
        public void close() {
          synchronized (StoredReference.this) {
            if (!closed) {
              readers--;
              closed = true;
            }
          }
        }
      };
    }

    @Override
    public synchronized ListenableFuture<Void> requestResident() {
      requests++;
      requested.countDown();
      return Futures.nonCancellationPropagating(ready);
    }

    @Override
    public synchronized void graphPublished(SkyKey key, Version version) {
      publications++;
    }

    @Override
    public SkyValue readBlocking() {
      synchronized (this) {
        // A hidden synchronous graph read fails immediately instead of hanging the test worker.
        assertThat(resident).isTrue();
      }
      return SkyValueReference.super.readBlocking();
    }
  }
}
