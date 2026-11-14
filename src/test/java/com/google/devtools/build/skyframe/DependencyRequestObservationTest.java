// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.events.StoredEventHandler;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Demand observations describe explicit API calls, separately from execution and registration. */
@RunWith(JUnit4.class)
public final class DependencyRequestObservationTest {
  private static final SkyFunctionName HERMETIC =
      SkyFunctionName.createHermetic("DEPENDENCY_OBSERVATION_HERMETIC");
  private static final SkyFunctionName NONHERMETIC =
      SkyFunctionName.createNonHermetic("DEPENDENCY_OBSERVATION_NONHERMETIC");

  private record Key(String name, boolean nonHermetic) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return nonHermetic ? NONHERMETIC : HERMETIC;
    }
  }

  private record Value(String text) implements SkyValue {}

  private record Demand(@Nullable SkyKey parent, SkyKey child, boolean alreadyDone) {}

  private record Registration(SkyKey parent, SkyKey child) {}

  @Test
  public void singletonRequestsRepeatAcrossRestartsAndDoneRootsAreObservedBeforeTheFastPath()
      throws Exception {
    Key root = new Key("root", false);
    Key child = new Key("child", false);
    var observations = new Observations();
    var rootCalls = new AtomicInteger();
    var childCalls = new AtomicInteger();
    var evaluator =
        evaluator(
            (key, env) -> {
              if (key.equals(child)) {
                childCalls.incrementAndGet();
                return new Value("child");
              }
              rootCalls.incrementAndGet();
              SkyValue first = env.getValue(child);
              assertThat(env.getValue(child)).isSameInstanceAs(first);
              assertThat(env.getValue(child)).isSameInstanceAs(first);
              return first == null ? null : new Value("root");
            },
            observations);
    try {
      assertThat(evaluator.evaluate(List.of(root), context()).get(root))
          .isEqualTo(new Value("root"));
      assertThat(rootCalls.get()).isEqualTo(2);
      assertThat(childCalls.get()).isEqualTo(1);
      assertThat(observations.demands)
          .containsExactly(
              new Demand(null, root, false),
              new Demand(root, child, false),
              new Demand(root, child, false),
              new Demand(root, child, false),
              new Demand(root, child, true),
              new Demand(root, child, true),
              new Demand(root, child, true))
          .inOrder();
      assertThat(observations.registrations).isEmpty();

      observations.demands.clear();
      assertThat(evaluator.evaluate(List.of(root), context()).get(root))
          .isEqualTo(new Value("root"));
      assertThat(observations.demands).containsExactly(new Demand(null, root, true));
      assertThat(rootCalls.get()).isEqualTo(2);

      // A new parent activation requests an already-DONE child through the same singleton API.
      evaluator.delete(key -> key.equals(root));
      observations.demands.clear();
      assertThat(evaluator.evaluate(List.of(root), context()).get(root))
          .isEqualTo(new Value("root"));
      assertThat(observations.demands)
          .containsExactly(
              new Demand(null, root, false),
              new Demand(root, child, true),
              new Demand(root, child, true),
              new Demand(root, child, true))
          .inOrder();
      assertThat(rootCalls.get()).isEqualTo(3);
      assertThat(childCalls.get()).isEqualTo(1);
    } finally {
      evaluator.cleanupInterningPools();
    }
  }

  @Test
  public void batchDemandCountsInputsAndExplicitRepeatsButNotResultGetsOrQueries()
      throws Exception {
    Key root = new Key("batch", false);
    Key a = new Key("a", false);
    Key b = new Key("b", false);
    var observations = new Observations();
    var rootCalls = new AtomicInteger();
    var queries = new AtomicInteger();
    var evaluator =
        evaluator(
            (key, env) -> {
              if (!key.equals(root)) {
                return new Value(((Key) key).name());
              }
              rootCalls.incrementAndGet();
              SkyframeLookupResult result = env.getValuesAndExceptions(List.of(a, b, a));
              SkyValue first = result.get(a);
              assertThat(result.get(a)).isSameInstanceAs(first);
              result.queryDep(
                  a,
                  (unused, value) -> {
                    assertThat(value).isEqualTo(new Value("a"));
                    queries.incrementAndGet();
                  });
              try {
                result.getOrThrow(b, IOException.class);
              } catch (IOException impossible) {
                throw new AssertionError(impossible);
              }
              // A second explicit API call is another demand even when the activation already owns
              // values.
              SkyframeLookupResult again = env.getValuesAndExceptions(List.of(a, b));
              again.get(a);
              again.get(b);
              return env.valuesMissing() ? null : new Value("batch");
            },
            observations);
    try {
      assertThat(evaluator.evaluate(List.of(root), context()).get(root))
          .isEqualTo(new Value("batch"));
      assertThat(rootCalls.get()).isEqualTo(2);
      assertThat(queries.get()).isEqualTo(1);
      assertThat(observations.demands)
          .containsExactly(
              new Demand(null, root, false),
              new Demand(root, a, false),
              new Demand(root, b, false),
              new Demand(root, a, false),
              new Demand(root, a, false),
              new Demand(root, b, false),
              new Demand(root, a, true),
              new Demand(root, b, true),
              new Demand(root, a, true),
              new Demand(root, a, true),
              new Demand(root, b, true))
          .inOrder();
      assertThat(observations.registrations).isEmpty();
      evaluator.delete(key -> key.equals(root));
      observations.demands.clear();
      evaluator.evaluate(List.of(root), context());
      assertThat(observations.demands)
          .containsExactly(
              new Demand(null, root, false),
              new Demand(root, a, true),
              new Demand(root, b, true),
              new Demand(root, a, true),
              new Demand(root, a, true),
              new Demand(root, b, true))
          .inOrder();
      assertThat(rootCalls.get()).isEqualTo(3);
      assertThat(queries.get()).isEqualTo(2);
    } finally {
      evaluator.cleanupInterningPools();
    }
  }

  @Test
  public void manualRegistrationOnNonHermeticKeyIsDistinctFromValueDemand() throws Exception {
    Key root = new Key("registration", true);
    Key child = new Key("done", false);
    var observations = new Observations();
    var registrations = new AtomicInteger();
    var evaluator =
        evaluator(
            (key, env) -> {
              if (key.equals(child)) {
                return new Value("done");
              }
              registrations.incrementAndGet();
              env.registerDependencies(List.of(child, child));
              env.registerDependencies(List.of(child));
              return new Value("registered");
            },
            observations);
    try {
      evaluator.evaluate(List.of(child), context());
      observations.demands.clear();
      assertThat(evaluator.evaluate(List.of(root), context()).get(root))
          .isEqualTo(new Value("registered"));
      assertThat(observations.demands).containsExactly(new Demand(null, root, false));
      assertThat(observations.registrations)
          .containsExactly(
              new Registration(root, child),
              new Registration(root, child),
              new Registration(root, child))
          .inOrder();
      assertThat(evaluator.getInMemoryGraph().getIfPresent(root).getDirectDeps())
          .containsExactly(child);
      observations.demands.clear();
      observations.registrations.clear();
      evaluator.evaluate(List.of(root), context());
      assertThat(observations.demands).containsExactly(new Demand(null, root, true));
      assertThat(observations.registrations).isEmpty();
      assertThat(registrations.get()).isEqualTo(1);
    } finally {
      evaluator.cleanupInterningPools();
    }
  }

  private static EvaluationContext context() {
    return EvaluationContext.newBuilder()
        .setParallelism(2)
        .setEventHandler(new StoredEventHandler())
        .build();
  }

  private static InMemoryMemoizingEvaluator evaluator(
      SkyFunction function, Observations observations) {
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(HERMETIC, function, NONHERMETIC, function),
            new SequencedRecordingDifferencer(),
            observations,
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            true,
            false);
    observations.graph = evaluator.getInMemoryGraph();
    return evaluator;
  }

  private static final class Observations implements EvaluationProgressReceiver {
    final List<Demand> demands = new CopyOnWriteArrayList<>();
    final List<Registration> registrations = new CopyOnWriteArrayList<>();
    InMemoryGraph graph;

    @Override
    public boolean observesDependencyRequests() {
      return true;
    }

    @Override
    public void dependencyRequested(@Nullable SkyKey parent, SkyKey child) {
      var entry = graph.getIfPresent(child);
      demands.add(new Demand(parent, child, entry != null && entry.isDone()));
    }

    @Override
    public void dependencyRegistered(SkyKey parent, SkyKey child) {
      registrations.add(new Registration(parent, child));
    }
  }
}
