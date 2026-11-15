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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor.ExceptionHandlingMode;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import com.google.devtools.build.skyframe.SkyFunction.Environment.ClassToInstanceMapSkyKeyComputeState;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Explicit finite M2 evaluator campaign, deliberately excluded from the normal aggregate suite.
 *
 * <p>Protocol v1 fixes seeds 0..9999 and two fresh sole-controller evaluations per seed. The native
 * graph, dependency requests, receipt retirement, resets, read scopes and worker suspension are
 * real. The small gated reference deliberately retains its canonical payload: it proves
 * asynchronous evaluator ownership, not physical paging, a Bazel provider codec, complete closure
 * or whole-heap admission. The fsync file ledger is a bounded test ledger, not the production
 * storage backend.
 */
@RunWith(JUnit4.class)
public final class InvocationDependencyCampaignTest {
  private static final int SEEDS = 10_000;
  private static final int MAX_NODES = 48;
  private static final int MAX_EDGES = 96;
  private static final int MAX_LEDGER_BYTES = 4096;
  private static final long EVALUATION_TIMEOUT_MILLIS = 5_000;
  private static final long CAMPAIGN_TIMEOUT_NANOS = SECONDS.toNanos(840);

  @Test(timeout = 850_000)
  public void tenThousandSeededNativeGraphAndRequestOrders() throws Exception {
    String outputDirectory = System.getenv("TEST_UNDECLARED_OUTPUTS_DIR");
    assertThat(outputDirectory).isNotNull();
    Path output = Path.of(outputDirectory);
    Files.createDirectories(output);
    Path ledgerDirectory = Files.createTempDirectory("invocation-campaign-");
    long started = System.nanoTime();
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    int completed = 0;
    try (BufferedWriter report =
        Files.newBufferedWriter(
            output.resolve("native-invocation-campaign.jsonl"),
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE)) {
      report.write(
          "{\"schema\":\"native-invocation-campaign-v1\",\"seed_first\":0,"
              + "\"seed_last\":9999,\"expected_cases\":10000,\"expected_evaluations\":20000,"
              + "\"max_nodes\":48,\"max_declared_edges\":96,\"max_workers\":2,"
              + "\"max_ledger_workers\":1,\"max_ledger_bytes\":4096,\"max_pending_ledger_operations\":16,"
              + "\"edgeless_cases\":5000,\"rewind_cases\":2500,"
              + "\"evaluation_timeout_ms\":5000,\"cleanup_timeout_ms\":5000,"
              + "\"campaign_timeout_seconds\":840,\"external_timeout_seconds\":900,"
              + "\"hydration_scope\":\"gated-readiness-not-physical-paging\",\"whole_heap_claim\":false,\"bazel_provider_closure_claim\":false}\n");
      report.flush();
      for (int seed = 0; seed < SEEDS; seed++) {
        assertThat(System.nanoTime() - started).isLessThan(CAMPAIGN_TIMEOUT_NANOS);
        String row;
        try (Fixture fixture = new Fixture(seed, ledgerDirectory)) {
          row = fixture.run();
        } catch (Exception | AssertionError failure) {
          report.flush();
          throw new AssertionError(
              "Native campaign seed " + seed + " failed; no retry or extension", failure);
        }
        assertThat(row.length()).isAtMost(1024);
        digest.update(row.getBytes(StandardCharsets.UTF_8));
        report.write(row);
        completed++;
        if (completed % 100 == 0) {
          report.flush();
        }
      }
      assertThat(completed).isEqualTo(SEEDS);
      assertThat(System.nanoTime() - started).isLessThan(CAMPAIGN_TIMEOUT_NANOS);
      try (var files = Files.list(ledgerDirectory)) {
        assertThat(files.findAny().isEmpty()).isTrue();
      }
      Files.delete(ledgerDirectory);
      report.write(
          "{\"status\":\"FINITE_NATIVE_CAMPAIGN_PASS\",\"completed_cases\":"
              + completed
              + ",\"completed_evaluations\":"
              + (2 * completed)
              + ",\"seed_rows_sha256\":\""
              + HexFormat.of().formatHex(digest.digest())
              + "\",\"M2_complete\":false,\"performance_claim\":false}\n");
    } finally {
      // Only failed cases leave this fresh directory; no PASS footer precedes its cleanup.
      if (Files.exists(ledgerDirectory)) {
        try (var files = Files.list(ledgerDirectory)) {
          List<Path> remaining = files.toList();
          assertThat(remaining.size()).isAtMost(2);
          for (Path path : remaining) {
            assertThat(Files.size(path)).isAtMost(MAX_LEDGER_BYTES);
            Files.copy(path, output.resolve("failed-" + path.getFileName()));
            Files.delete(path);
          }
        }
        Files.delete(ledgerDirectory);
      }
    }
  }

  private record BranchValue(SkyValue shared, SkyValue equalButDistinct, int unique)
      implements SkyValue {}

  private static final class Fixture implements AutoCloseable {
    final int seed;
    final boolean keepsEdges;
    final boolean rewind;
    final int workers;
    final Random random;
    final Path ledgerDirectory;
    final InMemoryGraph graph;
    final GraphTester tester = new GraphTester();
    final Map<SkyKey, AtomicInteger> producers = new LinkedHashMap<>();
    final Map<SkyKey, List<SkyKey>> dependencies = new LinkedHashMap<>();
    final Map<SkyKey, SkyValue> expectedCompletions = new LinkedHashMap<>();
    final List<String> shape = new ArrayList<>();
    final StringValue sharedPayload;
    final StringValue equalButDistinct;
    final GatedReference reference;
    final SkyKey shared;
    final SkyKey twin;
    final List<SkyKey> completions = new ArrayList<>();
    final AtomicInteger resets = new AtomicInteger();
    final AtomicInteger hydrationHelpers = new AtomicInteger();
    final AtomicInteger cursorDrops = new AtomicInteger();
    int declaredEdges;
    int version;
    int evaluations;
    boolean successful;

    Fixture(int seed, Path ledgerDirectory) {
      this.seed = seed;
      this.ledgerDirectory = ledgerDirectory;
      keepsEdges = seed % 2 == 0;
      rewind = seed % 4 == 0;
      workers = 1 + ((seed >>> 2) & 1);
      random = new Random(seed);
      graph =
          keepsEdges
              ? new InMemoryGraphImpl()
              : new InMemoryGraphImpl.EdgelessInMemoryGraphImpl(/* usePooledInterning= */ false);
      sharedPayload = new StringValue("canonical-" + seed);
      equalButDistinct = new StringValue("canonical-" + seed);
      reference = new GatedReference(sharedPayload);
      shared = key("shared");
      twin = key("equal-distinct");
      node(shared, List.of(), (unused, env) -> produced(shared, reference));
      node(twin, List.of(), (unused, env) -> produced(twin, equalButDistinct));
      List<SkyKey> branches = new ArrayList<>();
      Map<SkyKey, Integer> branchValues = new LinkedHashMap<>();
      for (int index = 0; index < 8; index++) {
        int unique = index;
        SkyKey leaf = key("unique-" + index);
        SkyKey branch = key("branch-" + index);
        node(leaf, List.of(), (unused, env) -> produced(leaf, new StringValue("unique-" + unique)));
        List<SkyKey> inputs = new ArrayList<>(List.of(shared, twin, leaf));
        Collections.shuffle(inputs, random);
        node(
            branch,
            inputs,
            (unused, env) -> {
              env.getValuesAndExceptions(inputs);
              SkyValue canonical = env.getValue(shared);
              SkyValue distinct = env.getValue(twin);
              SkyValue uniqueValue = env.getValue(leaf);
              if (canonical == null || distinct == null || uniqueValue == null) {
                return null;
              }
              assertAliases(env, canonical, distinct);
              assertThat(uniqueValue).isEqualTo(new StringValue("unique-" + unique));
              return produced(branch, new BranchValue(canonical, distinct, unique));
            });
        branches.add(branch);
        branchValues.put(branch, unique);
      }
      Collections.shuffle(branches, random);
      for (int index = 0; index < 6; index++) {
        SkyKey completion = key("completion-" + index);
        SkyKey left = branches.get(index);
        SkyKey right = branches.get((index + 1 + random.nextInt(7)) % 8);
        expectedCompletions.put(
            completion,
            new StringValue("diamond-" + branchValues.get(left) + "-" + branchValues.get(right)));
        List<SkyKey> inputs = new ArrayList<>(List.of(left, right));
        Collections.shuffle(inputs, random);
        node(
            completion,
            inputs,
            (unused, env) -> {
              var values = env.getValuesAndExceptions(inputs);
              BranchValue first = (BranchValue) values.get(left);
              BranchValue second = (BranchValue) values.get(right);
              if (first == null || second == null) {
                return null;
              }
              assertThat(first.shared()).isSameInstanceAs(second.shared());
              assertThat(first.equalButDistinct()).isSameInstanceAs(second.equalButDistinct());
              assertThat(first.shared()).isNotSameInstanceAs(first.equalButDistinct());
              return produced(
                  completion, new StringValue("diamond-" + first.unique() + "-" + second.unique()));
            });
        completions.add(completion);
      }
      Collections.shuffle(completions, random);
      assertThat(producers.size()).isAtMost(MAX_NODES);
      assertThat(declaredEdges).isAtMost(MAX_EDGES);
    }

    private SkyKey key(String suffix) {
      return GraphTester.skyKey("seed-" + seed + "-" + suffix);
    }

    private void node(SkyKey key, List<SkyKey> dependencies, SkyFunction builder) {
      assertThat(producers.put(key, new AtomicInteger())).isNull();
      assertThat(this.dependencies.put(key, List.copyOf(dependencies))).isNull();
      declaredEdges += dependencies.size();
      shape.add(
          key.argument() + ":" + dependencies.stream().map(k -> k.argument().toString()).toList());
      tester.getOrCreate(key).setBuilder(builder);
    }

    private SkyValue produced(SkyKey key, SkyValue value) {
      producers.get(key).incrementAndGet();
      return value;
    }

    private void assertAliases(Environment env, SkyValue canonical, SkyValue distinct) {
      assertThat(canonical).isSameInstanceAs(sharedPayload);
      assertThat(distinct).isSameInstanceAs(equalButDistinct);
      assertThat(canonical).isEqualTo(distinct);
      assertThat(canonical).isNotSameInstanceAs(distinct);
      assertThat(env.getDependencyValueReference(shared, canonical)).isSameInstanceAs(reference);
    }

    String run() throws Exception {
      runInvocation(0, completions, 1 + random.nextInt(2), ImmutableSet.of(), true);
      assertThat(reference.publications.get()).isEqualTo(1);
      reference.assertQuiescent();
      assertThat(cursorDrops.get()).isEqualTo(1);
      Map<SkyKey, Integer> firstCounts = new LinkedHashMap<>();
      Set<SkyKey> demanded = new LinkedHashSet<>();
      ArrayList<SkyKey> pending = new ArrayList<>(completions);
      while (!pending.isEmpty()) {
        SkyKey key = pending.remove(pending.size() - 1);
        if (demanded.add(key)) {
          pending.addAll(dependencies.get(key));
        }
      }
      for (var entry : producers.entrySet()) {
        firstCounts.put(entry.getKey(), entry.getValue().get());
        assertThat(entry.getValue().get()).isEqualTo(demanded.contains(entry.getKey()) ? 1 : 0);
      }
      assertThat(producers.get(shared).get()).isEqualTo(1);
      assertThat(producers.get(twin).get()).isEqualTo(1);
      for (SkyKey completion : completions) {
        assertThat(producers.get(completion).get()).isEqualTo(1);
      }

      reference.delayReadiness();
      SkyKey restore = key("restore-helper");
      node(
          restore,
          List.of(),
          (unused, env) -> {
            assertThat(reference.requests.get()).isGreaterThan(0);
            assertThat(reference.opened.get()).isGreaterThan(reference.closed.get());
            hydrationHelpers.incrementAndGet();
            reference.restore();
            return produced(restore, new StringValue("readiness-restored"));
          });
      SkyKey producer = key("rewind-producer");
      node(
          producer,
          List.of(),
          (unused, env) -> produced(producer, new StringValue("stable-rewind-value")));
      SkyKey inner = key("ordinary-late-consumer");
      AtomicInteger readyAttempts = new AtomicInteger();
      node(
          inner,
          List.of(shared, twin, restore, producer),
          (unused, env) -> {
            SkyValue canonical = env.getValue(shared);
            if (canonical == null) {
              env.getValue(restore);
              return null;
            }
            SkyValue distinct = env.getValue(twin);
            SkyValue generated = env.getValue(producer);
            if (distinct == null || generated == null) {
              return null;
            }
            assertAliases(env, canonical, distinct);
            assertThat(generated).isEqualTo(new StringValue("stable-rewind-value"));
            if (rewind && readyAttempts.incrementAndGet() == 1) {
              var reset = SkyFunction.Reset.newRewindGraphFor(inner);
              reset.putEdge(inner, producer);
              return SkyFunction.Reset.of(reset);
            }
            return produced(inner, new StringValue("late-canonical"));
          });
      SkyKey late = key("late-completion");
      expectedCompletions.put(late, new StringValue("late-canonical"));
      node(
          late,
          List.of(inner),
          (unused, env) -> {
            SkyValue value = env.getValue(inner);
            return value == null ? null : produced(late, value);
          });
      SkyKey sibling = key("late-sibling");
      expectedCompletions.put(sibling, new StringValue("late-sibling"));
      node(
          sibling,
          List.of(shared, twin, restore),
          (unused, env) -> {
            SkyValue canonical = env.getValue(shared);
            if (canonical == null) {
              env.getValue(restore);
              return null;
            }
            SkyValue distinct = env.getValue(twin);
            if (distinct == null) {
              return null;
            }
            assertAliases(env, canonical, distinct);
            return produced(sibling, new StringValue("late-sibling"));
          });
      List<SkyKey> lateRoots = new ArrayList<>(List.of(late, sibling));
      if (!rewind) {
        Collections.shuffle(lateRoots, random);
      }
      lateRoots.add(0, completions.get(0));
      runInvocation(
          1,
          lateRoots,
          rewind ? 1 : 2,
          rewind ? ImmutableSet.of(inner, producer) : ImmutableSet.of(),
          false);
      assertThat(evaluations).isEqualTo(2);
      reference.assertQuiescent();
      assertThat(reference.publications.get()).isEqualTo(1);
      assertThat(reference.hydrations.get()).isEqualTo(1);
      assertThat(hydrationHelpers.get()).isEqualTo(1);
      assertThat(resets.get()).isEqualTo(rewind ? 1 : 0);
      assertThat(producers.get(producer).get()).isEqualTo(rewind ? 2 : 1);
      for (var entry : firstCounts.entrySet()) {
        assertThat(producers.get(entry.getKey()).get()).isEqualTo(entry.getValue());
      }
      for (SkyKey key : List.of(restore, inner, late, sibling)) {
        assertThat(producers.get(key).get()).isEqualTo(1);
      }
      assertThat(graph.getAllNodeEntries().size()).isAtMost(MAX_NODES);
      assertThat(producers.size() + 2).isAtMost(MAX_NODES);
      assertThat(declaredEdges + 9).isAtMost(MAX_EDGES);
      String shapeDigest =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(String.join("\n", shape).getBytes(StandardCharsets.UTF_8)));
      successful = true;
      return "{\"seed\":"
          + seed
          + ",\"evaluations\":2,\"keeps_edges\":"
          + keepsEdges
          + ",\"workers\":"
          + workers
          + ",\"rewinds\":"
          + resets.get()
          + ",\"receipts\":9,\"cursor_drops\":1,\"hydration_scope\":\"gated-readiness\","
          + "\"hydrations\":1,\"active_scopes\":0,\"active_leases\":0,\"nodes\":"
          + graph.getAllNodeEntries().size()
          + ",\"shape_sha256\":\""
          + shapeDigest
          + "\"}\n";
    }

    private void runInvocation(
        int ordinal,
        List<SkyKey> children,
        int window,
        ImmutableSet<SkyKey> rewindable,
        boolean evictCursor)
        throws Exception {
      UUID invocation = new UUID(0x534b5957414c4b45L, 2L * seed + ordinal);
      Path ledgerPath =
          ledgerDirectory.resolve("seed-" + seed + "-request-" + ordinal + ".receipts");
      shape.add("request-" + ordinal + ":window=" + window + ":" + children);
      try (FileLedger ledger = new FileLedger(invocation, ledgerPath)) {
        Controller key =
            new Controller(invocation, ledger, window, ImmutableSet.copyOf(children), rewindable);
        AtomicReference<ParallelEvaluator> active = new AtomicReference<>();
        AtomicBoolean dropped = new AtomicBoolean();
        Map<SkyKey, AtomicInteger> signals = new LinkedHashMap<>();
        children.forEach(child -> signals.put(child, new AtomicInteger()));
        tester
            .getOrCreate(key)
            .setBuilder(
                (unused, env) -> {
                  InvocationDependencyState state =
                      active.get().evaluatorContext.invocationController(key);
                  assertThat(env.getTemporaryDirectDeps().numElements()).isAtMost(window);
                  if (evictCursor
                      && state.retiredForTesting() >= 2
                      && dropped.compareAndSet(false, true)) {
                    active.get().stateCache.invalidate(key);
                    cursorDrops.incrementAndGet();
                  }
                  ClassToInstanceMapSkyKeyComputeState states =
                      env.getState(ClassToInstanceMapSkyKeyComputeState::new);
                  PartialReevaluationMailbox.from(states).getMail();
                  Cursor cursor = states.getInstance(Cursor.class, Cursor::new);
                  for (Iterator<SkyKey> iterator = cursor.pending.iterator();
                      iterator.hasNext(); ) {
                    if (env.requestInvocationCompletion(iterator.next())) {
                      iterator.remove();
                      cursor.completed++;
                    }
                  }
                  while (cursor.pending.size() < window && cursor.next < children.size()) {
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
        var notifying =
            new NotifyingHelper.NotifyingProcessableGraph(
                graph,
                (node, type, order, context) -> {
                  if (type == NotifyingHelper.EventType.RESET_FOR_RESTART_FROM_SCRATCH) {
                    assertThat(rewindable).contains(node);
                    assertThat(
                            active
                                .get()
                                .evaluatorContext
                                .invocationController(key)
                                .retiredForTesting())
                        .isEqualTo(1);
                    assertThat(
                            active
                                .get()
                                .evaluatorContext
                                .invocationController(key)
                                .pendingCountForTesting())
                        .isEqualTo(1);
                    resets.incrementAndGet();
                  }
                  if (node.equals(key)
                      && type == NotifyingHelper.EventType.SIGNAL
                      && order == NotifyingHelper.Order.AFTER
                      && signals.containsKey(context)) {
                    assertThat(signals.get(context).incrementAndGet()).isAtMost(1);
                  }
                });
        ExecutorService worker = Executors.newFixedThreadPool(workers);
        GraphInconsistencyReceiver inconsistencies =
            rewindable.isEmpty()
                ? GraphInconsistencyReceiver.THROWING
                : (node, others, inconsistency) -> {
                  switch (inconsistency) {
                    case RESET_REQUESTED,
                        PARENT_FORCE_REBUILD_OF_CHILD,
                        BUILDING_PARENT_FOUND_UNDONE_CHILD -> {}
                    default ->
                        GraphInconsistencyReceiver.THROWING.noteInconsistencyAndMaybeThrow(
                            node, others, inconsistency);
                  }
                };
        active.set(
            new ParallelEvaluator(
                notifying,
                keepsEdges ? IntVersion.of(version++) : Version.constant(),
                Version.minimal(),
                tester.getSkyFunctionMap(),
                new StoredEventHandler(),
                new EmittedEventState(),
                EventFilter.FULL_STORAGE,
                ErrorInfoManager.UseChildErrorInfoIfNecessary.INSTANCE,
                new DirtyAndInflightTrackingProgressReceiver(EvaluationProgressReceiver.NULL),
                inconsistencies,
                AbstractQueueVisitor.createWithExecutorService(
                    worker,
                    ExceptionHandlingMode.FAIL_FAST,
                    ParallelEvaluatorErrorClassifier.instance()),
                new SimpleCycleDetector(true),
                UnnecessaryTemporaryStateDropperReceiver.NULL,
                unused -> false));
        AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
        TestThread evaluation =
            new TestThread(() -> result.set(active.get().eval(ImmutableList.of(key))));
        try {
          evaluation.start();
          evaluation.joinAndAssertState(EVALUATION_TIMEOUT_MILLIS);
          assertThat(result.get().hasError()).isFalse();
          assertThat(result.get().get(key)).isEqualTo(new StringValue("complete"));
          evaluations++;
          InvocationDependencyState state = active.get().evaluatorContext.invocationController(key);
          assertThat(state.pendingCountForTesting()).isEqualTo(0);
          assertThat(state.peakPendingForTesting()).isAtMost(window);
          assertThat(state.retiredForTesting()).isEqualTo(children.size());
          assertThat(ledger.records.get()).isEqualTo(children.size());
          assertThat(ledger.recordCalls.get()).isEqualTo(children.size());
          assertThat(ledger.pending.get()).isEqualTo(0);
          InMemoryNodeEntry root = graph.getIfPresent(key);
          assertThat(root.isDone()).isTrue();
          assertThat(root.keepsEdges()).isEqualTo(keepsEdges);
          if (keepsEdges) {
            assertThat(root.getDirectDeps()).isEmpty();
          } else {
            assertThat(root).isInstanceOf(NonIncrementalInMemoryNodeEntry.class);
          }
          for (SkyKey child : children) {
            assertThat(ledger.contains(child).get(5, SECONDS)).isTrue();
            InMemoryNodeEntry entry = graph.getIfPresent(child);
            assertThat(entry.isDone()).isTrue();
            assertThat(ValueWithMetadata.justValue(entry.getValueMaybeWithMetadataNonBlocking()))
                .isEqualTo(expectedCompletions.get(child));
            if (keepsEdges) {
              assertThat(entry.getReverseDepsForDoneEntry()).doesNotContain(key);
            } else {
              assertThat(entry).isInstanceOf(NonIncrementalInMemoryNodeEntry.class);
            }
          }
          reference.assertQuiescent();
          graph.removeIfDone(key);
          assertThat(graph.getIfPresent(key)).isNull();
        } finally {
          long cleanupDeadline = System.nanoTime() + SECONDS.toNanos(5);
          ledger.cleanupDeadline = cleanupDeadline;
          evaluation.interrupt();
          worker.shutdownNow();
          ledger.io.shutdownNow();
          evaluation.join(Math.max(1, (cleanupDeadline - System.nanoTime()) / 1_000_000));
          assertThat(
                  worker.awaitTermination(
                      Math.max(0, cleanupDeadline - System.nanoTime()),
                      java.util.concurrent.TimeUnit.NANOSECONDS))
              .isTrue();
          assertThat(evaluation.isAlive()).isFalse();
        }
      }
    }

    @Override
    public void close() throws IOException {
      if (successful) {
        for (int ordinal = 0; ordinal < 2; ordinal++) {
          Files.delete(
              ledgerDirectory.resolve("seed-" + seed + "-request-" + ordinal + ".receipts"));
        }
      }
      graph.cleanupInterningPools();
    }
  }

  private static final class Cursor implements Environment.SkyKeyComputeState {
    int next;
    int completed;
    final LinkedHashSet<SkyKey> pending = new LinkedHashSet<>();
  }

  private record Controller(
      UUID invocationId,
      InvocationDependencyLedger completionLedger,
      int maxPendingCompletions,
      ImmutableSet<SkyKey> completions,
      ImmutableSet<SkyKey> rewindable)
      implements InvocationControllerKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }

    @Override
    public boolean isCompletionOnlyDependency(SkyKey child) {
      return completions.contains(child);
    }

    @Override
    public boolean allowsRewind(SkyKey child) {
      return rewindable.contains(child);
    }
  }

  /** The payload stays strongly held: delayed readiness is not evidence of physical eviction. */
  private static final class GatedReference implements SkyValueReference {
    final SkyValue payload;
    final AtomicInteger publications = new AtomicInteger();
    final AtomicInteger opened = new AtomicInteger();
    final AtomicInteger closed = new AtomicInteger();
    final AtomicInteger acquired = new AtomicInteger();
    final AtomicInteger released = new AtomicInteger();
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger hydrations = new AtomicInteger();
    private boolean resident = true;
    private SettableFuture<Void> ready = SettableFuture.create();
    private boolean hydrationStarted;

    GatedReference(SkyValue payload) {
      this.payload = payload;
      ready.set(null);
    }

    synchronized void delayReadiness() {
      assertQuiescent();
      assertThat(publications.get()).isEqualTo(1);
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

    void assertQuiescent() {
      assertThat(opened.get()).isEqualTo(closed.get());
      assertThat(acquired.get()).isEqualTo(released.get());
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
          synchronized (GatedReference.this) {
            if (!resident) {
              return null;
            }
            acquired.incrementAndGet();
          }
          return new Lease() {
            final AtomicBoolean done = new AtomicBoolean();

            @Override
            public SkyValue value() {
              assertThat(done.get()).isFalse();
              return payload;
            }

            @Override
            public void close() {
              if (done.compareAndSet(false, true)) {
                released.incrementAndGet();
              }
            }
          };
        }

        @Override
        public synchronized ListenableFuture<Void> requestResident() {
          assertThat(closing).isFalse();
          synchronized (GatedReference.this) {
            requests.incrementAndGet();
            if (!hydrationStarted) {
              hydrationStarted = true;
              hydrations.incrementAndGet();
            }
            return Futures.nonCancellationPropagating(ready);
          }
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
      throw new AssertionError("Borrowed reference read");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("Borrowed hydration");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      publications.incrementAndGet();
    }
  }

  /**
   * Same exact asynchronous fsync test-ledger contract as InvocationDependencyTest, capped at 4
   * KiB.
   */
  private static final class FileLedger implements InvocationDependencyLedger, AutoCloseable {
    final UUID id;
    final Path path;
    final AtomicBoolean claimed = new AtomicBoolean();
    final AtomicInteger records = new AtomicInteger();
    final AtomicInteger recordCalls = new AtomicInteger();
    final AtomicInteger pending = new AtomicInteger();
    final ListeningExecutorService io =
        MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
    long cleanupDeadline = Long.MAX_VALUE;

    FileLedger(UUID id, Path path) throws IOException {
      this.id = id;
      this.path = path;
      Files.createFile(path);
    }

    @Override
    public void claim(UUID invocationId) {
      if (!id.equals(invocationId) || !claimed.compareAndSet(false, true)) {
        throw new IllegalStateException("Invocation ledger session cannot be reused");
      }
    }

    private byte[] encode(SkyKey key) {
      if (!(key instanceof GraphTester.Key)) {
        throw new IllegalArgumentException("Exact test keys only");
      }
      return (id + "\n" + key.functionName() + "\n" + key.argument())
          .getBytes(StandardCharsets.UTF_8);
    }

    private <T> ListenableFuture<T> submit(Callable<T> operation) {
      assertThat(pending.incrementAndGet()).isAtMost(16);
      return io.submit(
          () -> {
            try {
              return operation.call();
            } finally {
              pending.decrementAndGet();
            }
          });
    }

    @Override
    public ListenableFuture<Boolean> contains(SkyKey key) {
      byte[] expected = encode(key);
      return submit(() -> containsBytes(expected));
    }

    private boolean containsBytes(byte[] expected) throws IOException {
      assertThat(Files.size(path)).isAtMost(MAX_LEDGER_BYTES);
      try (DataInputStream input = new DataInputStream(Files.newInputStream(path))) {
        while (input.available() != 0) {
          int size = input.readInt();
          if (size <= 0 || size > MAX_LEDGER_BYTES) {
            throw new IOException("Invalid receipt size");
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
      recordCalls.incrementAndGet();
      byte[] bytes = encode(key);
      return submit(
          () -> {
            if (!containsBytes(bytes)) {
              assertThat(Files.size(path) + Integer.BYTES + bytes.length)
                  .isAtMost(MAX_LEDGER_BYTES);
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
            }
            return null;
          });
    }

    @Override
    public void close() throws InterruptedException {
      if (cleanupDeadline == Long.MAX_VALUE) {
        cleanupDeadline = System.nanoTime() + SECONDS.toNanos(5);
      }
      io.shutdownNow();
      assertThat(
              io.awaitTermination(
                  Math.max(0, cleanupDeadline - System.nanoTime()),
                  java.util.concurrent.TimeUnit.NANOSECONDS))
          .isTrue();
      assertThat(pending.get()).isEqualTo(0);
    }
  }
}
