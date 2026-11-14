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
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.analysis.TopLevelArtifactContext;
import com.google.devtools.build.lib.cmdline.IgnoredSubdirectories;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.cmdline.SignedTargetPattern;
import com.google.devtools.build.lib.cmdline.SignedTargetPattern.Sign;
import com.google.devtools.build.lib.cmdline.TargetParsingException;
import com.google.devtools.build.lib.cmdline.TargetPattern;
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
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent.ThinTarget;
import com.google.devtools.build.lib.server.FailureDetails.TargetPatterns;
import com.google.devtools.build.lib.skyframe.BuildDriverKey.TestType;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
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

  private record Visit(PackageIdentifier id, boolean recursive, @Nullable RootedPath rootedPath) {}

  private record EventCandidate(
      ThinTarget target, boolean included, ImmutableList<String> positivePatterns) {}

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
  private final ArrayDeque<Visit> frontier = new ArrayDeque<>();
  private final Set<RootedPath> visitedDirectories = new HashSet<>();
  private final Set<PackageIdentifier> visitedPackages = new HashSet<>();
  private final Set<PackageIdentifier> ignoredPatternRoots = new HashSet<>();
  @Nullable private SkyWalkerRequestStore store;
  @Nullable private BuildDriverKey admitting;
  @Nullable private ListenableFuture<Boolean> admission;
  private long requestedCount;
  private ImmutableList<SkyKey> workspaceStatusKeys = ImmutableList.of();
  // Separately handed to the command lifecycle; it must not capture the traversal root.
  private final ResultTargets resultTargets = new ResultTargets();
  private final Set<BuildDriverKey> pending = new LinkedHashSet<>();
  // Compatibility observers need the complete target set. This retained metadata is not bounded by
  // targetWindow and is part of the prototype's explicitly unbounded graph/metadata working set.
  // Thin snapshots avoid retaining every package through event construction. The current package's
  // iterator below still retains that package until all of its targets have been visited.
  private List<EventCandidate> eventCandidates = new ArrayList<>();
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

  public boolean receiptStoreClosedForTesting() {
    return store != null && store.isClosedForTesting();
  }

  ResultTargets resultTargets() {
    return resultTargets;
  }

  /**
   * Owns top-level package leases through the final command observers, independently of the request
   * graph node. Actual Targets escape into TargetAndConfiguration and analysis results. Their
   * leases cannot end when the traversal root is deleted or the graph is reset during command
   * cleanup.
   *
   * <p>Acquisition is a synchronous, interruptible post-evaluation handoff. It does not change
   * native SkyFunction hydration. Extensions retaining Targets after command completion remain
   * outside this owner's accounting; closing the owner is not proof those arbitrary aliases were
   * reclaimed.
   */
  public static final class ResultTargets implements AutoCloseable {
    private final List<SkyValueReference.Lease> leases = new ArrayList<>();
    @Nullable private ImmutableMap<Label, Target> targets;
    private boolean closing;
    private boolean closed;
    @Nullable private SkyWalkerRequestStore store;

    private synchronized void ownStore(SkyWalkerRequestStore store) {
      if (closing || this.store != null) {
        store.close();
        throw new IllegalStateException("Result owner cannot acquire invocation receipts");
      }
      this.store = store;
    }

    private synchronized ImmutableMap<Label, Target> load(
        Iterable<BuildDriverKey> requested, WalkableGraph graph) throws InterruptedException {
      if (closing) {
        throw new IllegalStateException("SkyWalker result targets outlived their command");
      }
      if (targets != null) {
        return targets;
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
              leases.add(lease);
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
        targets = result.buildOrThrow();
        complete = true;
        return targets;
      } catch (InterruptedException | RuntimeException | Error failure) {
        primaryFailure = failure;
        throw failure;
      } finally {
        if (!complete) {
          try {
            releaseLeases();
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

    public boolean isClosedForTesting() {
      return isClosed();
    }

    @Override
    public synchronized void close() {
      if (closed) {
        return;
      }
      closing = true;
      targets = null;
      Throwable failure = null;
      try {
        releaseLeases();
      } catch (RuntimeException | Error e) {
        failure = e;
      }
      try {
        if (store != null) {
          store.close();
        }
        // releaseLeases drains ownership even when a lease reports a close failure. Once the
        // store is retired there is nothing to retry, but that earlier failure must still escape.
        closed = true;
      } catch (RuntimeException | Error e) {
        if (failure == null) {
          failure = e;
        } else if (failure != e) {
          failure.addSuppressed(e);
        }
      }
      if (failure instanceof RuntimeException e) {
        throw e;
      }
      if (failure instanceof Error e) {
        throw e;
      }
    }

    private void releaseLeases() {
      List<SkyValueReference.Lease> owned = List.copyOf(leases);
      leases.clear();
      Throwable failure = null;
      for (SkyValueReference.Lease lease : owned) {
        try {
          lease.close();
        } catch (RuntimeException | Error e) {
          if (failure == null) {
            failure = e;
          } else if (failure != e) {
            failure.addSuppressed(e);
          }
        }
      }
      if (failure instanceof RuntimeException runtimeFailure) {
        throw runtimeFailure;
      }
      if (failure instanceof Error error) {
        throw error;
      }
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
        if (pattern.getType() == TargetPattern.Type.SINGLE_TARGET) {
          frontier.addLast(new Visit(pattern.getDirectory(), false, null));
        } else {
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
          for (Root root : locator.getPathEntries()) {
            frontier.addLast(
                new Visit(
                    pattern.getDirectory(),
                    true,
                    RootedPath.toRootedPath(root, pattern.getDirectory().getPackageFragment())));
          }
        }
      }
      initialized = true;
      progress(env, "request_started", "target_window=" + targetWindow);
    }

    if (admission != null && !finishAdmission(env)) {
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
      if (pending.size() == targetWindow) {
        return null;
      }
      if (packageTargets != null) {
        boolean admissionReady = admitPackageTargets(env);
        if (!packageTargets.hasNext()) {
          releasePackageTargets(env);
        }
        if (!admissionReady) {
          return null;
        }
        if (pending.size() == targetWindow) {
          continue;
        }
      }
      if (currentVisit == null) {
        if (frontier.isEmpty()) {
          if (!discoveryFinished) {
            validateRecursivePackageMatches();
            RepositoryMappingValue mapping =
                (RepositoryMappingValue)
                    env.getValue(RepositoryMappingValue.key(RepositoryName.MAIN));
            if (mapping == null) {
              return null;
            }
            postDiscoveryEvents(env, mapping);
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
        currentVisit = frontier.removeFirst();
        if (currentVisit.recursive() && visitedDirectories.contains(currentVisit.rootedPath())) {
          currentVisit = null;
          continue;
        }
        progress(env, "before_directory", currentVisit.id().getPackageFragment().getPathString());
      }
      Visit visit = currentVisit;
      if (visit.recursive()) {
        if (!visitedDirectories.contains(visit.rootedPath())) {
          SkyWalkerDirectoryFunction.Value directory =
              (SkyWalkerDirectoryFunction.Value)
                  env.getValue(new SkyWalkerDirectoryFunction.Key(visit.rootedPath()));
          if (directory == null) {
            return null;
          }
          progress(env, "directory_listed", visit.id().getPackageFragment().getPathString());
          List<RootedPath> children = new ArrayList<>(directory.children());
          children.sort(
              Comparator.comparing((RootedPath p) -> p.getRootRelativePath().getPathString())
                  .reversed());
          for (RootedPath child : children) {
            frontier.addFirst(
                new Visit(
                    PackageIdentifier.createInMainRepo(child.getRootRelativePath()), true, child));
          }
          visitedDirectories.add(visit.rootedPath());
          if (!directory.packageExists()) {
            currentVisit = null;
            continue;
          }
        }
      }
      if (visitedPackages.contains(visit.id())) {
        currentVisit = null;
        continue;
      }
      if (!loadPackageTargets(env, visit)) {
        return null;
      }
    }
  }

  private boolean loadPackageTargets(SkyFunction.Environment env, Visit visit)
      throws RequestException, InterruptedException {
    PackageValue packageValue;
    try {
      packageValue = (PackageValue) env.getValueOrThrow(visit.id(), NoSuchPackageException.class);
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
            PackageErrorFunction.key(visit.id()), BuildFileContainsErrorsException.class);
      } catch (BuildFileContainsErrorsException e) {
        throw new RequestException(e);
      }
      return false;
    }
    for (SignedTargetPattern signed : patterns) {
      if (signed.sign() == Sign.POSITIVE
          && signed.pattern().getType() == TargetPattern.Type.SINGLE_TARGET
          && signed.pattern().getDirectory().equals(visit.id())) {
        try {
          pkg.getTarget(signed.pattern().getSingleTargetLabel().getName());
        } catch (NoSuchTargetException e) {
          throw new RequestException(e);
        }
      }
    }
    visitedPackages.add(visit.id());
    currentPackageValue = packageValue;
    packageTargets = pkg.getTargets().iterator();
    progress(env, "package_loaded", visit.id().toString());
    currentVisit = null;
    return true;
  }

  private boolean admitPackageTargets(SkyFunction.Environment env)
      throws SkyFunctionException, InterruptedException {
    while (packageTargets.hasNext() && pending.size() < targetWindow) {
      Target target = packageTargets.next();
      if (!recordEventCandidate(target)) {
        continue;
      }
      if (target instanceof Rule rule && rule.getRuleClass().equals("test_suite")) {
        throw failure("SkyWalker does not yet support test_suite expansion: " + target.getLabel());
      }
      if (runTests) {
        if (!TargetUtils.isTestRule(target)) {
          throw failure(
              "SkyWalker test currently requires direct test rules: " + target.getLabel());
        }
        Rule testRule = (Rule) target;
        TestType type = java.util.Objects.requireNonNull(testClassifier).apply(target);
        if (type != TestType.PARALLEL
            || TargetUtils.isExclusiveTestRule(testRule)
            || TargetUtils.isExclusiveIfLocalTestRule(testRule)) {
          throw failure(
              "SkyWalker test does not yet support exclusive test scheduling: "
                  + target.getLabel());
        }
        // Publish before requesting the driver: its native test resolver may run immediately.
        testTypes.put(target.getLabel(), type);
      }
      ConfiguredTargetKey ctKey =
          ConfiguredTargetKey.builder()
              .setLabel(target.getLabel())
              .setConfigurationKey(configurationKey)
              .build();
      BuildDriverKey key =
          BuildDriverKey.ofConfiguredTarget(
              ctKey,
              artifactContext,
              explicitlyRequested(target),
              skipIncompatibleExplicitTargets,
              extraActionTopLevelOnly,
              false);
      admitting = key;
      admission = java.util.Objects.requireNonNull(store).admit(key);
      if (!finishAdmission(env)) {
        return false;
      }
    }
    return true;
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
      boolean matched = false;
      for (PackageIdentifier id : visitedPackages) {
        if (id.getPackageFragment().startsWith(pattern.getDirectory().getPackageFragment())
            && !ignoredSubdirectories.matchingEntryForTraversal(id.getPackageFragment())) {
          matched = true;
          break;
        }
      }
      if (!matched) {
        throw new RequestException(
            new TargetParsingException(
                "no targets found beneath '" + pattern.getDirectory().getPackageFragment() + "'",
                TargetPatterns.Code.TARGETS_MISSING));
      }
    }
  }

  private boolean recordEventCandidate(Target target) {
    boolean included = false;
    ImmutableList.Builder<String> positivePatterns = ImmutableList.builder();
    for (int i = 0; i < patterns.size(); i++) {
      SignedTargetPattern signed = patterns.get(i);
      TargetPattern pattern = signed.pattern();
      if (matches(pattern, target)) {
        if (signed.sign() == Sign.NEGATIVE) {
          included = false;
        } else if (retainedByPositivePattern(pattern, target)) {
          included = true;
          positivePatterns.add(rawPatterns.get(i));
        }
      }
    }
    ImmutableList<String> retainedPatterns = positivePatterns.build();
    if (!retainedPatterns.isEmpty()) {
      eventCandidates.add(
          new EventCandidate(ThinTarget.fromTarget(target), included, retainedPatterns));
    }
    return included;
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

  private void postDiscoveryEvents(SkyFunction.Environment env, RepositoryMappingValue mapping) {
    ImmutableList.Builder<ThinTarget> selected = ImmutableList.builder();
    ImmutableList.Builder<ThinTarget> filtered = ImmutableList.builder();
    ImmutableSetMultimap.Builder<String, Label> originalPatternsToLabels =
        ImmutableSetMultimap.builder();
    for (EventCandidate candidate : eventCandidates) {
      if (!candidate.included()) {
        filtered.add(candidate.target());
        continue;
      }
      selected.add(candidate.target());
      for (String positivePattern : candidate.positivePatterns()) {
        originalPatternsToLabels.put(positivePattern, candidate.target().getLabel());
      }
    }
    ImmutableList<ThinTarget> selectedTargets = selected.build();
    // The standard events opt into replay, which would buffer them until this root completes.
    // This root is unique to the command: forward the actual event types once, as soon as discovery
    // finishes, even if admitted actions are still running. No loading barrier is introduced.
    env.getListener()
        .post(
            new DiscoveryEvents(
                TargetParsingCompleteEvent.fromThinTargets(
                    selectedTargets,
                    filtered.build(),
                    ImmutableList.of(),
                    rawPatterns,
                    selectedTargets,
                    ImmutableList.of(),
                    originalPatternsToLabels.build(),
                    ImmutableMap.of()),
                new LoadingPhaseCompleteEvent(
                    selectedTargets.stream()
                        .map(ThinTarget::getLabel)
                        .collect(ImmutableSet.toImmutableSet()),
                    ImmutableSet.of(),
                    mapping.repositoryMapping())));
    eventCandidates = List.of();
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
