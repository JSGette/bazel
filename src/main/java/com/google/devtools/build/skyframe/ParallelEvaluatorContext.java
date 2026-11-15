// Copyright 2016 The Bazel Authors. All rights reserved.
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

import com.github.benmanes.caffeine.cache.Cache;
import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.collect.nestedset.NestedSetVisitor;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.concurrent.MultiThreadPoolsQuiescingExecutor;
import com.google.devtools.build.lib.concurrent.MultiThreadPoolsQuiescingExecutor.ThreadPoolType;
import com.google.devtools.build.lib.concurrent.QuiescingExecutor;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.events.Reportable;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyFunction.Environment.SkyKeyComputeState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/**
 * Context object holding sufficient information for {@link SkyFunctionEnvironment} to perform its
 * duties. Shared among all {@link SkyFunctionEnvironment} instances, which should regard this
 * object as a read-only collection of data.
 *
 * <p>Also used during cycle detection.
 */
class ParallelEvaluatorContext {

  private final QueryableGraph graph;
  private final Version graphVersion;
  private final Version minimalVersion;
  private final ImmutableMap<SkyFunctionName, SkyFunction> skyFunctions;
  private final ExtendedEventHandler reporter;
  private final EmittedEventState emittedEventState;
  private final NestedSetVisitor<Reportable> replayingNestedSetEventVisitor;
  private final Predicate<SkyKey> keepGoing;

  private final InflightTrackingProgressReceiver progressReceiver;
  private final EventFilter storedEventFilter;
  private final ErrorInfoManager errorInfoManager;
  private final GraphInconsistencyReceiver graphInconsistencyReceiver;
  private final QuiescingExecutor executor;
  private final Cache<SkyKey, SkyKeyComputeState> stateCache;
  private final boolean dfsScheduling;
  @Nullable private final ConcurrentHashMap<SkyKey, Integer> nodeDepths;

  // These are the required decoded working sets of in-flight nodes, not optional compute states.
  // Dropping them on a missing-dependency restart (or with stateCache under memory pressure) lets
  // two cold dependencies repeatedly evict each other before either evaluation can finish.
  // A key's map is accessed by its serialized compute activations, then by evaluation cleanup
  // only after all evaluator workers have quiesced. Different keys have independent maps.
  private final ConcurrentHashMap<SkyKey, ValueLeaseOwner> valueLeases = new ConcurrentHashMap<>();
  private final ValueLeaseRetirement valueLeaseRetirement;
  @Nullable private InvocationDependencyState invocationController;
  @Nullable private volatile ErrorInfo invocationAbort;

  private record PublicationAbort(SkyKey key, ValueWithMetadata failure) {}

  @Nullable private volatile PublicationAbort publicationAbort;
  private long publicationRewindEpoch;
  private int activeRewinds;
  private int activePublications;

  synchronized long publicationRewindEpoch() {
    return publicationRewindEpoch;
  }

  synchronized boolean lockPublicationAfterRewinding(long observedEpoch) {
    if (activeRewinds != 0 || publicationRewindEpoch != observedEpoch) {
      return false;
    }
    activePublications++;
    return true;
  }

  synchronized void unlockPublication() {
    checkState(activePublications > 0, "No publication owns the mutation gate");
    activePublications--;
    notifyAll();
  }

  synchronized void beginPublicationRewind() throws InterruptedException {
    // Same-kind entrants must remain concurrent even when the opposite kind is waiting: native
    // rewinds and graph mutation observers can coordinate with another entrant of their kind.
    while (activePublications != 0) {
      wait();
    }
    activeRewinds++;
    publicationRewindEpoch++;
  }

  synchronized void endPublicationRewind() {
    checkState(activeRewinds > 0, "No rewind owns the mutation gate");
    activeRewinds--;
    publicationRewindEpoch++;
    notifyAll();
  }

  void registerInvocationController(Set<SkyKey> roots, NodeBatch batch)
      throws InterruptedException {
    // An independent eval cannot inherit a completed invocation's capability/reset prohibition.
    // Prior owners are closed before eval returns; callbacks retain their own inactive owner.
    invocationController = null;
    invocationAbort = null;
    publicationAbort = null;
    for (SkyKey root : roots) {
      if (root instanceof InvocationControllerKey controller) {
        checkState(
            roots.size() == 1 && batch.get(root) == null,
            "Invocation controller must be a fresh, sole evaluation root");
        checkState(
            !keepGoing(root), "Invocation controllers currently require fail-fast evaluation");
        checkState(
            controller.supportsPartialReevaluation()
                && controller.skipsBatchPrefetch()
                && !controller.valueIsShareable()
                && controller.maxPendingCompletions() > 0,
            "Invalid invocation controller capability");
        controller.completionLedger().claim(controller.invocationId());
        invocationController = new InvocationDependencyState(controller, this);
      }
    }
  }

  @Nullable
  InvocationDependencyState invocationController(SkyKey key) {
    return invocationController != null && invocationController.key().equals(key)
        ? invocationController
        : null;
  }

  boolean hasInvocationController() {
    return invocationController != null;
  }

  void checkInvocationRewind(SkyKey key) throws InvocationDependencyLedger.Failure {
    if (invocationController == null) {
      return;
    }
    InvocationControllerKey controller = invocationController.key();
    if (key instanceof InvocationControllerKey
        || controller.equals(key)
        || controller.isCompletionOnlyDependency(key)
        || !controller.allowsRewind(key)) {
      throw new InvocationDependencyLedger.Failure(
          "Reset and rewind are not permitted for invocation key: " + key, null);
    }
  }

  void checkInvocationRewind(SkyKey owner, SkyFunction.Reset reset)
      throws InvocationDependencyLedger.Failure {
    if (invocationController == null) {
      return;
    }
    checkInvocationRewind(owner);
    // Check all nodes, including disconnected ones, before native traversal mutates any entry.
    // The capability is immutable, so this admission check needs no growing per-key registry.
    for (SkyKey key : reset.rewindGraph().nodes()) {
      checkInvocationRewind(key);
    }
  }

  SkyKey abortInvocationController(ErrorInfo error) {
    InvocationDependencyState controller = checkNotNull(invocationController);
    controller.stopWakeups();
    invocationAbort = error;
    return controller.key();
  }

  boolean isInvocationAbort(SkyKey key, ErrorInfo error) {
    return invocationController(key) != null && invocationAbort == error;
  }

  void abortValuePublication(SkyKey key, ValueWithMetadata failure) {
    // Only the winner of preventNewEvaluations reaches this method.
    publicationAbort = new PublicationAbort(key, failure);
  }

  @Nullable
  ValueWithMetadata valuePublicationAbort(SkyKey key, ErrorInfo error) {
    PublicationAbort abort = publicationAbort;
    return abort != null && key.equals(abort.key()) && abort.failure().getErrorInfo() == error
        ? abort.failure()
        : null;
  }

  void closeInvocationController() {
    if (invocationController != null) {
      invocationController.close();
      stateCache.invalidate(invocationController.key());
    }
  }

  boolean signalDep(NodeEntry entry, SkyKey parent, Version version, SkyKey child) {
    InvocationDependencyState controller = invocationController(parent);
    return controller == null || !controller.key().isCompletionOnlyDependency(child)
        ? entry.signalDep(version, child)
        : controller.signal(entry, version, child);
  }

  boolean isInvocationCompletion(SkyKey parent, SkyKey child) {
    InvocationDependencyState controller = invocationController(parent);
    return controller != null && controller.key().isCompletionOnlyDependency(child);
  }

  /** Adopts a possibly late scope before any caller can lose its cleanup ownership. */
  private static final class ReadScopeOwner {
    private final Runnable changed;
    @Nullable private SkyValueReference.ReadScope scope;
    private boolean opened;
    private boolean closing;
    private boolean attemptActive;
    private boolean terminal;
    @Nullable private Throwable failure;
    @Nullable private Throwable unreportedFailure;
    private SettableFuture<Void> completion = SettableFuture.create();

    ReadScopeOwner(Runnable changed) {
      this.changed = changed;
    }

    void open(SkyValueReference reference) {
      SkyValueReference.ReadScope acquired;
      try {
        acquired = checkNotNull(reference.openReadScope(), "Scoped reference returned no scope");
      } catch (RuntimeException | Error error) {
        synchronized (this) {
          opened = true;
          terminal = true;
        }
        completion.set(null);
        changed.run();
        throw error;
      }
      boolean retire;
      synchronized (this) {
        scope = acquired;
        opened = true;
        retire = closing;
      }
      if (retire) {
        close();
      }
    }

    synchronized SkyValueReference.ReadScope scope() {
      checkState(opened, "Read scope has not been opened");
      if (closing) {
        throw new SkyValueReference.UnavailableException("Read scope is retiring", null);
      }
      return checkNotNull(scope);
    }

    void close() {
      SkyValueReference.ReadScope owned;
      SettableFuture<Void> attempt;
      synchronized (this) {
        closing = true;
        if (!opened || terminal || attemptActive) {
          return;
        }
        if (failure != null) {
          completion = SettableFuture.create();
          failure = null;
        }
        attemptActive = true;
        owned = checkNotNull(scope);
        attempt = completion;
      }
      ListenableFuture<Void> pending;
      try {
        pending = checkNotNull(owned.closeAsync());
      } catch (RuntimeException | Error error) {
        pending = Futures.immediateFailedFuture(error);
      }
      var result = pending;
      result.addListener(
          () -> {
            Throwable failed = null;
            try {
              Futures.getDone(result);
            } catch (ExecutionException | RuntimeException | Error error) {
              failed = error;
            }
            synchronized (this) {
              attemptActive = false;
              failure = failed;
              if (failed != null) {
                unreportedFailure =
                    appendCleanupFailure(
                        unreportedFailure == null
                            ? null
                            : appendCleanupFailure(null, unreportedFailure),
                        failed);
              }
              if (failed == null) {
                terminal = true;
                scope = null;
              }
            }
            if (failed == null) {
              attempt.set(null);
            } else {
              attempt.setException(failed);
            }
            changed.run();
          },
          MoreExecutors.directExecutor());
    }

    synchronized boolean isTerminal() {
      return terminal && unreportedFailure == null;
    }

    synchronized ListenableFuture<Void> completion() {
      return Futures.nonCancellationPropagating(completion);
    }

    @Nullable
    synchronized Throwable failure() {
      return failure;
    }

    @Nullable
    synchronized Throwable takeCleanupFailure() {
      Throwable result = unreportedFailure;
      unreportedFailure = null;
      return result;
    }
  }

  /** Identity of one in-flight evaluation generation and its decoded dependency working set. */
  static final class ValueLeaseOwner implements AutoCloseable {
    private final ValueLeaseRetirement retirement;
    private final Map<SkyValueReference, SkyValueReference.Lease> leases = new IdentityHashMap<>();
    private final Map<SkyValueReference.Lease, Boolean> closingLeases = new IdentityHashMap<>();
    private final Map<SkyValueReference, ReadScopeOwner> readScopes = new IdentityHashMap<>();
    // One index entry per opted-in owned scope, never one per observed wrapper/restart. Ordinary
    // and legacy scoped references retain O(1) identity lookups even in a mixed working set.
    @Nullable private Map<SkyValueReference.ReadScopeIdentity, SkyValueReference> sharedReadScopes;
    private final Map<ReadScopeOwner, Boolean> closingScopes = new IdentityHashMap<>();
    @Nullable private PendingValuePublication publication;
    @Nullable private PendingCompletedValueRead completedValueRead;
    private boolean closing;
    private boolean closingLeaseCallbacks;
    private int activeCloseAttempts;

    ValueLeaseOwner(ValueLeaseRetirement retirement) {
      this.retirement = retirement;
    }

    @Nullable
    synchronized PendingValuePublication publication() {
      return publication;
    }

    @Nullable
    synchronized PendingCompletedValueRead completedValueRead() {
      return completedValueRead;
    }

    synchronized void setCompletedValueRead(PendingCompletedValueRead pending) {
      checkState(!closing && publication == null && completedValueRead == null);
      completedValueRead = pending;
      pending.cleanupChanged = () -> retirement.publicationChanged(this);
    }

    synchronized void finishCompletedValueRead(PendingCompletedValueRead pending) {
      checkState(!closing && completedValueRead == pending && pending.ready.isDone());
      completedValueRead = null;
    }

    synchronized void setPublication(PendingValuePublication publication) {
      checkState(!closing, "Lease generation is retiring");
      checkState(
          this.publication == null && completedValueRead == null,
          "Completed result continuation already pending");
      this.publication = publication;
      publication.cleanupChanged = () -> retirement.publicationChanged(this);
    }

    @Nullable
    synchronized SkyValueReference.Lease get(SkyValueReference reference) {
      return leases.get(ownedReference(reference));
    }

    // Caller holds this monitor. Certificates are pure immutable backend ownership identities.
    private SkyValueReference ownedReference(SkyValueReference reference) {
      var identity = reference.readScopeIdentity();
      checkState(
          identity == null || reference.usesReadScopes(),
          "Borrowed reference supplied a scoped identity");
      return identity == null || sharedReadScopes == null
          ? reference
          : sharedReadScopes.getOrDefault(identity, reference);
    }

    @Nullable
    SkyValueReference.ReadScope readScope(SkyValueReference reference) {
      if (!reference.usesReadScopes()) {
        return null;
      }
      ReadScopeOwner owner;
      boolean open;
      synchronized (this) {
        checkState(!closing, "Lease generation is retiring");
        reference = ownedReference(reference);
        owner = readScopes.get(reference);
        open = owner == null;
        if (open) {
          owner = new ReadScopeOwner(this::scopeChanged);
          readScopes.put(reference, owner);
          var identity = reference.readScopeIdentity();
          if (identity != null) {
            if (sharedReadScopes == null) {
              sharedReadScopes = new HashMap<>();
            }
            sharedReadScopes.put(identity, reference);
          }
        }
      }
      if (open) {
        try {
          owner.open(reference);
        } catch (RuntimeException | Error failure) {
          // A failed backend admission retains/retire its own partial work. Do not retain an
          // unadmitted certificate after ReadScopeOwner marked this opening terminal.
          synchronized (this) {
            if (readScopes.remove(reference, owner)) {
              removeSharedReadScope(reference);
            }
          }
          throw failure;
        }
      }
      return owner.scope();
    }

    private void scopeChanged() {
      synchronized (this) {
        closingScopes.keySet().removeIf(ReadScopeOwner::isTerminal);
      }
      retirement.publicationChanged(this);
    }

    synchronized void put(SkyValueReference reference, SkyValueReference.Lease lease) {
      checkState(!closing, "Lease generation is retiring");
      leases.put(ownedReference(reference), lease);
    }

    private void removeSharedReadScope(SkyValueReference reference) {
      if (sharedReadScopes == null
          || !sharedReadScopes.remove(reference.readScopeIdentity(), reference)) {
        return;
      }
      // Drop peak table capacity before closing the corresponding scope can refund its credits.
      sharedReadScopes = sharedReadScopes.isEmpty() ? null : new HashMap<>(sharedReadScopes);
    }

    void release(SkyValue value) {
      synchronized (this) {
        var iterator = leases.entrySet().iterator();
        while (iterator.hasNext()) {
          var entry = iterator.next();
          SkyValueReference.Lease lease = entry.getValue();
          if (lease.value() == value) {
            closingLeases.put(lease, Boolean.TRUE);
            ReadScopeOwner scope = readScopes.remove(entry.getKey());
            if (scope != null) {
              closingScopes.put(scope, Boolean.TRUE);
              removeSharedReadScope(entry.getKey());
            }
            iterator.remove();
          }
        }
      }
      // A close may trigger eviction or another callback. Remove every matching association
      // before any close, so a subsequent read can only acquire a fresh pin.
      closeResources(null);
    }

    void releaseLease(SkyValueReference.Lease lease) {
      synchronized (this) {
        closingLeases.put(lease, Boolean.TRUE);
      }
      closeResources(null);
    }

    @Override
    public void close() {
      PendingValuePublication pending;
      PendingCompletedValueRead pendingRead;
      synchronized (this) {
        closing = true;
        activeCloseAttempts++;
        pending = publication;
        pendingRead = completedValueRead;
        leases.values().forEach(lease -> closingLeases.put(lease, Boolean.TRUE));
        leases.clear();
        readScopes.values().forEach(scope -> closingScopes.put(scope, Boolean.TRUE));
        readScopes.clear();
        sharedReadScopes = null;
      }
      try {
        RuntimeException failure = null;
        if (pendingRead != null) {
          failure = appendCleanupFailure(failure, pendingRead.takeCleanupFailure());
          try {
            pendingRead.close();
          } catch (RuntimeException | Error e) {
            failure = appendCleanupFailure(failure, e);
          }
          failure = appendCleanupFailure(failure, pendingRead.takeCleanupFailure());
          synchronized (this) {
            if (pendingRead.isTerminal() && pendingRead.cleanupFailure() == null) {
              completedValueRead = null;
            }
          }
        }
        if (pending != null) {
          failure = appendCleanupFailure(failure, pending.takeCleanupFailure());
          try {
            pending.close();
          } catch (RuntimeException | Error e) {
            failure = appendCleanupFailure(failure, e);
          }
          failure = appendCleanupFailure(failure, pending.takeCleanupFailure());
          synchronized (this) {
            if (pending.isTerminal() && pending.cleanupFailure() == null) {
              publication = null;
            }
          }
        }
        closeResources(failure);
      } finally {
        synchronized (this) {
          activeCloseAttempts--;
        }
      }
    }

    private void closeResources(@Nullable RuntimeException failure) {
      try {
        closeLeases(failure);
      } catch (RuntimeException | Error error) {
        failure = appendCleanupFailure(null, error);
      }
      ArrayList<ReadScopeOwner> snapshot;
      synchronized (this) {
        snapshot = new ArrayList<>(closingScopes.keySet());
      }
      for (ReadScopeOwner scope : snapshot) {
        failure = appendCleanupFailure(failure, scope.takeCleanupFailure());
        scope.close();
        failure = appendCleanupFailure(failure, scope.takeCleanupFailure());
      }
      scopeChanged();
      if (failure != null) {
        throw failure;
      }
    }

    synchronized void addScopeCompletions(ArrayList<ListenableFuture<?>> pending) {
      for (ReadScopeOwner scope : closingScopes.keySet()) {
        pending.add(scope.completion());
      }
    }

    private void closeLeases(@Nullable RuntimeException failure) {
      ArrayList<SkyValueReference.Lease> snapshot;
      synchronized (this) {
        if (closingLeaseCallbacks) {
          if (failure != null) {
            throw failure;
          }
          return;
        }
        closingLeaseCallbacks = true;
        snapshot = new ArrayList<>(closingLeases.keySet());
      }
      try {
        // No arbitrary close callback runs under an owner monitor. Different owners can close
        // concurrently, and callbacks can coordinate without cross-owner lock inversion.
        for (SkyValueReference.Lease lease : snapshot) {
          try {
            lease.close();
            synchronized (this) {
              closingLeases.remove(lease);
            }
          } catch (RuntimeException | Error e) {
            failure = appendCleanupFailure(failure, e);
          }
        }
      } finally {
        synchronized (this) {
          closingLeaseCallbacks = false;
        }
      }
      if (failure != null) {
        throw failure;
      }
    }

    synchronized boolean isTerminal() {
      return closing
          && leases.isEmpty()
          && closingLeases.isEmpty()
          && readScopes.isEmpty()
          && closingScopes.isEmpty()
          && !closingLeaseCallbacks
          && activeCloseAttempts == 0
          && (completedValueRead == null
              || (completedValueRead.isTerminal() && completedValueRead.cleanupFailure() == null))
          && (publication == null
              || (publication.isTerminal() && publication.cleanupFailure() == null));
    }

    @Nullable
    synchronized Throwable publicationCleanupFailure() {
      Throwable readFailure =
          completedValueRead == null ? null : completedValueRead.cleanupFailure();
      if (readFailure != null) {
        return readFailure;
      }
      Throwable failure = publication == null ? null : publication.cleanupFailure();
      if (failure != null) {
        return failure;
      }
      for (ReadScopeOwner scope : closingScopes.keySet()) {
        if (scope.failure() != null) {
          return scope.failure();
        }
      }
      return null;
    }
  }

  /** A finished computation waiting for its typed result; it never owns the backend's I/O. */
  static final class PendingCompletedValueRead implements AutoCloseable {
    final SkyFunctionEnvironment environment;
    final NodeEntry entry;
    final Object entryIdentity;
    final SkyValueReference reference;
    final ListenableFuture<Void> ready;
    private boolean closed;
    private boolean cancelling;
    @Nullable private Throwable cleanupFailure;
    private volatile Runnable cleanupChanged = () -> {};

    PendingCompletedValueRead(
        SkyFunctionEnvironment environment,
        NodeEntry entry,
        SkyValueReference reference,
        ListenableFuture<Void> ready) {
      this.environment = environment;
      this.entry = entry;
      this.entryIdentity = checkNotNull(entry.getNodeIdentity(), "Null node incarnation identity");
      this.reference = reference;
      this.ready = ready;
      ready.addListener(() -> cleanupChanged.run(), MoreExecutors.directExecutor());
    }

    @Override
    public void close() {
      synchronized (this) {
        closed = true;
        if (cancelling || ready.isDone()) {
          return;
        }
        cancelling = true;
      }
      try {
        // Only the consumer's readiness view is cancelled. ReadScopeOwner retains physical
        // cleanup, including a backend which completes after this view has been cancelled.
        ready.cancel(/* mayInterruptIfRunning= */ true);
      } catch (RuntimeException | Error failure) {
        synchronized (this) {
          cleanupFailure = failure;
        }
        throw failure;
      } finally {
        synchronized (this) {
          cancelling = false;
        }
      }
    }

    synchronized boolean isTerminal() {
      return closed && !cancelling && ready.isDone();
    }

    @Nullable
    synchronized Throwable cleanupFailure() {
      return cleanupFailure;
    }

    @Nullable
    synchronized Throwable takeCleanupFailure() {
      Throwable result = cleanupFailure;
      cleanupFailure = null;
      return result;
    }
  }

  /**
   * Retiring generations only, retained by the memoizing evaluator across failed invocations. Every
   * member already owns admitted in-flight resources; failed starts cannot add members.
   */
  static final class ValueLeaseRetirement {
    private final Map<ValueLeaseOwner, Boolean> owners = new IdentityHashMap<>();
    @Nullable private Consumer<RuntimeException> failureReporter;

    synchronized void setFailureReporter(@Nullable Consumer<RuntimeException> reporter) {
      failureReporter = reporter;
    }

    synchronized void retain(ValueLeaseOwner owner) {
      owners.put(owner, Boolean.TRUE);
    }

    void closeOwner(ValueLeaseOwner owner) {
      retain(owner);
      try {
        owner.close();
      } finally {
        removeIfTerminal(owner);
      }
    }

    private void removeIfTerminal(ValueLeaseOwner owner) {
      if (owner.isTerminal()) {
        synchronized (this) {
          owners.remove(owner);
        }
      }
    }

    void publicationChanged(ValueLeaseOwner owner) {
      removeIfTerminal(owner);
      Throwable failure = owner.publicationCleanupFailure();
      if (failure == null) {
        return;
      }
      Consumer<RuntimeException> reporter;
      synchronized (this) {
        reporter = failureReporter;
      }
      if (reporter != null) {
        RuntimeException reported = appendCleanupFailure(null, failure);
        try {
          reporter.accept(reported);
        } catch (RuntimeException | Error deliveryFailure) {
          // A stopped executor cannot receive a late callback. Ownership and the original failure
          // remain in this registry and must be inspected before another evaluation is admitted.
          if (deliveryFailure != failure && deliveryFailure != reported) {
            failure.addSuppressed(deliveryFailure);
          }
        }
      }
    }

    void requestCleanup() {
      ArrayList<ValueLeaseOwner> snapshot;
      synchronized (this) {
        snapshot = new ArrayList<>(owners.keySet());
      }
      RuntimeException failure = null;
      for (ValueLeaseOwner owner : snapshot) {
        try {
          closeOwner(owner);
        } catch (RuntimeException | Error e) {
          failure = appendCleanupFailure(failure, e);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }

    /** Only the quiescent evaluator caller may await already admitted asynchronous read cleanup. */
    void awaitReadScopes(long timeout, TimeUnit unit) throws InterruptedException {
      ArrayList<ValueLeaseOwner> snapshot;
      synchronized (this) {
        snapshot = new ArrayList<>(owners.keySet());
      }
      ArrayList<ListenableFuture<?>> pending = new ArrayList<>();
      for (ValueLeaseOwner owner : snapshot) {
        owner.addScopeCompletions(pending);
      }
      if (pending.isEmpty()) {
        return;
      }
      // One aggregate deadline, never a timeout per owner. Cancelling this wait would not cancel
      // any underlying pin retirement; all ownership remains rooted here across failure/interrupt.
      try {
        Futures.whenAllSucceed(pending)
            .call(() -> null, MoreExecutors.directExecutor())
            .get(timeout, unit);
      } catch (ExecutionException | TimeoutException | CancellationException failure) {
        throw new IllegalStateException("Read-scope retirement did not complete", failure);
      }
    }

    void retryAll() {
      requestCleanup();
      synchronized (this) {
        if (!owners.isEmpty()) {
          throw new IllegalStateException("Unresolved value lease retirement: " + owners.size());
        }
      }
    }

    synchronized int pendingOwnersForTesting() {
      return owners.size();
    }
  }

  @Nullable
  static RuntimeException appendCleanupFailure(
      @Nullable RuntimeException aggregate, @Nullable Throwable failure) {
    if (failure == null) {
      return aggregate;
    }
    if (aggregate == null) {
      return new IllegalStateException("Value lease retirement failed", failure);
    }
    if (failure != aggregate && failure != aggregate.getCause()) {
      aggregate.addSuppressed(failure);
    }
    return aggregate;
  }

  /**
   * One suspended commit, owned by the existing in-flight lease generation, never compute state.
   */
  static final class PendingValuePublication implements AutoCloseable {
    final SkyFunctionEnvironment environment;
    final NodeEntry entry;
    final SkyValueReference original;
    final ListenableFuture<? extends ProcessableGraph.ValuePublication> ready;
    private boolean closed;
    private boolean cancellationAttempted;
    private boolean resultClosing;
    private boolean resultClosed;
    @Nullable private Throwable cleanupFailure;
    private volatile Runnable cleanupChanged = () -> {};

    PendingValuePublication(
        SkyFunctionEnvironment environment,
        NodeEntry entry,
        SkyValueReference original,
        ListenableFuture<? extends ProcessableGraph.ValuePublication> ready) {
      this.environment = environment;
      this.entry = entry;
      this.original = original;
      this.ready = ready;
      ready.addListener(this::closeResultIfAbandoned, MoreExecutors.directExecutor());
    }

    private void closeResultIfAbandoned() {
      synchronized (this) {
        if (!closed) {
          return;
        }
      }
      try {
        close();
      } catch (RuntimeException | Error failure) {
        // close records the failure before releasing its close-in-progress fence. It remains
        // visible even when a concurrent explicit retry succeeds before this listener returns.
      } finally {
        cleanupChanged.run();
      }
    }

    @Override
    public void close() {
      boolean cancel;
      synchronized (this) {
        closed = true;
        if (resultClosing || resultClosed) {
          return;
        }
        resultClosing = true;
        cancel = !cancellationAttempted;
        cancellationAttempted = true;
      }
      boolean terminal = false;
      try {
        if (cancel) {
          ready.cancel(/* mayInterruptIfRunning= */ true);
        }
        if (!ready.isDone()) {
          return;
        }
        ProcessableGraph.ValuePublication result = Futures.getDone(ready);
        if (result != null) {
          result.close();
        }
        terminal = true;
      } catch (ExecutionException | CancellationException ignored) {
        // Failed/cancelled preparation retains cleanup responsibility under the graph API.
        terminal = true;
      } catch (RuntimeException | Error failure) {
        synchronized (this) {
          cleanupFailure = failure;
        }
        throw failure;
      } finally {
        synchronized (this) {
          resultClosing = false;
          resultClosed = terminal;
        }
      }
    }

    synchronized boolean isTerminal() {
      return closed && resultClosed;
    }

    @Nullable
    synchronized Throwable cleanupFailure() {
      return cleanupFailure;
    }

    @Nullable
    synchronized Throwable takeCleanupFailure() {
      Throwable failure = cleanupFailure;
      cleanupFailure = null;
      return failure;
    }
  }

  /**
   * The visitor managing the thread pool. Used to enqueue parents when an entry is finished, and,
   * during testing, to block until an exception is thrown if a node builder requests that.
   * Initialized after construction to avoid the overhead of the caller's creating a threadpool in
   * cases where it is not needed.
   */
  private final Supplier<NodeEntryVisitor> visitorSupplier;

  /** * Returns a {@link Runnable} given a {@code key} to evaluate. */
  interface RunnableMaker {
    Runnable make(SkyKey key, boolean alreadyStarted);
  }

  public ParallelEvaluatorContext(
      QueryableGraph graph,
      Version graphVersion,
      Version minimalVersion,
      ImmutableMap<SkyFunctionName, SkyFunction> skyFunctions,
      ExtendedEventHandler reporter,
      EmittedEventState emittedEventState,
      InflightTrackingProgressReceiver progressReceiver,
      EventFilter storedEventFilter,
      ErrorInfoManager errorInfoManager,
      GraphInconsistencyReceiver graphInconsistencyReceiver,
      QuiescingExecutor executor,
      Supplier<NodeEntryVisitor> visitorSupplier,
      Cache<SkyKey, SkyKeyComputeState> stateCache,
      Predicate<SkyKey> keepGoing,
      ValueLeaseRetirement valueLeaseRetirement) {
    this.graph = graph;
    this.graphVersion = graphVersion;
    this.minimalVersion = minimalVersion;
    this.skyFunctions = skyFunctions;
    this.reporter = reporter;
    this.graphInconsistencyReceiver = graphInconsistencyReceiver;
    this.emittedEventState = emittedEventState;
    this.replayingNestedSetEventVisitor =
        new NestedSetVisitor<>(
            new NestedSetEventReceiver(reporter), emittedEventState.asVisitedState());
    this.progressReceiver = checkNotNull(progressReceiver);
    this.storedEventFilter = storedEventFilter;
    this.errorInfoManager = errorInfoManager;
    this.executor = executor;
    this.visitorSupplier = Suppliers.memoize(visitorSupplier);
    this.stateCache = stateCache;
    this.keepGoing = keepGoing;
    this.valueLeaseRetirement = valueLeaseRetirement;
    this.dfsScheduling =
        executor instanceof AbstractQueueVisitor queueVisitor
            && queueVisitor.ordersTasksByPriority();
    this.nodeDepths = this.dfsScheduling ? new ConcurrentHashMap<>() : null;
  }

  /**
   * Returns whether {@code key} is scheduled on a priority-ordered thread pool.
   *
   * <p>{@link #dfsScheduling} indicates whether the analysis pool orders tasks by priority, but a
   * {@link MultiThreadPoolsQuiescingExecutor} also routes execution-phase keys to a separate
   * non-priority pool ({@link ThreadPoolType#EXECUTION_PHASE}). Checking the target pool for {@code
   * key} avoids tracking graph depths and computing priority tiers for keys whose pool ignores task
   * priority.
   */
  boolean isDfsScheduled(SkyKey key) {
    if (!dfsScheduling) {
      return false;
    }
    if (executor instanceof MultiThreadPoolsQuiescingExecutor multiPoolExecutor) {
      return NodeEntryVisitor.selectThreadPoolType(multiPoolExecutor, key)
          != ThreadPoolType.EXECUTION_PHASE;
    }
    return true;
  }

  int getNodeDepth(SkyKey key) {
    return nodeDepths != null ? nodeDepths.getOrDefault(key, /* defaultValue= */ 0) : 0;
  }

  void recordChildDepth(SkyKey child, int candidateDepth) {
    if (nodeDepths != null
        && isDfsScheduled(child)
        && nodeDepths.getOrDefault(child, /* defaultValue= */ -1) < candidateDepth) {
      nodeDepths.merge(child, candidateDepth, Math::max);
    }
  }

  void clearNodeDepth(SkyKey key) {
    if (nodeDepths != null && isDfsScheduled(key)) {
      nodeDepths.remove(key);
    }
  }

  /**
   * Signals all parents that this node is finished.
   *
   * <p>Calling this method indicates that we are building this node after the main build aborted,
   * so skips signalling any parents that are already done (that can happen with cycles).
   */
  void signalParentsOnAbort(SkyKey skyKey, Set<SkyKey> parents, Version version)
      throws InterruptedException {
    NodeBatch batch = graph.getBatch(skyKey, Reason.SIGNAL_DEP, parents);
    for (SkyKey parent : parents) {
      NodeEntry entry = checkNotNull(batch.get(parent), parent);
      if (!entry.isDone()) { // In cycles, we can have parents that are already done.
        entry.signalDep(version, skyKey);
      }
    }
  }

  /** Signals all parents that this node is finished and enqueues any parents that are ready. */
  void signalParentsAndEnqueueIfReady(SkyKey skyKey, Set<SkyKey> parents, Version version)
      throws InterruptedException {
    NodeBatch batch = graph.getBatch(skyKey, Reason.SIGNAL_DEP, parents);
    for (SkyKey parent : parents) {
      NodeEntry entry = checkNotNull(batch.get(parent), parent);
      boolean evaluationRequired = signalDep(entry, parent, version, skyKey);
      if (!isInvocationCompletion(parent, skyKey)
          && (evaluationRequired || parent.supportsPartialReevaluation())) {
        getVisitor().enqueueEvaluation(parent, skyKey, /* alreadyStarted= */ true);
      }
    }
  }

  QueryableGraph getGraph() {
    return graph;
  }

  Version getGraphVersion() {
    return graphVersion;
  }

  Version getMinimalVersion() {
    return minimalVersion;
  }

  boolean keepGoing(SkyKey key) {
    return keepGoing.test(key);
  }

  NodeEntryVisitor getVisitor() {
    return visitorSupplier.get();
  }

  InflightTrackingProgressReceiver getProgressReceiver() {
    return progressReceiver;
  }

  GraphInconsistencyReceiver getGraphInconsistencyReceiver() {
    return graphInconsistencyReceiver;
  }

  EmittedEventState getEmittedEventState() {
    return emittedEventState;
  }

  NestedSetVisitor<Reportable> getReplayingNestedSetEventVisitor() {
    return replayingNestedSetEventVisitor;
  }

  ExtendedEventHandler getReporter() {
    return reporter;
  }

  ImmutableMap<SkyFunctionName, SkyFunction> getSkyFunctions() {
    return skyFunctions;
  }

  EventFilter getStoredEventFilter() {
    return storedEventFilter;
  }

  ErrorInfoManager getErrorInfoManager() {
    return errorInfoManager;
  }

  QuiescingExecutor getExecutor() {
    return executor;
  }

  Cache<SkyKey, SkyKeyComputeState> stateCache() {
    return stateCache;
  }

  ValueLeaseOwner valueLeases(SkyKey key) {
    return valueLeases.computeIfAbsent(key, unused -> new ValueLeaseOwner(valueLeaseRetirement));
  }

  void beginValueLeaseEvaluation() {
    valueLeaseRetirement.retryAll();
    valueLeaseRetirement.setFailureReporter(
        failure -> {
          getVisitor().preventNewEvaluations();
          getVisitor().noteCrash(failure);
          executor.execute(
              () -> {
                throw failure;
              });
        });
  }

  void endValueLeaseEvaluation() {
    valueLeaseRetirement.setFailureReporter(null);
  }

  void closeResultLease(SkyValueReference.Lease lease) {
    try {
      lease.close();
    } catch (RuntimeException | Error failure) {
      var owner = new ValueLeaseOwner(valueLeaseRetirement);
      owner.closing = true;
      owner.closingLeases.put(lease, Boolean.TRUE);
      valueLeaseRetirement.retain(owner);
      throw failure;
    }
  }

  ValueLeaseOwner newResultValueOwner() {
    return new ValueLeaseOwner(valueLeaseRetirement);
  }

  void closeResultValueOwner(ValueLeaseOwner owner) {
    valueLeaseRetirement.closeOwner(owner);
  }

  @Nullable
  ValueLeaseOwner existingValueLeases(SkyKey key) {
    return valueLeases.get(key);
  }

  /** Detaches only this generation before DONE publication can permit a later generation. */
  void detachValueLeases(SkyKey key, @Nullable ValueLeaseOwner owner) {
    if (owner != null) {
      synchronized (owner) {
        valueLeaseRetirement.retain(owner);
        valueLeases.remove(key, owner);
      }
    }
  }

  /** Generation validation, signal, and enqueue are atomic with respect to detach/reset. */
  void signalValuePublication(SkyKey key, NodeEntry entry, ValueLeaseOwner owner) {
    synchronized (owner) {
      if (valueLeases.get(key) == owner && entry.signalDep(entry.getVersion(), null)) {
        getVisitor().enqueueEvaluation(key, /* signalingDep= */ null, /* alreadyStarted= */ true);
      }
    }
  }

  /** Releases one evaluation generation after commit/reset or error bubbling. */
  void releaseValueLeases(SkyKey key, @Nullable ValueLeaseOwner owner) {
    detachValueLeases(key, owner);
    if (owner != null) {
      valueLeaseRetirement.closeOwner(owner);
    }
  }

  /** Releases unfinished generations after evaluator workers and error bubbling have stopped. */
  void releaseAllValueLeases() {
    valueLeases.forEach(this::detachValueLeases);
    valueLeaseRetirement.retryAll();
  }

  void releaseAllValueLeases(boolean awaitReadScopes) throws InterruptedException {
    valueLeases.forEach(this::detachValueLeases);
    if (awaitReadScopes) {
      valueLeaseRetirement.requestCleanup();
      valueLeaseRetirement.awaitReadScopes(30, TimeUnit.SECONDS);
    }
    valueLeaseRetirement.retryAll();
  }

  /** Receives the events from the NestedSet and delegates to the reporter. */
  private static final class NestedSetEventReceiver
      implements NestedSetVisitor.Receiver<Reportable> {
    private final ExtendedEventHandler reporter;

    NestedSetEventReceiver(ExtendedEventHandler reporter) {
      this.reporter = reporter;
    }

    @Override
    public void accept(Reportable event) {
      event.reportTo(reporter);
    }
  }
}
