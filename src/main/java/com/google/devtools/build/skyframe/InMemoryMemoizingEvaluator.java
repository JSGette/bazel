// Copyright 2014 The Bazel Authors. All rights reserved.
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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.util.TestType;
import java.lang.ref.Reference;
import java.util.Map;

/**
 * An in-memory {@link MemoizingEvaluator} that uses the eager invalidation strategy. This class is,
 * by itself, not thread-safe. Neither is it thread-safe to use this class in parallel with any of
 * the returned graphs. However, it is allowed to access the graph from multiple threads as long as
 * that does not happen in parallel with an {@link #evaluate} call.
 *
 * <p>This memoizing evaluator uses a monotonically increasing {@link IntVersion} for incremental
 * evaluations and {@link Version#constant} for non-incremental evaluations.
 */
public final class InMemoryMemoizingEvaluator extends AbstractInMemoryMemoizingEvaluator {

  // Not final only for testing.
  private InMemoryGraph graph;
  // A testing view must never replace the resource owner of a successfully constructed evaluator.
  private final InMemoryGraph ownedBackend;
  private final AutoCloseable backendRelease;
  private boolean backendClosed;

  public InMemoryMemoizingEvaluator(
      Map<SkyFunctionName, SkyFunction> skyFunctions, Differencer differencer) {
    this(skyFunctions, differencer, EvaluationProgressReceiver.NULL);
  }

  public InMemoryMemoizingEvaluator(
      Map<SkyFunctionName, SkyFunction> skyFunctions,
      Differencer differencer,
      EvaluationProgressReceiver progressReceiver) {
    this(
        skyFunctions,
        differencer,
        progressReceiver,
        GraphInconsistencyReceiver.THROWING,
        EventFilter.FULL_STORAGE,
        new EmittedEventState(),
        /* keepEdges= */ true,
        /* usePooledInterning= */ true);
  }

  public InMemoryMemoizingEvaluator(
      Map<SkyFunctionName, SkyFunction> skyFunctions,
      Differencer differencer,
      EvaluationProgressReceiver progressReceiver,
      GraphInconsistencyReceiver graphInconsistencyReceiver,
      EventFilter eventFilter,
      EmittedEventState emittedEventState,
      boolean keepEdges,
      boolean usePooledInterning) {
    super(
        ImmutableMap.copyOf(skyFunctions),
        differencer,
        new DirtyAndInflightTrackingProgressReceiver(progressReceiver),
        eventFilter,
        emittedEventState,
        graphInconsistencyReceiver,
        keepEdges,
        Version.minimal());
    this.graph =
        keepEdges
            ? InMemoryGraph.create(usePooledInterning)
            : InMemoryGraph.createEdgeless(usePooledInterning);
    this.ownedBackend = graph;
    this.backendRelease = graph instanceof AutoCloseable closeable ? closeable : () -> {};
  }

  /**
   * Creates an incremental evaluator that owns the supplied edge-preserving backend.
   *
   * <p>Successful construction transfers exclusive backend ownership to this evaluator. The caller
   * retains ownership if construction fails. No temporary heap graph or global interning pool is
   * created. The backend must preserve dependencies and must not be used by another evaluator.
   * Terminal {@link #cleanupInterningPools} closes an {@link AutoCloseable} backend after all value
   * leases retire; a failed close retains the same owner for another cleanup attempt. Pool cleanup
   * may already have succeeded when backend closure fails.
   */
  public InMemoryMemoizingEvaluator(
      Map<SkyFunctionName, SkyFunction> skyFunctions,
      Differencer differencer,
      EvaluationProgressReceiver progressReceiver,
      GraphInconsistencyReceiver graphInconsistencyReceiver,
      EventFilter eventFilter,
      EmittedEventState emittedEventState,
      InMemoryGraph ownedBackend) {
    this(
        skyFunctions,
        differencer,
        progressReceiver,
        graphInconsistencyReceiver,
        eventFilter,
        emittedEventState,
        ownedBackend,
        ownedBackend instanceof AutoCloseable closeable ? closeable : () -> {});
  }

  /**
   * Owns an edge-preserving backend through an explicit release callback.
   *
   * <p>The callback can release this evaluator's share of a command-owned backend whose separate
   * final-observer owner outlives the evaluator. It must retain the exact backend, not resolve a
   * mutable selector. Successful construction transfers this release obligation; construction
   * failure leaves it with the caller. Failure during release retains this same callback for retry.
   */
  public InMemoryMemoizingEvaluator(
      Map<SkyFunctionName, SkyFunction> skyFunctions,
      Differencer differencer,
      EvaluationProgressReceiver progressReceiver,
      GraphInconsistencyReceiver graphInconsistencyReceiver,
      EventFilter eventFilter,
      EmittedEventState emittedEventState,
      InMemoryGraph ownedBackend,
      AutoCloseable backendRelease) {
    super(
        ImmutableMap.copyOf(skyFunctions),
        differencer,
        new DirtyAndInflightTrackingProgressReceiver(progressReceiver),
        eventFilter,
        emittedEventState,
        graphInconsistencyReceiver,
        /* keepEdges= */ true,
        Version.minimal());
    this.ownedBackend = checkNotNull(ownedBackend);
    this.backendRelease = checkNotNull(backendRelease);
    this.graph = ownedBackend;
  }

  @Override
  protected void closeGraphForDiscard() {
    if (backendClosed) {
      return;
    }
    try {
      backendRelease.close();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted closing evaluator-owned graph backend", e);
    } catch (Exception e) {
      throw new IllegalStateException("Cannot close evaluator-owned graph backend", e);
    } finally {
      Reference.reachabilityFence(ownedBackend);
    }
    backendClosed = true;
  }

  @Override
  public void injectGraphTransformerForTesting(GraphTransformerForTesting transformer) {
    checkState(TestType.isInTest());
    this.graph = transformer.transform(this.graph);
  }

  @Override
  public InMemoryGraph getInMemoryGraph() {
    return graph;
  }

  @VisibleForTesting
  public ImmutableMap<SkyFunctionName, SkyFunction> getSkyFunctionsForTesting() {
    return skyFunctions;
  }
}
