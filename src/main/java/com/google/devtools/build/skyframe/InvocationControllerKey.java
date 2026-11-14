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

import java.util.UUID;

/**
 * Experimental, invocation-only controller capability.
 *
 * <p>The key must be a fresh, sole, fail-fast evaluation root, must have no semantic parents, and
 * partitions its children into completion-only and ordinary semantic dependencies. Completion-only
 * children may be requested only with {@link SkyFunction.Environment#requestInvocationCompletion};
 * ordinary dependencies retain their normal values, edges and invalidation semantics. The root
 * cannot return a reusable semantic result, recover from rewind/reset, or enrich a child error
 * during error bubbling. The caller must remove this root after consuming the evaluation result.
 * Ordinary SkyFunctions and their dependency semantics are unaffected.
 *
 * <p>Only pending completion receipts are bounded by this interface. It makes no bound on the
 * controller's own state, scheduler, child graph, event replay state, or total heap.
 */
public interface InvocationControllerKey extends SkyKey {
  UUID invocationId();

  InvocationDependencyLedger completionLedger();

  int maxPendingCompletions();

  /**
   * A pure, immutable partition for this invocation. True forbids semantic reads or manual
   * registration of this key; false forbids completion retirement. The partition must not depend on
   * admission/completion state. The default permits only completion requests.
   */
  default boolean isCompletionOnlyDependency(SkyKey child) {
    return true;
  }

  /**
   * Explicitly permits native reset/rewind of an ordinary semantic descendant during this
   * invocation. The predicate must be pure and immutable from evaluator admission through teardown.
   * The controller itself and completion-only keys are always forbidden, independently of this
   * predicate. Every key in a rewind graph must be permitted before any node can be changed.
   *
   * <p>Permitted keys cannot be read or manually registered directly by the controller: its cursor
   * and once-only completion signals cannot recover from a previously signaled dependency becoming
   * undone. Ordinary descendants retain native rewind semantics. An automatic restart of an
   * unpermitted key aborts the invocation without resetting that key or retracting a receipt.
   */
  default boolean allowsRewind(SkyKey key) {
    return false;
  }

  @Override
  default boolean supportsPartialReevaluation() {
    return true;
  }

  @Override
  default boolean skipsBatchPrefetch() {
    return true;
  }

  @Override
  default boolean valueIsShareable() {
    return false;
  }
}
