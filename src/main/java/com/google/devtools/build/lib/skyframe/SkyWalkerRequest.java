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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.analysis.TopLevelArtifactContext;
import com.google.devtools.build.lib.cmdline.IgnoredSubdirectories;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.cmdline.SignedTargetPattern;
import com.google.devtools.build.lib.cmdline.SignedTargetPattern.Sign;
import com.google.devtools.build.lib.cmdline.TargetParsingException;
import com.google.devtools.build.lib.cmdline.TargetPattern;
import com.google.devtools.build.lib.collect.nestedset.ArtifactNestedSetKey;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.events.ExtendedEventHandler.Postable;
import com.google.devtools.build.lib.packages.BuildFileContainsErrorsException;
import com.google.devtools.build.lib.packages.NoSuchPackageException;
import com.google.devtools.build.lib.packages.NoSuchTargetException;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.Rule;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.packages.TargetUtils;
import com.google.devtools.build.lib.pkgcache.FilteringPolicies;
import com.google.devtools.build.lib.pkgcache.LoadingPhaseCompleteEvent;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent;
import com.google.devtools.build.lib.server.FailureDetails.TargetPatterns;
import com.google.devtools.build.lib.skyframe.BuildDriverKey.TestType;
import com.google.devtools.build.lib.skyframe.SkyWalkerDiscoveryCatalog.ClaimedVisit;
import com.google.devtools.build.lib.skyframe.SkyWalkerDiscoveryCatalog.EventRow;
import com.google.devtools.build.lib.skyframe.SkyWalkerDiscoveryCatalog.Visit;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.skyframe.InvocationControllerKey;
import com.google.devtools.build.skyframe.InvocationDependencyLedger;
import com.google.devtools.build.skyframe.PartialReevaluationMailbox;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunction.Environment.ClassToInstanceMapSkyKeyComputeState;
import com.google.devtools.build.skyframe.SkyFunctionException;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.WalkableGraph;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import javax.annotation.Nullable;

/**
 * A command-scoped root that discovers packages and builds admitted targets in one evaluation.
 *
 * <p>This first integration bounds admitted top-level roots, not the retained Skyframe graph. It
 * deliberately does not clear values or claim a total-heap bound. A request is never reused across
 * commands; ordinary Skyframe nodes below it retain their normal incremental semantics.
 */
public final class SkyWalkerRequest implements InvocationControllerKey {
  public static final SkyFunctionName NAME = SkyFunctionName.createNonHermetic("SKYWALKER_REQUEST");

  /**
   * A causal test/trace event. Subscribers must not make undeclared build inputs from this event.
   */
  public record ProgressEvent(String event, String subject, long sequence, long nanoTime)
      implements Postable {}

  private record EventCandidate(@Nullable EventRow row, boolean included) {}

  private record DeferredTarget(
      EventRow row, @Nullable BuildDriverKey key, @Nullable TestType testType) {}

  private enum CatalogWrite {
    SEED,
    CHILDREN,
    EVENTS,
    PACKAGE
  }

  /** Forwards command-scoped observations immediately, without waiting for action completion. */
  private record DiscoveryEvents(
      TargetParsingCompleteEvent parsing, LoadingPhaseCompleteEvent loading) implements Postable {
    @Override
    public void reportTo(ExtendedEventHandler handler) {
      handler.post(parsing);
      handler.post(loading);
    }
  }

  private enum Complete implements SkyValue {
    INSTANCE
  }

  private final ImmutableList<SignedTargetPattern> patterns;
  private final ImmutableList<String> rawPatterns;
  private final int targetWindow;
  private final boolean trace;
  private final boolean buildManualTests;
  private final boolean runTests;
  // Only compact classification is shared with parallel BuildDriver computations, never Target.
  private final ConcurrentMap<Label, TestType> testTypes = new ConcurrentHashMap<>();
  @Nullable private Function<Target, TestType> testClassifier;
  private final UUID invocationId = UUID.randomUUID();
  private final String invocation = invocationId.toString();
  private final Set<PackageIdentifier> ignoredPatternRoots = new HashSet<>();
  private final BitSet matchedRecursivePatterns = new BitSet();
  private ImmutableList<Root> packageRoots = ImmutableList.of();
  private ImmutableList<Root> orderedPackageRoots = ImmutableList.of();
  private int seedPattern;
  private int seedRoot;
  private long seedSequence;
  @Nullable private ListenableFuture<ClaimedVisit> nextVisit;
  @Nullable private ListenableFuture<Void> catalogWrite;
  @Nullable private CatalogWrite catalogWriteKind;
  @Nullable private ListenableFuture<SkyWalkerDiscoveryCatalog.DiscoveryEvents> discoveryEvents;
  private boolean currentPackageAlreadyLoaded;
  @Nullable private Visit expandingDirectory;
  @Nullable private SkyWalkerDirectoryFunction.Value directoryListing;
  private int directoryChild;
  @Nullable private PackageIdentifier currentPackageId;
  private final ArrayList<EventRow> eventPage = new ArrayList<>();
  private int eventPageBytes;
  @Nullable private DeferredTarget deferredTarget;
  private int catalogPageRows;
  private int catalogPageBytes;
  private int peakCatalogPageRows;
  private int peakCatalogPageBytes;
  @Nullable private SkyWalkerRequestStore store;
  @Nullable private BuildDriverKey admitting;
  @Nullable private ListenableFuture<Boolean> admission;
  private int admissionPageRows;
  private int admissionPageBytes;
  private long requestedCount;
  private ImmutableList<SkyKey> workspaceStatusKeys = ImmutableList.of();
  // Separately handed to the command lifecycle; it must not capture the traversal root.
  private final ResultTargets resultTargets = new ResultTargets();
  private final Set<BuildDriverKey> pending = new LinkedHashSet<>();
  // Discovery bookkeeping lives in the invocation catalog. Native observer/result interfaces
  // still materialize eager immutable collections at handoff. One directory listing and one
  // current package remain native, potentially large owners; this is not a whole-heap bound.
  private IgnoredSubdirectories ignoredSubdirectories = IgnoredSubdirectories.EMPTY;
  @Nullable private Iterator<Target> packageTargets;
  // Kept only while the cursor owns actual Targets across request restarts.
  @Nullable private PackageValue currentPackageValue;
  @Nullable private Visit currentVisit;
  private boolean initialized;
  private boolean discoveryFinished;
  private boolean completionEventPosted;
  private long sequence;
  private BuildConfigurationKey configurationKey;
  private TopLevelArtifactContext artifactContext;
  private boolean skipIncompatibleExplicitTargets;
  private boolean extraActionTopLevelOnly;

  public SkyWalkerRequest(
      List<String> rawPatterns,
      PathFragment offset,
      int targetWindow,
      boolean trace,
      boolean buildManualTests)
      throws TargetParsingException {
    this(rawPatterns, offset, targetWindow, trace, buildManualTests, /* runTests= */ false);
  }

  public SkyWalkerRequest(
      List<String> rawPatterns,
      PathFragment offset,
      int targetWindow,
      boolean trace,
      boolean buildManualTests,
      boolean runTests)
      throws TargetParsingException {
    if (targetWindow < 1) {
      throw new IllegalArgumentException("SkyWalker target window must be positive");
    }
    this.targetWindow = targetWindow;
    this.trace = trace;
    this.buildManualTests = buildManualTests;
    this.runTests = runTests;
    this.rawPatterns = ImmutableList.copyOf(rawPatterns);
    // Root patterns are restricted to the main repository; dependency loading still uses Bazel's
    // normal repository mapping and Bzlmod machinery.
    TargetPattern.Parser parser = TargetPattern.mainRepoParser(offset);
    ImmutableList.Builder<SignedTargetPattern> parsed = ImmutableList.builder();
    for (String raw : rawPatterns) {
      SignedTargetPattern signed = SignedTargetPattern.parse(raw, parser);
      TargetPattern pattern = signed.pattern();
      if (runTests
          && (pattern.getType() != TargetPattern.Type.SINGLE_TARGET
              || signed.sign() != Sign.POSITIVE)) {
        throw new IllegalArgumentException(
            "SkyWalker test currently accepts positive explicit test labels only: " + raw);
      }
      if (!pattern.getRepository().isMain()
          || (pattern.getType() != TargetPattern.Type.SINGLE_TARGET
              && pattern.getType() != TargetPattern.Type.TARGETS_BELOW_DIRECTORY)
          || (signed.sign() == Sign.NEGATIVE
              && pattern.getType() != TargetPattern.Type.TARGETS_BELOW_DIRECTORY)) {
        throw new IllegalArgumentException(
            "SkyWalker currently accepts main-repository explicit labels and recursive patterns"
                + " with recursive exclusions only: "
                + raw);
      }
      parsed.add(signed);
    }
    this.patterns = parsed.build();
  }

  @Override
  public SkyFunctionName functionName() {
    return NAME;
  }

  @Override
  public UUID invocationId() {
    return invocationId;
  }

  @Override
  public InvocationDependencyLedger completionLedger() {
    return java.util.Objects.requireNonNull(store, "Invocation was not prepared");
  }

  @Override
  public int maxPendingCompletions() {
    return targetWindow;
  }

  @Override
  public boolean isCompletionOnlyDependency(SkyKey child) {
    return child instanceof BuildDriverKey;
  }

  @Override
  public boolean allowsRewind(SkyKey key) {
    // Native lost-input repair only rewinds actions and their artifact/aggregate paths. Keep
    // loading, analysis, target/test/aspect-completion rewinds, and this request's retained
    // ordinary
    // dependencies outside that capability. Workspace-status recovery is excluded because those
    // actions are direct request deps; extra-action recovery is also outside this finite slice.
    // prepareInvocation fixes their identities before evaluator admission; the predicate remains
    // immutable throughout evaluation. BuildTool rejects extra-action listeners before admission.
    return store != null
        && !workspaceStatusKeys.contains(key)
        && (key instanceof ActionLookupData
            || key instanceof ArtifactNestedSetKey
            || key instanceof DerivedArtifact);
  }

  /** Called before evaluator admission; opening the catalog itself is asynchronous. */
  void prepareInvocation(java.nio.file.Path directory, Iterable<SkyKey> statusKeys) {
    if (store != null) {
      throw new IllegalStateException("SkyWalker invocation cannot be reused");
    }
    workspaceStatusKeys = ImmutableList.copyOf(statusKeys);
    store =
        new SkyWalkerRequestStore(
            invocationId,
            directory.resolve(invocation + ".sqlite"),
            configurationKey,
            artifactContext,
            skipIncompatibleExplicitTargets,
            extraActionTopLevelOnly,
            targetWindow);
    resultTargets.ownStore(store);
  }

  @Override
  public boolean skipsBatchPrefetch() {
    // The cursor resumes without rereading completed prefixes. Skyframe still gathers dependency
    // metadata once on completion; this does not bound retained graph memory.
    return true;
  }

  @Override
  public boolean supportsPartialReevaluation() {
    return true;
  }

  @Override
  public boolean valueIsShareable() {
    return false;
  }

  public void configure(
      BuildConfigurationKey configurationKey,
      TopLevelArtifactContext artifactContext,
      boolean skipIncompatibleExplicitTargets,
      boolean extraActionTopLevelOnly) {
    this.configurationKey = configurationKey;
    this.artifactContext = artifactContext;
    this.skipIncompatibleExplicitTargets = skipIncompatibleExplicitTargets;
    this.extraActionTopLevelOnly = extraActionTopLevelOnly;
  }

  public TargetPatternPhaseValue loadingResult() throws InterruptedException {
    ImmutableSet<Label> labels =
        requestedKeys().stream()
            .map(k -> k.getActionLookupKey().getLabel())
            .collect(ImmutableSet.toImmutableSet());
    return new TargetPatternPhaseValue(labels, runTests ? labels : null, labels, false, false);
  }

  void configureTestClassifier(Function<Target, TestType> testClassifier) {
    this.testClassifier = testClassifier;
  }

  TestType testType(Label label) {
    return testTypes.getOrDefault(label, TestType.NOT_TEST);
  }

  public ImmutableSet<BuildDriverKey> requestedKeys() throws InterruptedException {
    // Existing native final-result consumers materialize this set after evaluation. Traversal
    // never calls it and keeps no completed-key collection in the request.
    return store == null ? ImmutableSet.of() : ImmutableSet.copyOf(store.requestedKeys());
  }

  public ImmutableList<ConfiguredTargetKey> configuredTargetKeys() throws InterruptedException {
    return requestedKeys().stream()
        .map(k -> (ConfiguredTargetKey) k.getActionLookupKey())
        .collect(ImmutableList.toImmutableList());
  }

  public ImmutableMap<Label, Target> targets(WalkableGraph graph) throws InterruptedException {
    return resultTargets.load(requestedKeys(), graph);
  }

  public long requestedCountForTesting() {
    return requestedCount;
  }

  public int pendingCountForTesting() {
    return pending.size();
  }

  /** Encoded catalog pages only; native package/listing and final observer owners are separate. */
  public record CatalogResidency(
      int pendingPageRows,
      int pendingPageBytes,
      int bufferedEventRows,
      int bufferedEventBytes,
      int deferredEvents,
      int peakPageRows,
      int peakPageBytes,
      int nativeDirectoryChildren) {}

  public CatalogResidency catalogResidencyForTesting() {
    return new CatalogResidency(
        catalogPageRows + admissionPageRows,
        catalogPageBytes + admissionPageBytes,
        eventPage.size(),
        eventPageBytes,
        deferredTarget == null ? 0 : 1,
        peakCatalogPageRows,
        peakCatalogPageBytes,
        directoryListing == null ? 0 : directoryListing.children().size());
  }

  public boolean receiptStoreClosedForTesting() {
    return store != null && store.isClosedForTesting();
  }

  ResultTargets resultTargets() {
    return resultTargets;
  }

  /**
   * Owns top-level package and configured-target leases through the final command observers,
   * independently of the request graph node. Actual Targets, ConfiguredTargets and providers escape
   * into native analysis results. Their leases cannot end when the traversal root is deleted or the
   * graph is reset during command cleanup.
   *
   * <p>Acquisition is a synchronous, interruptible post-evaluation handoff. It does not change
   * native SkyFunction hydration. Extensions retaining Targets after command completion remain
   * outside this owner's accounting; closing the owner is not proof those arbitrary aliases were
   * reclaimed.
   */
  public static final class ResultTargets implements AutoCloseable {
    private final List<SkyValueReference.Lease> leases = new ArrayList<>();
    @Nullable private ImmutableMap<Label, Target> targets;
    private boolean loading;
    private int resultHandoffs;
    private boolean closing;
    private boolean closed;
    private boolean cleanupInProgress;
    private boolean storeClosed;
    @Nullable private SkyWalkerRequestStore store;

    private void ownStore(SkyWalkerRequestStore store) {
      synchronized (this) {
        if (!closing && this.store == null) {
          this.store = store;
          return;
        }
      }
      store.close();
      throw new IllegalStateException("Result owner cannot acquire invocation receipts");
    }

    /**
     * Retains the exact build-driver generation while final collections own its target/providers.
     * This deliberately does not claim a bound for those existing eager result collections.
     */
    SkyValue acquireResultValue(BuildDriverValue result) throws InterruptedException {
      return java.util.Objects.requireNonNull(
          acquireResultValue(result::acquireWrappedValueForResult));
    }

    /**
     * Keeps configuration and other graph-backed result values alive with their final consumers.
     */
    @Nullable
    SkyValue acquireResultValue(SkyKey key, WalkableGraph graph) throws InterruptedException {
      return acquireResultValue(() -> graph.acquireValue(key));
    }

    @FunctionalInterface
    private interface ResultAcquisition {
      @Nullable
      SkyValueReference.Lease acquire() throws InterruptedException;
    }

    @Nullable
    private SkyValue acquireResultValue(ResultAcquisition acquisition) throws InterruptedException {
      synchronized (this) {
        if (closing) {
          throw new IllegalStateException("SkyWalker result targets outlived their command");
        }
        resultHandoffs++;
      }
      boolean complete = false;
      Throwable primary = null;
      try {
        SkyValueReference.Lease lease = acquisition.acquire();
        synchronized (this) {
          // Transfer a raced acquisition before refusing publication, so cleanup can retry it.
          if (lease != null) {
            leases.add(lease);
          }
          if (closing) {
            throw new IllegalStateException("SkyWalker result targets outlived their command");
          }
        }
        SkyValue value = lease == null ? null : lease.value();
        synchronized (this) {
          if (closing) {
            throw new IllegalStateException("SkyWalker result targets outlived their command");
          }
          complete = true;
        }
        return value;
      } catch (InterruptedException | RuntimeException | Error failure) {
        primary = failure;
        throw failure;
      } finally {
        boolean retire;
        synchronized (this) {
          resultHandoffs--;
          closing |= !complete;
          retire = closing;
        }
        if (retire) {
          try {
            close();
          } catch (RuntimeException | Error cleanupFailure) {
            if (primary == null) {
              throw cleanupFailure;
            }
            if (primary != cleanupFailure) {
              primary.addSuppressed(cleanupFailure);
            }
          }
        }
      }
    }

    private ImmutableMap<Label, Target> load(
        Iterable<BuildDriverKey> requested, WalkableGraph graph) throws InterruptedException {
      synchronized (this) {
        if (closing || loading) {
          throw new IllegalStateException("SkyWalker result target handoff is not available");
        }
        if (targets != null) {
          return targets;
        }
        loading = true;
      }
      var packages = new LinkedHashMap<PackageIdentifier, PackageValue>();
      ImmutableMap.Builder<Label, Target> result = ImmutableMap.builder();
      boolean complete = false;
      Throwable primaryFailure = null;
      try {
        for (BuildDriverKey key : requested) {
          Label label = key.getActionLookupKey().getLabel();
          PackageIdentifier packageId = label.getPackageIdentifier();
          if (!packages.containsKey(packageId)) {
            SkyValueReference.Lease lease = graph.acquireValue(packageId);
            if (lease == null) {
              packages.put(packageId, null);
            } else {
              synchronized (this) {
                // Transfer even a late acquisition to this owner before rejecting a closing
                // handoff. The load's finally block or a later lifecycle retry will retire it.
                leases.add(lease);
                if (closing) {
                  throw new IllegalStateException(
                      "SkyWalker result targets outlived their command");
                }
              }
              packages.put(packageId, (PackageValue) lease.value());
            }
          }
          PackageValue value = packages.get(packageId);
          if (value != null) {
            try {
              result.put(label, value.getPackage().getTarget(label.getName()));
            } catch (NoSuchTargetException e) {
              throw new IllegalStateException(
                  "Previously admitted target disappeared: " + label, e);
            }
          }
        }
        ImmutableMap<Label, Target> loaded = result.buildOrThrow();
        synchronized (this) {
          if (closing) {
            throw new IllegalStateException("SkyWalker result targets outlived their command");
          }
          targets = loaded;
          complete = true;
        }
        return loaded;
      } catch (InterruptedException | RuntimeException | Error failure) {
        primaryFailure = failure;
        throw failure;
      } finally {
        boolean retire;
        synchronized (this) {
          loading = false;
          closing |= !complete;
          retire = closing;
        }
        if (retire) {
          try {
            close();
          } catch (RuntimeException | Error cleanupFailure) {
            if (primaryFailure == null) {
              throw cleanupFailure;
            }
            if (primaryFailure != cleanupFailure) {
              primaryFailure.addSuppressed(cleanupFailure);
            }
          }
        }
      }
    }

    public synchronized ImmutableMap<Label, Target> targetsForTesting() {
      return java.util.Objects.requireNonNull(targets);
    }

    synchronized boolean isClosed() {
      return closed;
    }

    synchronized boolean isClosing() {
      return closing;
    }

    public boolean isClosedForTesting() {
      return isClosed();
    }

    @Override
    public void close() {
      List<SkyValueReference.Lease> owned;
      SkyWalkerRequestStore ownedStore;
      synchronized (this) {
        if (closed || cleanupInProgress) {
          return;
        }
        closing = true;
        targets = null;
        if (loading || resultHandoffs != 0) {
          // The handoff may still be reading a pinned package or acquiring its next pin. Its
          // finally block retires everything after that use ends, including late acquisitions.
          return;
        }
        cleanupInProgress = true;
        owned = List.copyOf(leases);
        ownedStore = storeClosed ? null : store;
      }
      Throwable failure = null;
      try {
        for (int i = 0; i < owned.size(); i++) {
          SkyValueReference.Lease lease = owned.get(i);
          try {
            // No arbitrary lease callback runs under this owner's monitor. A reentrant or
            // concurrent close cannot close the same pin while this attempt is still active.
            lease.close();
            synchronized (this) {
              // Loading has ended and cannot restart. Compact successful slots once at the end,
              // avoiding quadratic shifts for commands with many result packages.
              leases.set(i, null);
            }
          } catch (RuntimeException | Error e) {
            failure = appendCleanupFailure(failure, e);
          }
        }
        if (ownedStore != null) {
          try {
            ownedStore.close();
            synchronized (this) {
              storeClosed = true;
            }
          } catch (RuntimeException | Error e) {
            failure = appendCleanupFailure(failure, e);
          }
        }
      } finally {
        synchronized (this) {
          leases.removeIf(java.util.Objects::isNull);
          cleanupInProgress = false;
          // A throwing close cannot prove that a pin was released. Keep only those ambiguous
          // leases for a later idempotent retry, even if receipt storage already retired.
          closed =
              !loading && resultHandoffs == 0 && leases.isEmpty() && (store == null || storeClosed);
        }
      }
      if (failure instanceof RuntimeException e) {
        throw e;
      }
      if (failure instanceof Error e) {
        throw e;
      }
    }

    private static Throwable appendCleanupFailure(@Nullable Throwable failure, Throwable next) {
      if (failure == null) {
        return next;
      }
      if (failure != next) {
        failure.addSuppressed(next);
      }
      return failure;
    }
  }

  @Nullable
  SkyValue compute(SkyFunction.Environment env) throws SkyFunctionException, InterruptedException {
    SkyWalkerRequestStore receipts = java.util.Objects.requireNonNull(store);
    if (!receipts.ready().isDone()) {
      env.dependOnFuture(receipts.ready());
      if (!receipts.ready().isDone()) {
        return null;
      }
    }
    completedOperation(receipts.ready());
    if (initialized && env.getTemporaryDirectDeps().isEmpty()) {
      // A full evaluator rewind invalidates dependency edges as well as the evictable mailbox.
      // The initial controller cannot restore its advanced cursor from durable completion state.
      // Fail closed rather than publish a success whose dependency closure has been discarded.
      throw failure("SkyWalker request rewind is not supported by this prototype");
    }
    var mail =
        PartialReevaluationMailbox.from(env.getState(ClassToInstanceMapSkyKeyComputeState::new))
            .getMail();
    PrecomputedValue.BUILD_ID.get(env);
    boolean workspaceStatusReady = true;
    for (SkyKey statusKey : workspaceStatusKeys) {
      // Workspace-status actions remain demanded even when no target needs their artifacts.
      // Their ordinary semantic dependencies are never retired and do not gate discovery.
      workspaceStatusReady &= env.getValue(statusKey) != null;
    }
    if (!initialized) {
      PathPackageLocator locator = PrecomputedValue.PATH_PACKAGE_LOCATOR.get(env);
      if (locator == null) {
        return null;
      }
      orderedPackageRoots = ImmutableList.copyOf(locator.getPathEntries());
      packageRoots =
          orderedPackageRoots.stream().distinct().collect(ImmutableList.toImmutableList());
      IgnoredSubdirectoriesValue ignored = null;
      if (patterns.stream()
          .anyMatch(p -> p.pattern().getType() == TargetPattern.Type.TARGETS_BELOW_DIRECTORY)) {
        ignored = (IgnoredSubdirectoriesValue) env.getValue(IgnoredSubdirectoriesValue.key());
        if (ignored == null) {
          return null;
        }
        ignoredSubdirectories = ignored.asIgnoredSubdirectories();
      }
      for (SignedTargetPattern signed : patterns) {
        TargetPattern pattern = signed.pattern();
        if (pattern.getType() != TargetPattern.Type.SINGLE_TARGET) {
          if (ignored
              .asIgnoredSubdirectories()
              .matchingEntryForTraversal(pattern.getDirectory().getPackageFragment())) {
            ignoredPatternRoots.add(pattern.getDirectory());
            env.getListener()
                .handle(
                    Event.warn(
                        "Pattern '"
                            + pattern.getOriginalPattern()
                            + "' was filtered out by an ignored directory"));
            continue;
          }
        }
      }
      initialized = true;
      progress(env, "request_started", "target_window=" + targetWindow);
    }

    if (admission != null && !finishAdmission(env)) {
      return null;
    }
    if (catalogWrite != null && !finishCatalogWrite(env)) {
      return null;
    }

    // Only read signaled drivers during a normal resume. Reading unfinished drivers would set
    // valuesMissing and repeatedly poll the entire active window. On mailbox reset/error bubbling,
    // reconcile the bounded active set so a lost notification cannot strand a request.
    List<BuildDriverKey> signaled = new ArrayList<>();
    if (mail.kind() == PartialReevaluationMailbox.Kind.FRESHLY_INITIALIZED
        || env.inErrorBubbling()
        || (mail.kind() == PartialReevaluationMailbox.Kind.CAUSES && mail.causes().other())) {
      signaled.addAll(pending);
    } else if (mail.kind() == PartialReevaluationMailbox.Kind.CAUSES) {
      for (SkyKey key : mail.causes().signaledDeps()) {
        if (key instanceof BuildDriverKey driver && pending.contains(driver)) {
          signaled.add(driver);
        }
      }
    }
    for (BuildDriverKey key : signaled) {
      if (env.requestInvocationCompletion(key) && pending.remove(key)) {
        testTypes.remove(key.getActionLookupKey().getLabel());
        progress(env, "target_completed", key.getActionLookupKey().getLabel().toString());
      }
    }
    if (env.inErrorBubbling()) {
      return null;
    }

    while (true) {
      if (packageTargets != null && !packageTargets.hasNext() && deferredTarget == null) {
        if (!finishCurrentPackage(env)) {
          return null;
        }
      }
      if (pending.size() == targetWindow) {
        return null;
      }
      if (discoveryFinished) {
        if (!pending.isEmpty() || !workspaceStatusReady || env.valuesMissing()) {
          return null;
        }
        if (!completionEventPosted) {
          completionEventPosted = true;
          progress(env, "request_completed", "targets=" + requestedCount);
        }
        return Complete.INSTANCE;
      }
      if (packageTargets != null) {
        boolean admissionReady = admitPackageTargets(env);
        if (!admissionReady) {
          return null;
        }
        if (!packageTargets.hasNext()) {
          if (!finishCurrentPackage(env)) {
            return null;
          }
        }
        if (pending.size() == targetWindow) {
          continue;
        }
      }
      if (currentVisit == null && expandingDirectory != null) {
        if (!writeDirectoryPage(env)) {
          return null;
        }
        continue;
      }
      if (currentVisit == null) {
        if (nextVisit == null) {
          nextVisit = receipts.nextVisit();
        }
        if (!operationReady(nextVisit, env)) {
          return null;
        }
        ClaimedVisit claimed = completedOperation(nextVisit);
        nextVisit = null;
        if (claimed == null) {
          Visit seed = nextSeed();
          if (seed != null) {
            beginCatalogWrite(
                CatalogWrite.SEED,
                receipts.enqueueVisits(ImmutableList.of(seed), null),
                1,
                visitBytes(seed));
            if (!finishCatalogWrite(env)) {
              return null;
            }
            continue;
          }
          if (!discoveryFinished) {
            validateRecursivePackageMatches();
            RepositoryMappingValue mapping =
                (RepositoryMappingValue)
                    env.getValue(RepositoryMappingValue.key(RepositoryName.MAIN));
            if (mapping == null) {
              return null;
            }
            if (discoveryEvents == null) {
              discoveryEvents = receipts.discoveryEvents(rawPatterns, mapping.repositoryMapping());
            }
            if (!operationReady(discoveryEvents, env)) {
              return null;
            }
            var events = completedOperation(discoveryEvents);
            discoveryEvents = null;
            env.getListener().post(new DiscoveryEvents(events.parsing(), events.loading()));
            discoveryFinished = true;
            progress(env, "discovery_completed", "targets=" + requestedCount);
          }
          if (!pending.isEmpty() || !workspaceStatusReady || env.valuesMissing()) {
            return null;
          }
          if (!completionEventPosted) {
            completionEventPosted = true;
            progress(env, "request_completed", "targets=" + requestedCount);
          }
          return Complete.INSTANCE;
        }
        currentVisit = claimed.visit();
        currentPackageAlreadyLoaded = claimed.packageLoaded();
        progress(env, "before_directory", currentVisit.fragment());
      }
      Visit visit = currentVisit;
      if (visit.recursive()) {
        if (expandingDirectory == null) {
          SkyWalkerDirectoryFunction.Value directory =
              (SkyWalkerDirectoryFunction.Value)
                  env.getValue(new SkyWalkerDirectoryFunction.Key(rootedPath(visit)));
          if (directory == null) {
            return null;
          }
          progress(env, "directory_listed", visit.fragment());
          expandingDirectory = visit;
          directoryListing = directory;
          directoryChild = 0;
          if (!directory.packageExists()) {
            currentVisit = null;
            continue;
          }
        }
      }
      if (currentPackageAlreadyLoaded) {
        currentVisit = null;
        continue;
      }
      if (!loadPackageTargets(env, visit)) {
        return null;
      }
    }
  }

  private static boolean operationReady(ListenableFuture<?> future, SkyFunction.Environment env) {
    if (!future.isDone()) {
      env.dependOnFuture(future);
    }
    return future.isDone();
  }

  private static PackageIdentifier packageId(Visit visit) {
    return PackageIdentifier.createInMainRepo(PathFragment.create(visit.fragment()));
  }

  private RootedPath rootedPath(Visit visit) throws InvocationDependencyLedger.Failure {
    if (visit.root() < 0 || visit.root() >= packageRoots.size()) {
      throw new InvocationDependencyLedger.Failure(
          "SkyWalker invocation catalog failed", new IOException("Unknown package-root identity"));
    }
    return RootedPath.toRootedPath(
        packageRoots.get(visit.root()), PathFragment.create(visit.fragment()));
  }

  @Nullable
  private Visit nextSeed() throws InvocationDependencyLedger.Failure {
    while (seedPattern < patterns.size()) {
      TargetPattern pattern = patterns.get(seedPattern).pattern();
      int root = -1;
      if (pattern.getType() == TargetPattern.Type.SINGLE_TARGET) {
        seedPattern++;
      } else {
        if (ignoredPatternRoots.contains(pattern.getDirectory())
            || seedRoot == orderedPackageRoots.size()) {
          seedPattern++;
          seedRoot = 0;
          continue;
        }
        root = packageRoots.indexOf(orderedPackageRoots.get(seedRoot++));
      }
      try {
        return SkyWalkerDiscoveryCatalog.seed(
            seedSequence++, root, pattern.getDirectory().getPackageFragment());
      } catch (IOException e) {
        throw new InvocationDependencyLedger.Failure("SkyWalker invocation catalog failed", e);
      }
    }
    return null;
  }

  private static int visitBytes(Visit visit) throws InvocationDependencyLedger.Failure {
    try {
      return visit.encodedBytes();
    } catch (IOException e) {
      throw new InvocationDependencyLedger.Failure("SkyWalker invocation catalog failed", e);
    }
  }

  private void beginCatalogWrite(
      CatalogWrite kind, ListenableFuture<Void> write, int rows, int bytes) {
    if (catalogWrite != null) {
      throw new IllegalStateException("Discovery already has an outstanding catalog write");
    }
    catalogWriteKind = kind;
    catalogWrite = write;
    catalogPageRows = rows;
    catalogPageBytes = bytes;
    peakCatalogPageRows = Math.max(peakCatalogPageRows, rows);
    peakCatalogPageBytes = Math.max(peakCatalogPageBytes, bytes);
  }

  private boolean finishCatalogWrite(SkyFunction.Environment env)
      throws InvocationDependencyLedger.Failure {
    if (!operationReady(java.util.Objects.requireNonNull(catalogWrite), env)) {
      return false;
    }
    completedOperation(catalogWrite);
    CatalogWrite kind = catalogWriteKind;
    catalogWrite = null;
    catalogWriteKind = null;
    catalogPageRows = 0;
    catalogPageBytes = 0;
    if (kind == CatalogWrite.PACKAGE) {
      releasePackageTargets(env);
    } else if (kind == CatalogWrite.CHILDREN
        && directoryChild == directoryListing.children().size()) {
      var exhausted = directoryListing;
      directoryListing = null;
      expandingDirectory = null;
      env.releaseValue(exhausted);
    }
    return true;
  }

  private boolean finishCurrentPackage(SkyFunction.Environment env)
      throws InvocationDependencyLedger.Failure {
    int rows = eventPage.size();
    int bytes = eventPageBytes;
    beginCatalogWrite(
        CatalogWrite.PACKAGE,
        java.util.Objects.requireNonNull(store)
            .finishPackage(currentPackageId.getPackageFragment().getPathString(), takeEventPage()),
        rows,
        bytes);
    return finishCatalogWrite(env);
  }

  private boolean writeDirectoryPage(SkyFunction.Environment env)
      throws InvocationDependencyLedger.Failure {
    Visit parent = java.util.Objects.requireNonNull(expandingDirectory);
    var children = java.util.Objects.requireNonNull(directoryListing).children();
    var page = ImmutableList.<Visit>builder();
    int bytes = 0;
    int rows = 0;
    while (directoryChild < children.size() && rows < SkyWalkerDiscoveryCatalog.MAX_PAGE_ROWS) {
      RootedPath child = children.get(directoryChild);
      if (!child.getRoot().equals(packageRoots.get(parent.root()))) {
        throw new InvocationDependencyLedger.Failure(
            "SkyWalker invocation catalog failed",
            new IOException("Discovery child changed package root"));
      }
      Visit visit;
      try {
        visit = SkyWalkerDiscoveryCatalog.child(parent, child.getRootRelativePath());
      } catch (IOException e) {
        throw new InvocationDependencyLedger.Failure("SkyWalker invocation catalog failed", e);
      }
      int encoded = visitBytes(visit);
      if (bytes + encoded > SkyWalkerDiscoveryCatalog.MAX_PAGE_BYTES) {
        break;
      }
      page.add(visit);
      rows++;
      bytes += encoded;
      directoryChild++;
    }
    beginCatalogWrite(
        CatalogWrite.CHILDREN,
        java.util.Objects.requireNonNull(store)
            .enqueueVisits(page.build(), directoryChild == children.size() ? parent : null),
        rows,
        bytes);
    return finishCatalogWrite(env);
  }

  private ImmutableList<EventRow> takeEventPage() {
    ImmutableList<EventRow> page = ImmutableList.copyOf(eventPage);
    eventPage.clear();
    eventPageBytes = 0;
    return page;
  }

  private boolean loadPackageTargets(SkyFunction.Environment env, Visit visit)
      throws RequestException, InterruptedException {
    PackageIdentifier packageId = packageId(visit);
    PackageValue packageValue;
    try {
      packageValue = (PackageValue) env.getValueOrThrow(packageId, NoSuchPackageException.class);
    } catch (NoSuchPackageException e) {
      throw new RequestException(e);
    }
    if (packageValue == null) {
      return false;
    }
    Package pkg = packageValue.getPackage();
    if (pkg.containsErrors()) {
      // Use Bazel's package-error node so fail-fast propagation retains the same detailed cause.
      try {
        env.getValueOrThrow(
            PackageErrorFunction.key(packageId), BuildFileContainsErrorsException.class);
      } catch (BuildFileContainsErrorsException e) {
        throw new RequestException(e);
      }
      return false;
    }
    for (SignedTargetPattern signed : patterns) {
      if (signed.sign() == Sign.POSITIVE
          && signed.pattern().getType() == TargetPattern.Type.SINGLE_TARGET
          && signed.pattern().getDirectory().equals(packageId)) {
        try {
          pkg.getTarget(signed.pattern().getSingleTargetLabel().getName());
        } catch (NoSuchTargetException e) {
          throw new RequestException(e);
        }
      }
    }
    for (int i = 0; i < patterns.size(); i++) {
      TargetPattern pattern = patterns.get(i).pattern();
      if (pattern.getType() == TargetPattern.Type.TARGETS_BELOW_DIRECTORY
          && packageId.getPackageFragment().startsWith(pattern.getDirectory().getPackageFragment())
          && !ignoredSubdirectories.matchingEntryForTraversal(packageId.getPackageFragment())) {
        matchedRecursivePatterns.set(i);
      }
    }
    currentPackageId = packageId;
    currentPackageValue = packageValue;
    packageTargets = pkg.getTargets().iterator();
    progress(env, "package_loaded", packageId.toString());
    currentVisit = null;
    return true;
  }

  private boolean admitPackageTargets(SkyFunction.Environment env)
      throws SkyFunctionException, InterruptedException {
    while ((deferredTarget != null || packageTargets.hasNext()) && pending.size() < targetWindow) {
      if (deferredTarget == null) {
        Target target = packageTargets.next();
        EventCandidate candidate = recordEventCandidate(target);
        if (candidate.row() == null) {
          continue;
        }
        BuildDriverKey key = null;
        TestType type = null;
        if (candidate.included()) {
          if (target instanceof Rule rule && rule.getRuleClass().equals("test_suite")) {
            throw failure(
                "SkyWalker does not yet support test_suite expansion: " + target.getLabel());
          }
          if (runTests) {
            if (!TargetUtils.isTestRule(target)) {
              throw failure(
                  "SkyWalker test currently requires direct test rules: " + target.getLabel());
            }
            Rule testRule = (Rule) target;
            type = java.util.Objects.requireNonNull(testClassifier).apply(target);
            if (type != TestType.PARALLEL
                || TargetUtils.isExclusiveTestRule(testRule)
                || TargetUtils.isExclusiveIfLocalTestRule(testRule)) {
              throw failure(
                  "SkyWalker test does not yet support exclusive test scheduling: "
                      + target.getLabel());
            }
          }
          key =
              BuildDriverKey.ofConfiguredTarget(
                  ConfiguredTargetKey.builder()
                      .setLabel(target.getLabel())
                      .setConfigurationKey(configurationKey)
                      .build(),
                  artifactContext,
                  explicitlyRequested(target),
                  skipIncompatibleExplicitTargets,
                  extraActionTopLevelOnly,
                  false);
        }
        deferredTarget = new DeferredTarget(candidate.row(), key, type);
      }
      DeferredTarget target = deferredTarget;
      int bytes;
      try {
        bytes = target.row().encodedBytes();
        if (bytes > SkyWalkerDiscoveryCatalog.MAX_PAGE_BYTES) {
          throw new IOException("One discovery event exceeds the catalog page byte limit");
        }
      } catch (IOException e) {
        throw new InvocationDependencyLedger.Failure("SkyWalker invocation catalog failed", e);
      }
      if (eventPage.size() == SkyWalkerDiscoveryCatalog.MAX_PAGE_ROWS
          || eventPageBytes + bytes > SkyWalkerDiscoveryCatalog.MAX_PAGE_BYTES) {
        if (!flushEventPage(env)) {
          return false;
        }
        continue;
      }
      eventPage.add(target.row());
      eventPageBytes += bytes;
      deferredTarget = null;
      if (target.key() != null) {
        if (target.testType() != null) {
          // Native test classification must be visible before its driver can run.
          testTypes.put(target.key().getActionLookupKey().getLabel(), target.testType());
        }
        admitting = target.key();
        admissionPageRows = eventPage.size();
        admissionPageBytes = eventPageBytes;
        peakCatalogPageRows = Math.max(peakCatalogPageRows, eventPage.size());
        peakCatalogPageBytes = Math.max(peakCatalogPageBytes, eventPageBytes);
        admission = java.util.Objects.requireNonNull(store).admit(target.key(), takeEventPage());
        if (!finishAdmission(env)) {
          return false;
        }
      } else if (eventPage.size() == SkyWalkerDiscoveryCatalog.MAX_PAGE_ROWS
          || eventPageBytes == SkyWalkerDiscoveryCatalog.MAX_PAGE_BYTES) {
        if (!flushEventPage(env)) {
          return false;
        }
      }
    }
    return true;
  }

  private boolean flushEventPage(SkyFunction.Environment env)
      throws InvocationDependencyLedger.Failure {
    int rows = eventPage.size();
    int bytes = eventPageBytes;
    beginCatalogWrite(
        CatalogWrite.EVENTS,
        java.util.Objects.requireNonNull(store).appendEvents(takeEventPage()),
        rows,
        bytes);
    return finishCatalogWrite(env);
  }

  private boolean finishAdmission(SkyFunction.Environment env)
      throws InvocationDependencyLedger.Failure, InterruptedException {
    ListenableFuture<Boolean> future = java.util.Objects.requireNonNull(admission);
    if (!future.isDone()) {
      env.dependOnFuture(future);
      // The future may finish between the caller's check and dependOnFuture's own check. In
      // that case no external dependency was registered and returning null would lose the wakeup.
      if (!future.isDone()) {
        return false;
      }
    }
    boolean added = completedOperation(future);
    BuildDriverKey key = java.util.Objects.requireNonNull(admitting);
    admission = null;
    admitting = null;
    admissionPageRows = 0;
    admissionPageBytes = 0;
    if (added) {
      requestedCount++;
      pending.add(key);
      progress(env, "target_admitted", key.getActionLookupKey().getLabel().toString());
      if (env.requestInvocationCompletion(key)) {
        pending.remove(key);
        testTypes.remove(key.getActionLookupKey().getLabel());
        progress(env, "target_completed", key.getActionLookupKey().getLabel().toString());
      }
    } else if (!pending.contains(key)) {
      // A duplicate admission must not recreate classification ownership after durable completion.
      testTypes.remove(key.getActionLookupKey().getLabel());
    }
    return true;
  }

  private static <T> T completedOperation(ListenableFuture<T> future)
      throws InvocationDependencyLedger.Failure {
    try {
      return Futures.getDone(future);
    } catch (ExecutionException | java.util.concurrent.CancellationException e) {
      throw new InvocationDependencyLedger.Failure("SkyWalker invocation catalog failed", e);
    }
  }

  private void releasePackageTargets(SkyFunction.Environment env) {
    PackageValue exhausted = java.util.Objects.requireNonNull(currentPackageValue);
    packageTargets = null;
    currentPackageValue = null;
    currentPackageId = null;
    // The admission helper's last Target is out of frame, and retained event data is detached.
    // This releases only this request's ownership; active native analyses retain their own pins.
    env.releaseValue(exhausted);
  }

  private void validateRecursivePackageMatches() throws RequestException {
    for (int i = 0; i < patterns.size(); i++) {
      SignedTargetPattern signed = patterns.get(i);
      TargetPattern pattern = signed.pattern();
      if (pattern.getType() != TargetPattern.Type.TARGETS_BELOW_DIRECTORY
          || ignoredPatternRoots.contains(pattern.getDirectory())) {
        continue;
      }
      if (!matchedRecursivePatterns.get(i)) {
        throw new RequestException(
            new TargetParsingException(
                "no targets found beneath '" + pattern.getDirectory().getPackageFragment() + "'",
                TargetPatterns.Code.TARGETS_MISSING));
      }
    }
  }

  private EventCandidate recordEventCandidate(Target target) {
    boolean included = false;
    ImmutableList.Builder<Integer> positivePatterns = ImmutableList.builder();
    for (int i = 0; i < patterns.size(); i++) {
      SignedTargetPattern signed = patterns.get(i);
      TargetPattern pattern = signed.pattern();
      if (matches(pattern, target)) {
        if (signed.sign() == Sign.NEGATIVE) {
          included = false;
        } else if (retainedByPositivePattern(pattern, target)) {
          included = true;
          positivePatterns.add(i);
        }
      }
    }
    ImmutableList<Integer> retainedPatterns = positivePatterns.build();
    return new EventCandidate(
        retainedPatterns.isEmpty()
            ? null
            : new EventRow(
                target.getLabel().getCanonicalForm(),
                target.getTargetKind(),
                target instanceof Rule rule ? rule.getRuleClass() : null,
                included,
                retainedPatterns),
        included);
  }

  private boolean matches(TargetPattern pattern, Target target) {
    return pattern.getType() == TargetPattern.Type.SINGLE_TARGET
        ? target.getLabel().equals(pattern.getSingleTargetLabel())
        : target
                .getLabel()
                .getPackageFragment()
                .startsWith(pattern.getDirectory().getPackageFragment())
            && !ignoredSubdirectories.matchingEntryForTraversal(
                target.getLabel().getPackageFragment())
            && (!pattern.getRulesOnly() || target instanceof Rule);
  }

  private boolean retainedByPositivePattern(TargetPattern pattern, Target target) {
    return buildManualTests
        || FilteringPolicies.FILTER_MANUAL.shouldRetain(
            target, pattern.getType() == TargetPattern.Type.SINGLE_TARGET);
  }

  private boolean explicitlyRequested(Target target) {
    for (SignedTargetPattern signed : patterns) {
      TargetPattern pattern = signed.pattern();
      if (signed.sign() == Sign.POSITIVE && pattern.getType() == TargetPattern.Type.SINGLE_TARGET) {
        if (pattern.getSingleTargetLabel().equals(target.getLabel())) {
          return true;
        }
      }
    }
    return false;
  }

  private void progress(SkyFunction.Environment env, String kind, String subject) {
    ProgressEvent event = new ProgressEvent(kind, subject, ++sequence, System.nanoTime());
    env.getListener().post(event);
    if (trace) {
      env.getListener()
          .handle(
              Event.info(
                  "SKYWALKER {\"event\":\""
                      + kind
                      + "\",\"invocation\":\""
                      + invocation
                      + "\",\"subject\":\""
                      + jsonEscape(subject)
                      + "\",\"sequence\":"
                      + sequence
                      + ",\"nano_time\":"
                      + event.nanoTime()
                      + "}"));
    }
  }

  private static String jsonEscape(String value) {
    StringBuilder escaped = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch == '"' || ch == '\\') {
        escaped.append('\\').append(ch);
      } else if (ch < 0x20) {
        escaped.append(String.format("\\u%04x", (int) ch));
      } else {
        escaped.append(ch);
      }
    }
    return escaped.toString();
  }

  private static RequestException failure(String message) {
    return new RequestException(new IOException(message));
  }

  private static final class RequestException extends SkyFunctionException {
    RequestException(Exception cause) {
      super(cause, Transience.PERSISTENT);
    }
  }
}
