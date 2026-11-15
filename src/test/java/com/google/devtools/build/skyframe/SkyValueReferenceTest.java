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
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.events.ExtendedEventHandler.Postable;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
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

  private InMemoryGraph graph = new InMemoryGraphImpl();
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
              if (parentCalls.incrementAndGet() == 1) {
                assertThat(env.getDependencyValueReference(leaf, reference.payload)).isNull();
                assertThat(reference.requests()).isEqualTo(0);
              }
              env.getValuesAndExceptions(ImmutableList.of(leaf, helper));
              SkyValue value = read(env, leaf);
              if (value == null || env.getValue(helper) == null) {
                return null;
              }
              assertThat(reference.readers()).isEqualTo(1);
              assertThat(env.getDependencyValueReference(leaf, value)).isSameInstanceAs(reference);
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
  public void coldDependencyWorkingSetSurvivesRestartsAndComputeStateDrops(
      @TestParameter({"2", "3"}) int dependencyCount) throws Exception {
    SkyKey parent = key("parent");
    List<SkyKey> leaves = new ArrayList<>();
    List<SkyKey> helpers = new ArrayList<>();
    List<StoredReference> references = new ArrayList<>();
    AtomicReference<ParallelEvaluator> activeEvaluator = new AtomicReference<>();
    for (int i = 0; i < dependencyCount; i++) {
      SkyKey leaf = key("leaf-" + i);
      StoredReference reference = install(leaf);
      reference.evictAfterLastRelease();
      reference.evict();
      leaves.add(leaf);
      references.add(reference);
      SkyKey helper = key("restore-" + i);
      helpers.add(helper);
      int dependency = i;
      tester
          .getOrCreate(helper)
          .setBuilder(
              (unused, env) -> {
                // One evaluator worker: this runs only after the parent has suspended. Dropping
                // optional compute state must not drop the parent's required decoded working set.
                activeEvaluator.get().stateCache.invalidateAll();
                for (int previous = 0; previous < dependency; previous++) {
                  assertThat(references.get(previous).readers()).isEqualTo(1);
                }
                reference.restore();
                return new StringValue("restored");
              });
    }
    AtomicInteger parentCalls = new AtomicInteger();
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              assertThat(parentCalls.incrementAndGet()).isAtMost(dependencyCount + 1);
              env.getState(() -> new Environment.SkyKeyComputeState() {});
              for (int i = 0; i < dependencyCount; i++) {
                if (read(env, leaves.get(i)) == null) {
                  env.getValue(helpers.get(i));
                  return null;
                }
                assertThat(references.get(i).readers()).isEqualTo(1);
              }
              return new StringValue("parent");
            });
    activeEvaluator.set(evaluator(false));

    EvaluationResult<SkyValue> result = evalWithDeadline(parent, activeEvaluator.get());

    assertThat(result.hasError()).isFalse();
    assertThat(parentCalls.get()).isEqualTo(dependencyCount + 1);
    for (StoredReference reference : references) {
      assertThat(reference.requests()).isEqualTo(1);
      assertThat(reference.readers()).isEqualTo(0);
      assertThat(reference.publications()).isEqualTo(1);
    }
  }

  @Test
  public void sharedColdDiamondMakesBoundedProgressUnderImmediateEviction() throws Exception {
    SkyKey first = key("first");
    SkyKey second = key("second");
    SkyKey left = key("left");
    SkyKey right = key("right");
    SkyKey root = key("root");
    StoredReference firstReference = install(first);
    StoredReference secondReference = install(second);
    firstReference.evictAfterLastRelease();
    secondReference.evictAfterLastRelease();
    firstReference.evict();
    secondReference.evict();
    AtomicInteger calls = new AtomicInteger();
    for (SkyKey branch : ImmutableList.of(left, right)) {
      SkyKey firstHelper = key(branch + "-restore-first");
      SkyKey secondHelper = key(branch + "-restore-second");
      tester
          .getOrCreate(firstHelper)
          .setBuilder(
              (unused, env) -> {
                firstReference.restore();
                return new StringValue("first restored");
              });
      tester
          .getOrCreate(secondHelper)
          .setBuilder(
              (unused, env) -> {
                assertThat(firstReference.readers()).isAtLeast(1);
                secondReference.restore();
                return new StringValue("second restored");
              });
      tester
          .getOrCreate(branch)
          .setBuilder(
              (unused, env) -> {
                assertThat(calls.incrementAndGet()).isAtMost(6);
                if (read(env, first) == null) {
                  env.getValue(firstHelper);
                  return null;
                }
                if (read(env, second) == null) {
                  env.getValue(secondHelper);
                  return null;
                }
                return new StringValue("branch");
              });
    }
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              SkyframeLookupResult dependencies =
                  env.getValuesAndExceptions(ImmutableList.of(left, right));
              return dependencies.get(left) == null || dependencies.get(right) == null
                  ? null
                  : new StringValue("diamond");
            });

    EvaluationResult<SkyValue> result = evalWithDeadline(root, false);

    assertThat(result.get(root)).isEqualTo(new StringValue("diamond"));
    assertThat(result.hasError()).isFalse();
    assertThat(firstReference.requests()).isAtMost(2);
    assertThat(secondReference.requests()).isAtMost(2);
    assertThat(firstReference.readers()).isEqualTo(0);
    assertThat(secondReference.readers()).isEqualTo(0);
    assertThat(firstReference.publications()).isEqualTo(1);
    assertThat(secondReference.publications()).isEqualTo(1);
  }

  @Test
  public void suspendedWorkingSetReleasedWhenAnotherHydrationFails() throws Exception {
    assertSuspendedWorkingSetReleased(/* interrupt= */ false);
  }

  @Test
  public void suspendedWorkingSetReleasedWhenAnotherDependencyInterrupts() throws Exception {
    assertSuspendedWorkingSetReleased(/* interrupt= */ true);
  }

  @Test
  public void resetReleasesPreviousGenerationBeforeRestarting() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    SkyKey helper = key("helper");
    StoredReference reference = install(leaf);
    reference.evictAfterLastRelease();
    tester
        .getOrCreate(helper)
        .setBuilder(
            (unused, env) -> {
              assertThat(reference.readers()).isEqualTo(0);
              reference.restore();
              return new StringValue("restored");
            });
    AtomicInteger calls = new AtomicInteger();
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              int call = calls.incrementAndGet();
              assertThat(call).isAtMost(3);
              if (call == 1) {
                assertThat(read(env, leaf)).isNotNull();
                assertThat(reference.readers()).isEqualTo(1);
                return SkyFunction.Reset.selfOnly(parent);
              }
              if (call == 2) {
                assertThat(reference.readers()).isEqualTo(0);
              }
              if (read(env, leaf) == null) {
                env.getValue(helper);
                return null;
              }
              return new StringValue("after reset");
            });
    AtomicInteger resets = new AtomicInteger();
    ParallelEvaluator evaluator =
        evaluator(
            false,
            (key, others, inconsistency) -> {
              assertThat(key).isEqualTo(parent);
              assertThat(inconsistency.name()).isEqualTo("RESET_REQUESTED");
              resets.incrementAndGet();
            });

    EvaluationResult<SkyValue> result = evalWithDeadline(parent, evaluator);

    assertThat(result.get(parent)).isEqualTo(new StringValue("after reset"));
    assertThat(result.hasError()).isFalse();
    assertThat(resets.get()).isEqualTo(1);
    assertThat(calls.get()).isEqualTo(3);
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void commitCallbackReplacementKeepsItsOwnLeaseGeneration() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    SkyKey root = key("root");
    StoredReference reference = install(leaf);
    reference.evictAfterLastRelease();
    AtomicReference<ParallelEvaluator> activeEvaluator = new AtomicReference<>();
    AtomicReference<ParallelEvaluatorContext.ValueLeaseOwner> original = new AtomicReference<>();
    AtomicReference<ParallelEvaluatorContext.ValueLeaseOwner> replacement = new AtomicReference<>();
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              assertThat(read(env, leaf)).isNotNull();
              original.set(activeEvaluator.get().evaluatorContext.existingValueLeases(parent));
              return new StringValue("parent");
            });
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              if (env.getValue(parent) == null) {
                return null;
              }
              ParallelEvaluatorContext context = activeEvaluator.get().evaluatorContext;
              assertThat(context.existingValueLeases(parent)).isSameInstanceAs(replacement.get());
              assertThat(reference.readers()).isEqualTo(1);
              // Delayed cleanup of the old generation must not detach the replacement owner.
              context.releaseValueLeases(parent, original.get());
              assertThat(context.existingValueLeases(parent)).isSameInstanceAs(replacement.get());
              assertThat(reference.readers()).isEqualTo(1);
              return new StringValue("root");
            });
    EvaluationProgressReceiver receiver =
        new EvaluationProgressReceiver() {
          @Override
          public void evaluated(
              SkyKey key,
              EvaluationState state,
              @Nullable SkyValue value,
              @Nullable ErrorInfo error,
              @Nullable GroupedDeps deps) {
            if (!key.equals(parent)) {
              return;
            }
            ParallelEvaluatorContext context = activeEvaluator.get().evaluatorContext;
            assertThat(context.existingValueLeases(parent)).isNull();
            assertThat(reference.readers()).isEqualTo(1);
            // Model a later generation opening its owner during the native commit callback. This
            // exercises the ownership boundary deterministically, not an actual concurrent rewind.
            ParallelEvaluatorContext.ValueLeaseOwner reopened = context.valueLeases(parent);
            assertThat(reopened).isNotSameInstanceAs(original.get());
            reopened.put(reference, reference.acquireResident());
            replacement.set(reopened);
            assertThat(reference.readers()).isEqualTo(2);
          }
        };
    activeEvaluator.set(evaluator(false, GraphInconsistencyReceiver.THROWING, receiver));

    EvaluationResult<SkyValue> result = evalWithDeadline(root, activeEvaluator.get());

    assertThat(result.get(root)).isEqualTo(new StringValue("root"));
    assertThat(result.hasError()).isFalse();
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void cachedComputeValueCommitsWithoutRereadAndReleasesBeforeDependentRuns()
      throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    SkyKey helper = key("helper");
    SkyKey root = key("root");
    StoredReference reference = install(leaf);
    reference.evictAfterLastRelease();
    AtomicReference<ParallelEvaluator> activeEvaluator = new AtomicReference<>();
    AtomicInteger calls = new AtomicInteger();
    tester
        .getOrCreate(helper)
        .setBuilder(
            (unused, env) -> {
              assertThat(reference.readers()).isEqualTo(1);
              return new StringValue("helper");
            });
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              int call = calls.incrementAndGet();
              CachedValueState state = env.getState(CachedValueState::new);
              if (call == 1) {
                state.value = read(env, leaf);
                assertThat(state.value).isNotNull();
                assertThat(env.getValue(helper)).isNull();
                return null;
              }
              assertThat(call).isEqualTo(2);
              assertThat(state.value).isEqualTo(new StringValue("stored leaf"));
              assertThat(reference.readers()).isEqualTo(1);
              // This activation uses the value retained in compute state and does not read any
              // reference through its fresh environment before committing.
              assertThat(env.getValue(helper)).isNotNull();
              return new StringValue("parent");
            });
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              if (env.getValue(parent) == null) {
                return null;
              }
              assertThat(reference.readers()).isEqualTo(0);
              assertThat(activeEvaluator.get().evaluatorContext.existingValueLeases(parent))
                  .isNull();
              return new StringValue("root");
            });
    activeEvaluator.set(evaluator(false));

    EvaluationResult<SkyValue> result = evalWithDeadline(root, activeEvaluator.get());

    assertThat(result.get(root)).isEqualTo(new StringValue("root"));
    assertThat(result.hasError()).isFalse();
    assertThat(calls.get()).isEqualTo(2);
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void publicationObserverReceivesTypedValueUnderLease(@TestParameter boolean cold)
      throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey helper = key("helper");
    SkyKey root = key("root");
    StringValue payload = new StringValue("typed payload");
    StoredReference reference = new StoredReference(payload);
    if (cold) {
      reference.makeColdBeforePublication();
    }
    AtomicInteger computations = new AtomicInteger();
    tester
        .getOrCreate(leaf)
        .setBuilder(
            (unused, env) -> {
              computations.incrementAndGet();
              return reference;
            });
    tester
        .getOrCreate(helper)
        .setBuilder(
            (unused, env) -> {
              if (cold) {
                ListenableFuture<Void> requested = reference.whenRequested();
                if (!requested.isDone()) {
                  // A single-worker executor may schedule this sibling before the cold leaf.
                  // Yield until that leaf requests hydration instead of depending on FIFO order.
                  env.dependOnFuture(requested);
                  return null;
                }
                assertThat(reference.publications()).isEqualTo(0);
                assertThat(reference.requests()).isEqualTo(1);
                reference.restore();
              }
              return new StringValue("helper");
            });
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              env.getValuesAndExceptions(ImmutableList.of(leaf, helper));
              if (read(env, leaf) == null || env.getValue(helper) == null) {
                return null;
              }
              return new StringValue("root");
            });
    AtomicInteger callbacks = new AtomicInteger();
    EvaluationProgressReceiver receiver =
        new EvaluationProgressReceiver() {
          @Override
          public void evaluated(
              SkyKey key,
              EvaluationState state,
              @Nullable SkyValue value,
              @Nullable ErrorInfo error,
              @Nullable GroupedDeps deps) {
            if (key.equals(leaf)) {
              assertThat(value).isSameInstanceAs(payload);
              assertThat(reference.publications()).isEqualTo(1);
              assertThat(reference.readers()).isEqualTo(1);
              callbacks.incrementAndGet();
            }
          }
        };

    EvaluationResult<SkyValue> result =
        evalWithDeadline(root, evaluator(false, GraphInconsistencyReceiver.THROWING, receiver));

    assertThat(result.get(root)).isEqualTo(new StringValue("root"));
    assertThat(result.hasError()).isFalse();
    assertThat(computations.get()).isEqualTo(1);
    assertThat(callbacks.get()).isEqualTo(1);
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(
            ValueWithMetadata.justValue(
                graph
                    .get(null, QueryableGraph.Reason.OTHER, leaf)
                    .getValueMaybeWithMetadataNonBlocking()))
        .isSameInstanceAs(reference);
  }

  @Test
  public void coldScopedCompletedResultPreservesEventsAndRunsProducerOnce(
      @TestParameter boolean notifying) throws Exception {
    if (notifying) {
      graph =
          NotifyingHelper.makeNotifyingTransformer((key, type, order, context) -> {})
              .transform(graph);
    }
    SkyKey producer = key("producer");
    var reference = new ScopedReference(new StringValue("scoped result"));
    var calls = new AtomicInteger();
    var callbacks = new AtomicInteger();
    var post = new ResultPost("producer event");
    var events = new StoredEventHandler();
    tester
        .getOrCreate(producer)
        .setBuilder(
            (unused, env) -> {
              calls.incrementAndGet();
              env.getListener().post(post);
              return reference;
            });
    var evaluator =
        evaluator(
            false,
            GraphInconsistencyReceiver.THROWING,
            new EvaluationProgressReceiver() {
              @Override
              public void evaluated(
                  SkyKey key,
                  EvaluationState state,
                  SkyValue value,
                  ErrorInfo error,
                  GroupedDeps deps) {
                if (key.equals(producer) && value != null) {
                  assertThat(value).isSameInstanceAs(reference.delegate.payload);
                  assertThat(reference.delegate.readers()).isEqualTo(1);
                  callbacks.incrementAndGet();
                }
              }
            },
            events);
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread reader =
        new TestThread(() -> result.set(evaluator.eval(ImmutableList.of(producer))));
    reader.start();
    try {
      reference.delegate.awaitRequest();
      assertThat(calls.get()).isEqualTo(1);
      assertThat(events.getPosts()).isEmpty();
      assertThat(reference.delegate.publications()).isEqualTo(0);
      NodeEntry first = graph.get(null, QueryableGraph.Reason.OTHER, producer);
      NodeEntry second = graph.get(null, QueryableGraph.Reason.OTHER, producer);
      if (notifying) {
        assertThat(second).isNotSameInstanceAs(first);
      }
      assertThat(first.getNodeIdentity()).isNotNull();
      assertThat(second.getNodeIdentity()).isSameInstanceAs(first.getNodeIdentity());
      // The completed environment is mandatory state, independent of optional compute caches.
      evaluator.stateCache.invalidateAll();
    } finally {
      reference.delegate.restore();
      reader.joinAndAssertState(30_000);
    }
    assertThat(result.get().get(producer)).isSameInstanceAs(reference.delegate.payload);
    assertThat(calls.get()).isEqualTo(1);
    assertThat(callbacks.get()).isEqualTo(1);
    assertThat(events.getPosts()).containsExactly(post);
    assertThat(reference.delegate.readers()).isEqualTo(0);
    assertThat(reference.opened.get()).isGreaterThan(0);
    assertThat(reference.closed.get()).isEqualTo(reference.opened.get());
  }

  @Test
  public void coldCompletedResultRejectsReplacementNodeWithSameKey() throws Exception {
    SkyKey producer = key("replaced producer");
    var reference = new ScopedReference(new StringValue("stale result"));
    var calls = new AtomicInteger();
    var events = new StoredEventHandler();
    var completedReadInstalled = new CountDownLatch(1);
    var activeEvaluator = new AtomicReference<ParallelEvaluator>();
    tester
        .getOrCreate(producer)
        .setBuilder(
            (unused, env) -> {
              calls.incrementAndGet();
              env.getListener().post(new ResultPost("stale event"));
              return reference;
            });
    var evaluator =
        evaluator(
            false,
            GraphInconsistencyReceiver.THROWING,
            new EvaluationProgressReceiver() {
              @Override
              public void stateEnding(SkyKey key, NodeState state) {
                if (key.equals(producer) && state == NodeState.COMMIT) {
                  // The first COMMIT ends before completeReferenceValue even acquires the cold
                  // result. Wait for the later COMMIT that actually installs its continuation.
                  var owner = activeEvaluator.get().evaluatorContext.existingValueLeases(producer);
                  if (owner != null && owner.completedValueRead() != null) {
                    completedReadInstalled.countDown();
                  }
                }
              }
            },
            events);
    activeEvaluator.set(evaluator);
    var failure = new AtomicReference<RuntimeException>();
    TestThread reader =
        new TestThread(
            () -> {
              failure.set(
                  assertThrows(
                      RuntimeException.class, () -> evaluator.eval(ImmutableList.of(producer))));
            });
    reader.start();
    NodeEntry replacement;
    Throwable setupFailure = null;
    try {
      reference.delegate.awaitRequest();
      assertThat(completedReadInstalled.await(30, TimeUnit.SECONDS)).isTrue();
      NodeEntry original = graph.get(null, QueryableGraph.Reason.OTHER, producer);
      var owner = evaluator.evaluatorContext.existingValueLeases(producer);
      assertThat(owner).isNotNull();
      assertThat(owner.completedValueRead()).isNotNull();
      // Recreate the actual graph node while deliberately retaining the old pending owner. A key
      // comparison would accept this stale result, whereas node-incarnation identity must reject
      // it.
      graph.remove(producer);
      replacement =
          graph
              .createIfAbsentBatch(null, QueryableGraph.Reason.OTHER, ImmutableList.of(producer))
              .get(producer);
      assertThat(((InMemoryNodeEntry) replacement).getKey())
          .isEqualTo(((InMemoryNodeEntry) original).getKey());
      assertThat(replacement.getNodeIdentity()).isNotSameInstanceAs(original.getNodeIdentity());
      assertThat(replacement.addReverseDepAndCheckIfDone(null))
          .isEqualTo(NodeEntry.DependencyState.NEEDS_SCHEDULING);
      replacement.markRebuilding();
      assertThat(replacement.isReadyToEvaluate()).isTrue();
      assertThat(evaluator.evaluatorContext.existingValueLeases(producer)).isSameInstanceAs(owner);
    } catch (Exception | Error failureDuringSetup) {
      setupFailure = failureDuringSetup;
      throw failureDuringSetup;
    } finally {
      try {
        reference.delegate.restore();
        reader.joinAndAssertState(30_000);
      } catch (Exception | Error readerFailure) {
        // If replacement setup failed, restoring the original node may legitimately succeed.
        // Do not let the reader's expected-failure assertion hide that primary setup failure.
        if (setupFailure != null) {
          setupFailure.addSuppressed(readerFailure);
        } else {
          throw readerFailure;
        }
      }
    }
    assertThat(Throwables.getRootCause(failure.get()))
        .hasMessageThat()
        .contains("Completed result entry changed");
    assertThat(replacement.isDone()).isFalse();
    assertThat(calls.get()).isEqualTo(1);
    assertThat(reference.delegate.publications()).isEqualTo(0);
    assertThat(events.getPosts()).isEmpty();
    assertThat(reference.delegate.readers()).isEqualTo(0);
    assertThat(reference.closed.get()).isEqualTo(reference.opened.get());
  }

  @Test
  public void completedReadRejectsNullNodeIdentityBeforeInstallingReadinessListener() {
    var listeners = new AtomicInteger();
    var ready =
        new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(
            SettableFuture.<Void>create()) {
          @Override
          public void addListener(Runnable listener, java.util.concurrent.Executor executor) {
            listeners.incrementAndGet();
            super.addListener(listener, executor);
          }
        };
    assertThat(
            assertThrows(
                NullPointerException.class,
                () ->
                    new ParallelEvaluatorContext.PendingCompletedValueRead(
                        mock(SkyFunctionEnvironment.class),
                        mock(NodeEntry.class),
                        new ScopedReference(new StringValue("invalid identity")),
                        ready)))
        .hasMessageThat()
        .contains("Null node incarnation identity");
    assertThat(listeners.get()).isEqualTo(0);
  }

  @Test
  public void coldResultThenDelayedGraphPublicationRunsProducerOnce(@TestParameter boolean scoped)
      throws Exception {
    SkyKey producer = key("producer");
    var scopedReference = new ScopedReference(new StringValue("prepared result"));
    var reference = scopedReference.delegate;
    SkyValueReference original = scoped ? scopedReference : reference;
    var calls = new AtomicInteger();
    var preparations = new AtomicInteger();
    var closed = new AtomicInteger();
    var preparing = new CountDownLatch(1);
    var prepared = SettableFuture.<ProcessableGraph.ValuePublication>create();
    graph =
        new InMemoryGraphImpl() {
          @Override
          public ListenableFuture<? extends ProcessableGraph.ValuePublication>
              prepareValueForPublication(SkyKey key, SkyValueReference value) {
            assertThat(key).isEqualTo(producer);
            assertThat(value).isSameInstanceAs(original);
            assertThat(reference.readers()).isEqualTo(1);
            preparations.incrementAndGet();
            preparing.countDown();
            return prepared;
          }
        };
    tester
        .getOrCreate(producer)
        .setBuilder(
            (unused, env) -> {
              calls.incrementAndGet();
              return original;
            });
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread reader =
        new TestThread(() -> result.set(evaluator(false).eval(ImmutableList.of(producer))));
    reader.start();
    try {
      reference.awaitRequest();
      assertThat(preparations.get()).isEqualTo(0);
      reference.restore();
      assertThat(preparing.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(reference.publications()).isEqualTo(0);
      assertThat(calls.get()).isEqualTo(1);
    } finally {
      reference.restore();
      prepared.set(
          new ProcessableGraph.ValuePublication() {
            @Override
            public SkyValueReference value() {
              return original;
            }

            @Override
            public void close() {
              closed.incrementAndGet();
            }
          });
      reader.joinAndAssertState(30_000);
    }
    assertThat(result.get().get(producer)).isSameInstanceAs(reference.payload);
    assertThat(calls.get()).isEqualTo(1);
    assertThat(preparations.get()).isEqualTo(1);
    assertThat(closed.get()).isEqualTo(1);
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(scopedReference.closed.get()).isEqualTo(scopedReference.opened.get());
  }

  private enum ResultFailure {
    MISSING,
    CORRUPT,
    CANCELLED
  }

  @Test
  public void failedCompletedResultNeverPublishesOrRerunsProducer(
      @TestParameter ResultFailure failureKind, @TestParameter boolean keepGoing) throws Exception {
    SkyKey producer = key("producer");
    var reference = new ScopedReference(new StringValue("unavailable result"));
    var calls = new AtomicInteger();
    tester
        .getOrCreate(producer)
        .setBuilder(
            (unused, env) -> {
              calls.incrementAndGet();
              return reference;
            });
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread reader =
        new TestThread(() -> result.set(evaluator(keepGoing).eval(ImmutableList.of(producer))));
    reader.start();
    try {
      reference.delegate.awaitRequest();
    } finally {
      switch (failureKind) {
        case MISSING -> reference.delegate.fail(new FileNotFoundException("missing result"));
        case CORRUPT -> reference.delegate.fail(new IOException("corrupt result"));
        case CANCELLED -> reference.delegate.ready.cancel(false);
      }
      reader.joinAndAssertState(30_000);
    }
    assertThat(result.get().get(producer)).isNull();
    assertThat(result.get().getError(producer).getException())
        .isInstanceOf(SkyValueReference.ReadFailureException.class);
    assertThat(calls.get()).isEqualTo(1);
    assertThat(reference.delegate.publications()).isEqualTo(0);
    assertThat(reference.delegate.readers()).isEqualTo(0);
    assertThat(reference.closed.get()).isEqualTo(reference.opened.get());
    NodeEntry entry = graph.get(null, QueryableGraph.Reason.OTHER, producer);
    assertThat(entry == null || !entry.isDone()).isTrue();
  }

  @Test
  public void interruptedCompletedResultClosesScopeWithoutCancellingBackend() throws Exception {
    SkyKey producer = key("producer");
    var reference = new ScopedReference(new StringValue("interrupted result"));
    var calls = new AtomicInteger();
    tester
        .getOrCreate(producer)
        .setBuilder(
            (unused, env) -> {
              calls.incrementAndGet();
              return reference;
            });
    TestThread reader =
        new TestThread(
            () ->
                assertThrows(
                    InterruptedException.class,
                    () -> evaluator(false).eval(ImmutableList.of(producer))));
    reader.start();
    try {
      reference.delegate.awaitRequest();
      reader.interrupt();
      reader.joinAndAssertState(30_000);
      assertThat(reference.delegate.hydrationCancelled()).isFalse();
      assertThat(reference.closed.get()).isEqualTo(reference.opened.get());
    } finally {
      reference.delegate.restore();
      if (reader.isAlive()) {
        reader.interrupt();
        reader.join(30_000);
      }
    }
    assertThat(calls.get()).isEqualTo(1);
    assertThat(reference.delegate.publications()).isEqualTo(0);
    assertThat(reference.delegate.readers()).isEqualTo(0);
  }

  @Test
  public void coldCompletedResultRejectsChildRewoundAtTheSameVersion() throws Exception {
    SkyKey child = key("child");
    SkyKey producer = key("producer");
    SkyKey rewinder = key("rewinder");
    SkyKey root = key("root");
    var stale = new ScopedReference(new StringValue("stale result"));
    var fresh = new ScopedReference(new StringValue("fresh result"));
    fresh.delegate.restore();
    var childCalls = new AtomicInteger();
    var producerCalls = new AtomicInteger();
    var rewindCalls = new AtomicInteger();
    var firstVersion = new AtomicReference<Version>();
    var events = new StoredEventHandler();
    tester
        .getOrCreate(child)
        .setBuilder((unused, env) -> new StringValue("child " + childCalls.incrementAndGet()));
    tester
        .getOrCreate(producer)
        .setBuilder(
            (unused, env) -> {
              SkyValue dependency = env.getValue(child);
              if (dependency == null) {
                return null;
              }
              int call = producerCalls.incrementAndGet();
              assertThat(call).isAtMost(2);
              env.getListener().post(new ResultPost("generation " + call));
              if (call == 1) {
                assertThat(dependency).isEqualTo(new StringValue("child 1"));
                firstVersion.set(graph.get(null, QueryableGraph.Reason.OTHER, child).getVersion());
                return stale;
              }
              assertThat(dependency).isEqualTo(new StringValue("child 2"));
              assertThat(stale.closed.get()).isEqualTo(stale.opened.get());
              return fresh;
            });
    tester
        .getOrCreate(rewinder)
        .setBuilder(
            (unused, env) -> {
              env.dependOnFuture(stale.delegate.whenRequested());
              if (env.valuesMissing() || env.getValue(child) == null) {
                return null;
              }
              if (rewindCalls.incrementAndGet() == 1) {
                var rewind = SkyFunction.Reset.newRewindGraphFor(rewinder);
                rewind.putEdge(rewinder, child);
                return SkyFunction.Reset.of(rewind);
              }
              assertThat(env.getValue(child)).isEqualTo(new StringValue("child 2"));
              assertThat(graph.get(null, QueryableGraph.Reason.OTHER, child).getVersion())
                  .isEqualTo(firstVersion.get());
              // The child is DONE again with the same graph version before hydration wakes the
              // producer.
              stale.delegate.restore();
              return new StringValue("rewound");
            });
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              env.getValuesAndExceptions(ImmutableList.of(producer, rewinder));
              SkyValue value = env.getValue(producer);
              if (value == null || env.getValue(rewinder) == null) {
                return null;
              }
              assertThat(value).isSameInstanceAs(fresh.delegate.payload);
              return new StringValue("root");
            });
    var evaluator =
        evaluator(
            false,
            (key, others, inconsistency) -> {
              assertThat(key).isAnyOf(rewinder, producer);
              assertThat(inconsistency.name())
                  .isAnyOf("RESET_REQUESTED", "PARENT_FORCE_REBUILD_OF_CHILD");
            },
            EvaluationProgressReceiver.NULL,
            events);
    EvaluationResult<SkyValue> result = evalWithDeadline(root, evaluator);
    assertThat(result.hasError()).isFalse();
    assertThat(producerCalls.get()).isEqualTo(2);
    assertThat(childCalls.get()).isEqualTo(2);
    assertThat(stale.delegate.publications()).isEqualTo(0);
    assertThat(fresh.delegate.publications()).isEqualTo(1);
    assertThat(events.getPosts()).containsExactly(new ResultPost("generation 2"));
    assertThat(stale.closed.get()).isEqualTo(stale.opened.get());
    assertThat(fresh.closed.get()).isEqualTo(fresh.opened.get());
    assertThat(stale.delegate.readers()).isEqualTo(0);
    assertThat(fresh.delegate.readers()).isEqualTo(0);
  }

  @Test
  public void oldCompletedResultWakeCannotSignalReplacementGeneration() {
    SkyKey producer = key("producer");
    var context = evaluator(false).evaluatorContext;
    var oldOwner = context.valueLeases(producer);
    var ready = SettableFuture.<Void>create();
    var uncancellable =
        new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(ready) {
          @Override
          public boolean cancel(boolean interrupt) {
            return false;
          }
        };
    var entry = mock(NodeEntry.class);
    when(entry.getNodeIdentity()).thenReturn(new Object());
    var pending =
        new ParallelEvaluatorContext.PendingCompletedValueRead(
            mock(SkyFunctionEnvironment.class),
            entry,
            new ScopedReference(new StringValue("abandoned")),
            uncancellable);
    clearInvocations(entry);
    oldOwner.setCompletedValueRead(pending);
    ready.addListener(
        () -> context.signalValuePublication(producer, entry, oldOwner),
        MoreExecutors.directExecutor());
    context.releaseValueLeases(producer, oldOwner);
    assertThat(oldOwner.isTerminal()).isFalse();
    var replacement = context.valueLeases(producer);
    assertThat(replacement).isNotSameInstanceAs(oldOwner);
    ready.set(null);
    verifyNoInteractions(entry);
    assertThat(context.existingValueLeases(producer)).isSameInstanceAs(replacement);
    assertThat(oldOwner.isTerminal()).isTrue();
    context.releaseValueLeases(producer, replacement);
  }

  @Test
  public void exactScopedIdentityReusesPendingAndResidentPinsAcrossReplacementWrappers()
      throws Exception {
    var retirement = new ParallelEvaluatorContext.ValueLeaseRetirement();
    var first = new ParallelEvaluatorContext.ValueLeaseOwner(retirement);
    var second = new ParallelEvaluatorContext.ValueLeaseOwner(retirement);
    var nativeReference = new ScopedReference(new StringValue("one native payload"));
    var authority = new Object();
    var queries = new AtomicInteger();
    var initial =
        new CertifiedReference(
            nativeReference, new ScopeCertificate(authority, 1, "candidate"), queries);
    var scope = first.readScope(initial);
    var cancelledView = scope.requestResident();
    cancelledView.cancel(false);
    assertThat(nativeReference.delegate.hydrationCancelled()).isFalse();
    for (int i = 0; i < 80; i++) {
      var replacement =
          new CertifiedReference(
              nativeReference, new ScopeCertificate(authority, 1, "candidate"), queries);
      assertThat(first.get(replacement)).isNull();
      assertThat(first.readScope(replacement)).isSameInstanceAs(scope);
    }
    assertThat(nativeReference.opened.get()).isEqualTo(1);
    nativeReference.delegate.restore();
    var lease = scope.acquireResident();
    first.put(initial, lease);
    var replacement =
        new CertifiedReference(
            nativeReference, new ScopeCertificate(authority, 1, "candidate"), queries);
    assertThat(first.get(replacement)).isSameInstanceAs(lease);
    var independent = second.readScope(replacement);
    assertThat(independent).isNotSameInstanceAs(scope);
    second.put(replacement, independent.acquireResident());
    assertThat(nativeReference.delegate.readers()).isEqualTo(2);
    first.close();
    assertThat(nativeReference.closed.get()).isEqualTo(1);
    assertThat(second.get(replacement).value()).isSameInstanceAs(nativeReference.delegate.payload);
    assertThat(nativeReference.delegate.readers()).isEqualTo(1);
    second.close();
    assertThat(nativeReference.closed.get()).isEqualTo(2);
    assertThat(nativeReference.delegate.readers()).isEqualTo(0);
    assertThat(first.isTerminal()).isTrue();
    assertThat(second.isTerminal()).isTrue();
  }

  @Test
  public void scopedIdentityReleaseRemovesIndexAndDifferentBindingsStayIndependent() {
    var owner =
        new ParallelEvaluatorContext.ValueLeaseOwner(
            new ParallelEvaluatorContext.ValueLeaseRetirement());
    var nativeReference = new ScopedReference(new StringValue("equal content"));
    nativeReference.delegate.restore();
    var authority = new Object();
    var queries = new AtomicInteger();
    var original =
        new CertifiedReference(
            nativeReference, new ScopeCertificate(authority, 1, "candidate"), queries);
    var first = owner.readScope(original);
    owner.put(original, first.acquireResident());
    owner.release(nativeReference.delegate.payload);
    assertThat(nativeReference.closed.get()).isEqualTo(1);
    var again =
        new CertifiedReference(
            nativeReference, new ScopeCertificate(authority, 1, "candidate"), queries);
    assertThat(owner.get(again)).isNull();
    assertThat(owner.readScope(again)).isNotSameInstanceAs(first);
    for (var binding :
        List.of(
            new ScopeCertificate(new Object(), 1, "candidate"),
            new ScopeCertificate(authority, 2, "candidate"),
            new ScopeCertificate(authority, 1, "other candidate"),
            new ScopeCertificate(authority, 1, "Aa"),
            new ScopeCertificate(authority, 1, "BB"))) {
      var distinct = new CertifiedReference(nativeReference, binding, queries);
      assertThat(owner.readScope(distinct)).isNotSameInstanceAs(owner.readScope(again));
      assertThat(owner.get(distinct)).isNull();
    }
    assertThat(new ScopeCertificate(authority, 1, "Aa").hashCode())
        .isEqualTo(new ScopeCertificate(authority, 1, "BB").hashCode());
    assertThat(nativeReference.opened.get()).isEqualTo(7);
    owner.close();
    assertThat(nativeReference.closed.get()).isEqualTo(7);
    assertThat(owner.isTerminal()).isTrue();
  }

  @Test
  public void mixedDefaultScopedReferencesDoNotTriggerIdentityScans() {
    var owner =
        new ParallelEvaluatorContext.ValueLeaseOwner(
            new ParallelEvaluatorContext.ValueLeaseRetirement());
    var nativeReference = new ScopedReference(new StringValue("mixed"));
    var queries = new AtomicInteger();
    for (int i = 0; i < 256; i++) {
      var ordinary = new CertifiedReference(nativeReference, null, queries);
      assertThat(owner.get(ordinary)).isNull();
      owner.readScope(ordinary);
    }
    var authority = new Object();
    for (int i = 0; i < 80; i++) {
      var replacement =
          new CertifiedReference(
              nativeReference, new ScopeCertificate(authority, 1, "same"), queries);
      assertThat(owner.get(replacement)).isNull();
      owner.readScope(replacement);
    }
    assertThat(nativeReference.opened.get()).isEqualTo(257);
    assertThat(queries.get()).isAtMost(4 * (256 + 80));
    owner.close();
    assertThat(nativeReference.closed.get()).isEqualTo(257);
  }

  @Test
  public void completedReadCancellationFailureSurvivesSuccessfulRetryUntilOwnerObservesIt() {
    var retirement = new ParallelEvaluatorContext.ValueLeaseRetirement();
    var owner = new ParallelEvaluatorContext.ValueLeaseOwner(retirement);
    var ready = SettableFuture.<Void>create();
    var attempts = new AtomicInteger();
    var failure = new IllegalStateException("readiness cancellation failed");
    var failsOnce =
        new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(ready) {
          @Override
          public boolean cancel(boolean interrupt) {
            if (attempts.incrementAndGet() == 1) {
              throw failure;
            }
            return super.cancel(interrupt);
          }
        };
    var entry = mock(NodeEntry.class);
    when(entry.getNodeIdentity()).thenReturn(new Object());
    var pending =
        new ParallelEvaluatorContext.PendingCompletedValueRead(
            mock(SkyFunctionEnvironment.class),
            entry,
            new ScopedReference(new StringValue("cancelled")),
            failsOnce);
    owner.setCompletedValueRead(pending);
    assertThat(assertThrows(IllegalStateException.class, pending::close)).isSameInstanceAs(failure);
    assertThat(pending.isTerminal()).isFalse();
    // A later successful cancellation cannot erase the failure before the owning fence sees it.
    pending.close();
    assertThat(pending.isTerminal()).isTrue();
    assertThat(pending.cleanupFailure()).isSameInstanceAs(failure);
    assertThat(
            Throwables.getRootCause(
                assertThrows(IllegalStateException.class, () -> retirement.closeOwner(owner))))
        .isSameInstanceAs(failure);
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(owner.isTerminal()).isTrue();
    assertThat(retirement.pendingOwnersForTesting()).isEqualTo(0);
    retirement.retryAll();
  }

  @Test
  public void completedResultReadyBeforeWakeRegistrationDoesNotLoseSignal() throws Exception {
    SkyKey producer = key("producer");
    var reference = new ScopedReference(new StringValue("ready before registration"));
    var calls = new AtomicInteger();
    var restored = new AtomicInteger();
    var active = new AtomicReference<ParallelEvaluator>();
    tester
        .getOrCreate(producer)
        .setBuilder(
            (unused, env) -> {
              calls.incrementAndGet();
              return reference;
            });
    var receiver =
        new EvaluationProgressReceiver() {
          @Override
          public void stateEnding(SkyKey key, NodeState state) {
            if (key.equals(producer) && state == NodeState.COMMIT) {
              var owner = active.get().evaluatorContext.existingValueLeases(producer);
              if (owner != null && owner.completedValueRead() != null) {
                assertThat(restored.incrementAndGet()).isEqualTo(1);
                reference.delegate.restore();
              }
            }
          }
        };
    active.set(evaluator(false, GraphInconsistencyReceiver.THROWING, receiver));
    var result = evalWithDeadline(producer, active.get());
    assertThat(result.get(producer)).isSameInstanceAs(reference.delegate.payload);
    assertThat(calls.get()).isEqualTo(1);
    assertThat(restored.get()).isEqualTo(1);
    assertThat(reference.closed.get()).isEqualTo(reference.opened.get());
  }

  @Test
  public void uncheckedInitialEnqueueFailureJoinsWorkerBeforeReleasingItsLease() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey firstRoot = key("first-root");
    SkyKey secondRoot = key("second-root");
    StoredReference reference = install(leaf);
    CountDownLatch acquired = new CountDownLatch(1);
    CountDownLatch allowExit = new CountDownLatch(1);
    CountDownLatch workerExited = new CountDownLatch(1);
    RuntimeException failure = new IllegalStateException("initial enqueue callback failed");
    tester
        .getOrCreate(firstRoot)
        .setBuilder(
            (unused, env) -> {
              assertThat(read(env, leaf)).isNotNull();
              acquired.countDown();
              try {
                allowExit.await();
                return new StringValue("unexpected completion");
              } finally {
                try {
                  assertThat(reference.readers()).isEqualTo(1);
                } finally {
                  workerExited.countDown();
                }
              }
            });
    tester.set(secondRoot, new StringValue("never started"));
    EvaluationProgressReceiver receiver =
        new EvaluationProgressReceiver() {
          @Override
          public void enqueueing(SkyKey key) {
            if (key.equals(secondRoot)) {
              assertThat(Uninterruptibles.awaitUninterruptibly(acquired, 30, TimeUnit.SECONDS))
                  .isTrue();
              throw failure;
            }
          }
        };
    ParallelEvaluator evaluator = evaluator(false, GraphInconsistencyReceiver.THROWING, receiver);

    try {
      assertThat(
              assertThrows(
                  RuntimeException.class,
                  () -> evaluator.eval(ImmutableList.of(firstRoot, secondRoot))))
          .isSameInstanceAs(failure);
      assertThat(workerExited.getCount()).isEqualTo(0);
      assertThat(reference.readers()).isEqualTo(0);
    } finally {
      allowExit.countDown();
      try {
        evaluator.evaluatorContext.getVisitor().waitForCompletion();
      } catch (InterruptedException | SchedulerException expectedAbort) {
        // Preserve the regression's cleanup even when exercised against an unfixed evaluator.
      }
      Thread.interrupted();
    }
  }

  @Test
  public void explicitReleaseUsesIdentityAndLeavesAnotherParentsPinIntact() throws Exception {
    SkyKey first = key("first");
    SkyKey alias = key("alias");
    SkyKey equal = key("equal");
    SkyKey releaser = key("releaser");
    SkyKey keeper = key("keeper");
    SkyKey root = key("root");
    StringValue payload = new StringValue("same contents");
    StoredReference firstReference = install(first, new StoredReference(payload));
    StoredReference aliasReference = install(alias, new StoredReference(payload));
    StoredReference equalReference =
        install(equal, new StoredReference(new StringValue("same contents")));
    int firstCloses = firstReference.closeAttempts();
    int aliasCloses = aliasReference.closeAttempts();
    int equalCloses = equalReference.closeAttempts();
    firstReference.evictAfterLastRelease();
    aliasReference.evictAfterLastRelease();
    equalReference.evictAfterLastRelease();
    SettableFuture<Void> keeperPinned = SettableFuture.create();
    SettableFuture<Void> released = SettableFuture.create();
    AtomicReference<ParallelEvaluator> activeEvaluator = new AtomicReference<>();
    AtomicReference<ParallelEvaluatorContext.ValueLeaseOwner> releaserOwner =
        new AtomicReference<>();
    Runnable observeRelease =
        () -> {
          // All aliases must be unregistered before the first close can trigger pressure/callbacks.
          assertThat(releaserOwner.get().get(firstReference)).isNull();
          assertThat(releaserOwner.get().get(aliasReference)).isNull();
        };
    firstReference.onLeaseClosed(observeRelease);
    aliasReference.onLeaseClosed(observeRelease);
    tester
        .getOrCreate(keeper)
        .setBuilder(
            (unused, env) -> {
              assertThat(read(env, first)).isNotNull();
              keeperPinned.set(null);
              if (!released.isDone()) {
                env.dependOnFuture(released);
                return null;
              }
              assertThat(firstReference.readers()).isEqualTo(1);
              return new StringValue("keeper");
            });
    tester
        .getOrCreate(releaser)
        .setBuilder(
            (unused, env) -> {
              if (!keeperPinned.isDone()) {
                env.dependOnFuture(keeperPinned);
                return null;
              }
              SkyValue value = read(env, first);
              assertThat(read(env, alias)).isSameInstanceAs(value);
              assertThat(read(env, equal)).isEqualTo(value);
              assertThat(read(env, equal)).isNotSameInstanceAs(value);
              assertThat(firstReference.readers()).isEqualTo(2);
              releaserOwner.set(
                  activeEvaluator.get().evaluatorContext.existingValueLeases(releaser));
              env.releaseValue(value);
              assertThat(firstReference.readers()).isEqualTo(1);
              assertThat(aliasReference.readers()).isEqualTo(0);
              assertThat(equalReference.readers()).isEqualTo(1);
              released.set(null);
              return new StringValue("releaser");
            });
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              SkyframeLookupResult deps =
                  env.getValuesAndExceptions(ImmutableList.of(releaser, keeper));
              return deps.get(releaser) == null || deps.get(keeper) == null
                  ? null
                  : new StringValue("root");
            });
    activeEvaluator.set(evaluator(false));

    EvaluationResult<SkyValue> result = evalWithDeadline(root, activeEvaluator.get());

    assertThat(result.get(root)).isEqualTo(new StringValue("root"));
    assertThat(result.hasError()).isFalse();
    assertThat(firstReference.readers()).isEqualTo(0);
    assertThat(aliasReference.readers()).isEqualTo(0);
    assertThat(equalReference.readers()).isEqualTo(0);
    assertThat(firstReference.closeAttempts() - firstCloses).isEqualTo(2);
    assertThat(aliasReference.closeAttempts() - aliasCloses).isEqualTo(1);
    assertThat(equalReference.closeAttempts() - equalCloses).isEqualTo(1);
  }

  @Test
  public void releasedDependencyRereadSuspendsWithoutReexecutingOrLosingEdges() throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    SkyKey helper = key("helper");
    StoredReference reference = install(leaf);
    NodeEntry entry = graph.get(null, QueryableGraph.Reason.OTHER, leaf);
    Version originalVersion = entry.getVersion();
    int originalCloses = reference.closeAttempts();
    reference.evictAfterLastRelease();
    AtomicInteger calls = new AtomicInteger();
    tester
        .getOrCreate(helper)
        .setBuilder(
            (unused, env) -> {
              assertThat(reference.readers()).isEqualTo(0);
              assertThat(reference.requests()).isEqualTo(1);
              reference.restore();
              return new StringValue("restored");
            });
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              int call = calls.incrementAndGet();
              assertThat(call).isAtMost(2);
              SkyValue value = read(env, leaf);
              assertThat(value).isNotNull();
              if (call == 1) {
                env.releaseValue(value);
                assertThat(reference.readers()).isEqualTo(0);
                assertThat(read(env, leaf)).isNull();
                env.getValue(helper);
                return null;
              }
              assertThat(reference.readers()).isEqualTo(1);
              return new StringValue("parent");
            });

    EvaluationResult<SkyValue> result = evalWithDeadline(parent, false);

    assertThat(result.get(parent)).isEqualTo(new StringValue("parent"));
    assertThat(result.hasError()).isFalse();
    assertThat(calls.get()).isEqualTo(2);
    assertThat(reference.requests()).isEqualTo(1);
    assertThat(reference.publications()).isEqualTo(1);
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(reference.closeAttempts() - originalCloses).isEqualTo(2);
    assertThat(graph.get(null, QueryableGraph.Reason.OTHER, leaf)).isSameInstanceAs(entry);
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getVersion()).isEqualTo(originalVersion);
    assertThat(graph.get(null, QueryableGraph.Reason.OTHER, parent).getDirectDeps())
        .containsAtLeast(leaf, helper);
  }

  @Test
  public void forwardingEnvironmentReleasesNativeOwner(
      @TestParameter({"recording", "worker"}) String wrapper) throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey parent = key("parent");
    StoredReference reference = install(leaf);
    reference.evictAfterLastRelease();
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              SkyValue value = read(env, leaf);
              assertThat(value).isNotNull();
              Environment forwarding =
                  wrapper.equals("recording")
                      ? new RecordingSkyFunctionEnvironment(env, key -> {}, keys -> {}, error -> {})
                      : new WorkerSkyFunctionEnvironment(
                          env,
                          () -> {
                            throw new AssertionError("release must not request a new environment");
                          });
              forwarding.releaseValue(value);
              assertThat(reference.readers()).isEqualTo(0);
              return new StringValue("parent");
            });

    assertThat(evalWithDeadline(parent, false).hasError()).isFalse();
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void dependencyReferenceLookupRequiresDeclaredKeyExactIdentityAndLivePin(
      @TestParameter({"native", "recording", "worker"}) String wrapper) throws Exception {
    SkyKey leaf = key("leaf");
    SkyKey alias = key("alias");
    SkyKey plain = key("plain");
    SkyKey unknown = key("never-requested");
    SkyKey parent = key("parent");
    StringValue payload = new StringValue("shared payload");
    StoredReference reference = install(leaf, new StoredReference(payload));
    StoredReference aliasReference = install(alias, new StoredReference(payload));
    tester.set(plain, payload);
    assertThat(evaluator(false).eval(ImmutableList.of(plain)).hasError()).isFalse();
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              Environment forwarding =
                  switch (wrapper) {
                    case "recording" ->
                        new RecordingSkyFunctionEnvironment(
                            env, key -> {}, keys -> {}, error -> {});
                    case "worker" ->
                        new WorkerSkyFunctionEnvironment(
                            env,
                            () -> {
                              throw new AssertionError(
                                  "reference lookup must not obtain another environment");
                            });
                    default -> env;
                  };
              assertThat(forwarding.getDependencyValueReference(leaf, payload)).isNull();
              assertThat(forwarding.getDependencyValueReference(unknown, payload)).isNull();
              assertThat(read(env, leaf)).isSameInstanceAs(payload);
              assertThat(forwarding.getDependencyValueReference(leaf, payload))
                  .isSameInstanceAs(reference);
              assertThat(
                      forwarding.getDependencyValueReference(
                          leaf, new StringValue("shared payload")))
                  .isNull();
              // Identical decoded payloads under distinct keys must not choose the other key's
              // reference.
              assertThat(forwarding.getDependencyValueReference(alias, payload)).isNull();
              assertThat(read(env, alias)).isSameInstanceAs(payload);
              assertThat(forwarding.getDependencyValueReference(alias, payload))
                  .isSameInstanceAs(aliasReference);
              assertThat(read(env, plain)).isSameInstanceAs(payload);
              assertThat(forwarding.getDependencyValueReference(plain, payload)).isNull();
              assertThat(reference.readers()).isEqualTo(1);
              assertThat(aliasReference.readers()).isEqualTo(1);
              forwarding.releaseValue(payload);
              assertThat(forwarding.getDependencyValueReference(leaf, payload)).isNull();
              assertThat(forwarding.getDependencyValueReference(alias, payload)).isNull();
              assertThat(reference.readers()).isEqualTo(0);
              assertThat(aliasReference.readers()).isEqualTo(0);
              assertThat(read(env, leaf)).isSameInstanceAs(payload);
              assertThat(forwarding.getDependencyValueReference(leaf, payload))
                  .isSameInstanceAs(reference);
              return new StringValue("parent");
            });
    assertThat(evalWithDeadline(parent, false).hasError()).isFalse();
    assertThat(reference.requests()).isEqualTo(0);
    assertThat(aliasReference.requests()).isEqualTo(0);
    assertThat(reference.readers()).isEqualTo(0);
    assertThat(aliasReference.readers()).isEqualTo(0);
    assertThat(graph.get(null, QueryableGraph.Reason.OTHER, parent).getDirectDeps())
        .containsExactly(leaf, alias, plain);
    assertThat(graph.get(null, QueryableGraph.Reason.OTHER, unknown)).isNull();
  }

  private void assertSuspendedWorkingSetReleased(boolean interrupt) throws Exception {
    SkyKey first = key("first");
    SkyKey second = key("second");
    SkyKey parent = key("parent");
    SkyKey helper = key("helper");
    StoredReference firstReference = install(first);
    StoredReference secondReference = install(second);
    firstReference.evictAfterLastRelease();
    secondReference.evict();
    tester
        .getOrCreate(helper)
        .setBuilder(
            (unused, env) -> {
              assertThat(firstReference.readers()).isEqualTo(1);
              if (interrupt) {
                throw new InterruptedException("interrupt a suspended working set");
              }
              secondReference.fail(new IOException("fail a suspended working set"));
              return new StringValue("helper");
            });
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              assertThat(read(env, first)).isNotNull();
              if (read(env, second) == null) {
                env.getValue(helper);
                return null;
              }
              return new StringValue("unexpected success");
            });

    if (interrupt) {
      assertThrows(
          InterruptedException.class, () -> evaluator(false).eval(ImmutableList.of(parent)));
    } else {
      assertThat(evalWithDeadline(parent, true).getCatastrophe())
          .isInstanceOf(SkyValueReference.ReadFailureException.class);
    }
    assertThat(firstReference.readers()).isEqualTo(0);
    assertThat(secondReference.readers()).isEqualTo(0);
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
    return install(leaf, reference);
  }

  private StoredReference install(SkyKey leaf, StoredReference reference) throws Exception {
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
    return evaluator(keepGoing, GraphInconsistencyReceiver.THROWING);
  }

  private ParallelEvaluator evaluator(
      boolean keepGoing, GraphInconsistencyReceiver inconsistencyReceiver) {
    return evaluator(keepGoing, inconsistencyReceiver, EvaluationProgressReceiver.NULL);
  }

  private ParallelEvaluator evaluator(
      boolean keepGoing,
      GraphInconsistencyReceiver inconsistencyReceiver,
      EvaluationProgressReceiver progressReceiver) {
    return evaluator(keepGoing, inconsistencyReceiver, progressReceiver, new StoredEventHandler());
  }

  private ParallelEvaluator evaluator(
      boolean keepGoing,
      GraphInconsistencyReceiver inconsistencyReceiver,
      EvaluationProgressReceiver progressReceiver,
      StoredEventHandler events) {
    return new ParallelEvaluator(
        graph,
        IntVersion.of(version++),
        Version.minimal(),
        tester.getSkyFunctionMap(),
        events,
        new EmittedEventState(),
        EventFilter.FULL_STORAGE,
        ErrorInfoManager.UseChildErrorInfoIfNecessary.INSTANCE,
        new DirtyAndInflightTrackingProgressReceiver(progressReceiver),
        inconsistencyReceiver,
        AbstractQueueVisitor.create(
            "reference-test", 1, ParallelEvaluatorErrorClassifier.instance()),
        new SimpleCycleDetector(true),
        UnnecessaryTemporaryStateDropperReceiver.NULL,
        unused -> keepGoing);
  }

  private EvaluationResult<SkyValue> evalWithDeadline(SkyKey key, boolean keepGoing)
      throws Exception {
    return evalWithDeadline(key, evaluator(keepGoing));
  }

  private EvaluationResult<SkyValue> evalWithDeadline(SkyKey key, ParallelEvaluator evaluator)
      throws Exception {
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread thread = new TestThread(() -> result.set(evaluator.eval(ImmutableList.of(key))));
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

  private static final class CachedValueState implements Environment.SkyKeyComputeState {
    @Nullable SkyValue value;
  }

  private record ResultPost(String message) implements Postable {
    @Override
    public boolean storeForReplay() {
      return true;
    }
  }

  private record ScopeCertificate(Object authority, long generation, String binding)
      implements SkyValueReference.ReadScopeIdentity {}

  /** New wrappers share only an exact certificate; borrowed payload methods always fail. */
  private static final class CertifiedReference implements SkyValueReference {
    private final ScopedReference delegate;
    @Nullable private final ReadScopeIdentity identity;
    private final AtomicInteger queries;

    CertifiedReference(
        ScopedReference delegate, @Nullable ReadScopeIdentity identity, AtomicInteger queries) {
      this.delegate = delegate;
      this.identity = identity;
      this.queries = queries;
    }

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    @Nullable
    public ReadScopeIdentity readScopeIdentity() {
      queries.incrementAndGet();
      return identity;
    }

    @Override
    public ReadScope openReadScope() {
      return delegate.openReadScope();
    }

    @Override
    public Lease acquireResident() {
      throw new AssertionError("Borrowed certified read");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("Borrowed certified hydration");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      throw new AssertionError("Read-only certificate");
    }
  }

  /** Read-scope-only handle: any borrowed access makes these result tests fail immediately. */
  private static final class ScopedReference implements SkyValueReference {
    final StoredReference delegate;
    final AtomicInteger opened = new AtomicInteger();
    final AtomicInteger closed = new AtomicInteger();

    ScopedReference(SkyValue value) {
      delegate = new StoredReference(value);
      delegate.makeColdBeforePublication();
    }

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    public ReadScope openReadScope() {
      opened.incrementAndGet();
      return new ReadScope() {
        private boolean closing;

        @Override
        public synchronized Lease acquireResident() {
          assertThat(closing).isFalse();
          return delegate.acquireResident();
        }

        @Override
        public synchronized ListenableFuture<Void> requestResident() {
          assertThat(closing).isFalse();
          return delegate.requestResident();
        }

        @Override
        public synchronized ListenableFuture<Void> closeAsync() {
          if (!closing) {
            closing = true;
            closed.incrementAndGet();
          }
          return Futures.immediateVoidFuture();
        }
      };
    }

    @Override
    public Lease acquireResident() {
      throw new AssertionError("Borrowed completed-result read");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("Borrowed completed-result hydration");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      delegate.graphPublished(key, version);
    }
  }

  private static final class StoredReference implements SkyValueReference {
    private final SkyValue payload;
    private boolean resident = true;
    private boolean evictAfterLastRelease;
    private int readers;
    private int closeAttempts;
    @Nullable private Runnable leaseClosed;
    private int requests;
    private int publications;
    private SettableFuture<Void> ready = SettableFuture.create();
    private final SettableFuture<Void> requestObserved = SettableFuture.create();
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

    synchronized void evictAfterLastRelease() {
      evictAfterLastRelease = true;
    }

    synchronized void makeColdBeforePublication() {
      assertThat(publications).isEqualTo(0);
      assertThat(readers).isEqualTo(0);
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

    synchronized int closeAttempts() {
      return closeAttempts;
    }

    synchronized void onLeaseClosed(Runnable callback) {
      leaseClosed = callback;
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

    ListenableFuture<Void> whenRequested() {
      return Futures.nonCancellationPropagating(requestObserved);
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
          Runnable callback = null;
          synchronized (StoredReference.this) {
            closeAttempts++;
            if (!closed) {
              readers--;
              closed = true;
              if (readers == 0 && evictAfterLastRelease) {
                evict();
              }
              callback = leaseClosed;
            }
          }
          if (callback != null) {
            callback.run();
          }
        }
      };
    }

    @Override
    public synchronized ListenableFuture<Void> requestResident() {
      requests++;
      requested.countDown();
      requestObserved.set(null);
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
