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

import static com.google.common.base.Preconditions.checkState;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.devtools.build.skyframe.InvocationDependencyLedger.Failure;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import javax.annotation.Nullable;

/** Required invocation progress state, deliberately independent of droppable SkyKeyComputeState. */
final class InvocationDependencyState implements AutoCloseable {
  private enum Stage {
    LOOKUP,
    CHILD,
    WRITING,
    READY,
    CONSUMED
  }

  private static final class Receipt {
    final SkyKey child;
    Stage stage = Stage.LOOKUP;
    @Nullable ListenableFuture<?> future;
    boolean declared;
    volatile boolean signaled;

    Receipt(SkyKey child, ListenableFuture<Boolean> lookup) {
      this.child = child;
      this.future = lookup;
    }
  }

  private final InvocationControllerKey key;
  private final ParallelEvaluatorContext context;
  // Only the serialized controller computation mutates this map. Child signal threads read it.
  private final Map<SkyKey, Receipt> pending = new ConcurrentHashMap<>();
  // One extra bounded lookup lets an evicted caller cursor replay a completed prefix even when all
  // active slots are occupied. It never declares an additional child while the window is full.
  @Nullable private Receipt replayLookup;
  private volatile boolean closed;
  private int peakPending;
  private long retired;

  InvocationDependencyState(InvocationControllerKey key, ParallelEvaluatorContext context) {
    this.key = key;
    this.context = context;
  }

  InvocationControllerKey key() {
    return key;
  }

  boolean request(SkyKey child) throws Failure, InterruptedException {
    checkState(!closed, "Invocation already closed");
    checkState(!(child instanceof InvocationControllerKey), "Controllers cannot be dependencies");
    checkState(
        key.isCompletionOnlyDependency(child),
        "Ordinary semantic dependencies cannot use invocation completion: %s",
        child);
    checkState(
        !context.keepGoing(child), "Invocation completion children require fail-fast evaluation");
    Receipt receipt = pending.get(child);
    if (receipt != null) {
      if (receipt.stage == Stage.READY || receipt.stage == Stage.CONSUMED) {
        receipt.stage = Stage.CONSUMED;
        return true;
      }
      return false;
    }
    if (replayLookup != null && replayLookup.child.equals(child)) {
      if (!replayLookup.future.isDone()) {
        return false;
      }
      if ((Boolean) completed(replayLookup.future)) {
        replayLookup = null;
        return true;
      }
      if (pending.size() == key.maxPendingCompletions()) {
        return false;
      }
      receipt = replayLookup;
      replayLookup = null;
      receipt.stage = Stage.CHILD;
      receipt.future = null;
    } else {
      if (pending.size() == key.maxPendingCompletions()) {
        if (replayLookup == null) {
          replayLookup = lookup(child);
        }
        return false;
      }
      receipt = lookup(child);
    }
    pending.put(child, receipt);
    peakPending = Math.max(peakPending, pending.size());
    return false;
  }

  private Receipt lookup(SkyKey child) throws InterruptedException {
    ListenableFuture<Boolean> future = key.completionLedger().contains(child);
    watch(future);
    return new Receipt(child, future);
  }

  private void watch(ListenableFuture<?> operation) throws InterruptedException {
    // The enqueue runs before the future reported to the quiescing executor completes. This also
    // handles already-completed I/O without a lost wakeup, and does not accumulate external-dep
    // counters or register the same future again on every partial restart.
    ListenableFuture<?> wakeup =
        Futures.whenAllComplete(operation)
            .run(
                () -> {
                  synchronized (this) {
                    if (!closed) {
                      context.getVisitor().enqueueEvaluation(key, null, true);
                    }
                  }
                },
                MoreExecutors.directExecutor());
    context.getExecutor().dependOnFuture(wakeup);
  }

  /**
   * Signals and queues under the same lock used by retirement; no late child mailbox is possible.
   */
  synchronized boolean signal(NodeEntry entry, Version version, SkyKey child) {
    boolean ready = entry.signalDep(version, child);
    Receipt receipt = pending.get(child);
    checkState(receipt != null && receipt.declared, "Unexpected controller signal: %s", child);
    checkState(!receipt.signaled, "Duplicate controller signal: %s", child);
    receipt.signaled = true;
    // In particular, cached DONE + another unfinished child must wake this partial controller.
    if (!closed) {
      context.getVisitor().enqueueEvaluation(key, null, true);
    }
    return ready;
  }

  /** Ordinary hydration/admission futures may unblock discovery before native children finish. */
  synchronized void signalExternalDependency(NodeEntry entry) {
    entry.signalDep(entry.getVersion(), null);
    if (!closed) {
      context.getVisitor().enqueueEvaluation(key, null, true);
    }
  }

  /** Runs after compute, before adding newly requested native deps. No user code runs afterward. */
  void afterCompute(SkyFunctionEnvironment env, NodeEntry entry, @Nullable SkyValue result)
      throws InterruptedException, Failure {
    ArrayList<Receipt> retiring = new ArrayList<>();
    for (Receipt receipt : pending.values()) {
      if (receipt.stage == Stage.CONSUMED) {
        pending.remove(receipt.child, receipt);
        context.getVisitor().enqueueEvaluation(key, null, true);
        continue;
      }
      if (receipt.stage == Stage.LOOKUP && receipt.future.isDone()) {
        boolean completed = (Boolean) completed(receipt.future);
        receipt.future = null;
        receipt.stage = completed ? Stage.READY : Stage.CHILD;
        if (completed) {
          context.getVisitor().enqueueEvaluation(key, null, true);
        }
      }
      if (receipt.stage == Stage.CHILD) {
        SkyValue raw = env.requestInvocationChild(receipt.child);
        receipt.declared = true;
        if (raw != null && ValueWithMetadata.getMaybeErrorInfo(raw) == null) {
          env.replayInvocationChildEvents(receipt.child, raw);
          receipt.future = key.completionLedger().record(receipt.child);
          receipt.stage = Stage.WRITING;
          watch(receipt.future);
        }
      }
      if (receipt.stage == Stage.WRITING
          && receipt.future.isDone()
          && receipt.signaled
          && entry.getTemporaryDirectDeps().contains(receipt.child)) {
        completed(receipt.future);
        retiring.add(receipt);
      }
    }
    if (!retiring.isEmpty()) {
      synchronized (this) {
        // signal() holds this lock through enqueue. Both the native signal and its notification
        // precede retirement. Compact once for the whole bounded batch, not once per child.
        Set<SkyKey> completedChildren = new LinkedHashSet<>();
        for (Receipt receipt : retiring) {
          NodeEntry child = context.getGraph().get(key, Reason.OTHER, receipt.child);
          checkState(
              child != null && child.isDone(), "Invocation child changed: %s", receipt.child);
          checkState(
              child.getErrorInfo() == null, "Cannot acknowledge an error: %s", receipt.child);
          // Child first: on exceptional abort, parent cleanup still knows every removed edge.
          // DONE edgeless nodes already discarded their reverse deps and cannot mutate them.
          // Keep the completion/error checks above and retire the parent's temporary edge below.
          // Query through decorators, but remove through the original entry so their hooks run.
          if (child.retainsReverseDepsAfterDone()) {
            child.removeReverseDep(key);
          }
          completedChildren.add(receipt.child);
        }
        entry.retireInvocationDependencies(completedChildren);
        for (Receipt receipt : retiring) {
          env.forgetInvocationChild(receipt.child);
          receipt.future = null;
          receipt.stage = Stage.READY;
        }
        retired += retiring.size();
        context.getVisitor().enqueueEvaluation(key, null, true);
      }
    }
    if (replayLookup != null && replayLookup.future.isDone()) {
      // Observe terminal I/O errors even if a caller lost its cursor and has not revisited this
      // key.
      boolean replayed = (Boolean) completed(replayLookup.future);
      if (!replayed
          && pending.size() == key.maxPendingCompletions()
          && pending.values().stream().allMatch(receipt -> receipt.stage == Stage.READY)) {
        throw new Failure("Controller abandoned its full completed invocation window", null);
      }
    }
    if (result != null && (!pending.isEmpty() || replayLookup != null)) {
      throw new Failure("Controller returned before consuming all invocation completions", null);
    }
  }

  private static Object completed(ListenableFuture<?> future) throws Failure {
    try {
      return Futures.getDone(future);
    } catch (ExecutionException | CancellationException e) {
      throw new Failure("Invocation completion ledger failed", e);
    }
  }

  int pendingCountForTesting() {
    return pending.size();
  }

  int peakPendingForTesting() {
    return peakPending;
  }

  long retiredForTesting() {
    return retired;
  }

  synchronized void stopWakeups() {
    closed = true;
  }

  @Override
  public synchronized void close() {
    closed = true;
    for (Receipt receipt : pending.values()) {
      if (receipt.future != null) {
        receipt.future.cancel(true);
      }
    }
    if (replayLookup != null) {
      replayLookup.future.cancel(true);
      replayLookup = null;
    }
    pending.clear();
  }
}
