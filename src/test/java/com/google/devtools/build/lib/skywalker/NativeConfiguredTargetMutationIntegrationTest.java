// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.analysis.configuredtargets.RuleConfiguredTarget;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetValueMutation;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skywalker.MutableGenerationRegistry.MutationAccess;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphSequence;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.MutableGeneration;
import com.google.devtools.build.skyframe.MutableValueReadBridge;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Real native decode, exact mutation authority, persistence, and explicit transitive escape debt.
 */
@RunWith(JUnit4.class)
public final class NativeConfiguredTargetMutationIntegrationTest extends BuildViewTestCase {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private static final long RESIDENT_BYTES = 1 << 20;
  private static final SerializationLimits LIMITS =
      new SerializationLimits(200000, 100000, 128, 65536, 2000000, 64L << 20);

  @Override
  protected boolean allowExternalRepositories() {
    // Native analysis records transitive package metadata only in this executor mode.
    return true;
  }

  private NativeConfiguredTargetValueCodec codec() {
    return new NativeConfiguredTargetValueCodec(
        fileSystem,
        ruleClassProvider.getFragmentRegistry().getOptionsClasses(),
        "cd".repeat(32),
        LIMITS,
        4 << 20);
  }

  private record Prepared(
      byte[] bytes,
      WeakReference<RuleConfiguredTargetValue> wrapper,
      WeakReference<RuleConfiguredTarget> target) {}

  private record Materialized(Prepared prepared, RuleConfiguredTargetValue value) {}

  private void sourceFiles() throws Exception {
    scratch.file("mutation/source.txt", "native");
    scratch.file(
        "mutation/BUILD",
        "filegroup(name='files', srcs=['source.txt'])",
        "genrule(name='producer', outs=['out'], cmd='echo hello >$@')");
  }

  private Prepared prepare() throws Exception {
    return materialize().prepared();
  }

  private Materialized materialize() throws Exception {
    sourceFiles();
    var target = (RuleConfiguredTarget) getConfiguredTarget("//mutation:files");
    var value =
        (RuleConfiguredTargetValue)
            skyframeExecutor
                .getEvaluator()
                .getExistingValue(ConfiguredTargetKey.fromConfiguredTarget(target));
    assertThat(value.getTransitivePackages()).isNotNull();
    var out = new ByteArrayOutputStream();
    codec().write(value, out);
    var prepared =
        new Prepared(out.toByteArray(), new WeakReference<>(value), new WeakReference<>(target));
    skyframeExecutor.resetEvaluator();
    return new Materialized(prepared, value);
  }

  private static final class ManualExecutor implements Executor {
    final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    int peak;

    @Override
    public synchronized void execute(Runnable task) {
      tasks.add(task);
      peak = Math.max(peak, tasks.size());
      notifyAll();
    }

    void all() {
      while (true) {
        Runnable task;
        synchronized (this) {
          task = tasks.poll();
        }
        if (task == null) {
          return;
        }
        task.run();
      }
    }

    void next() throws InterruptedException {
      Runnable task;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      synchronized (this) {
        while (tasks.isEmpty()) {
          long remaining = deadline - System.nanoTime();
          assertThat(remaining).isGreaterThan(0L);
          TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        task = tasks.remove();
      }
      task.run();
    }
  }

  private final class Fixture implements AutoCloseable {
    final NativeConfiguredTargetValueCodec codec = codec();
    final ManualExecutor executor = new ManualExecutor();
    final ByteBudget resident = new ByteBudget(4 << 20);
    final ByteBudget reads = new ByteBudget(4 << 20);
    final NativeConfiguredTargetGenerationAdapter nativeAdapter =
        new NativeConfiguredTargetGenerationAdapter(codec, reads);
    final SqliteCompletionStore store;
    final MutableGeneration identity;
    final MutableGenerationRegistry<RuleConfiguredTargetValue> registry;
    boolean failPhysical;
    boolean clearAfterValidation;
    int binds;
    CountDownLatch physicalEntered;

    Fixture(byte[] bytes) throws Exception {
      store =
          SqliteCompletionStore.open(
              temporary.newFolder().toPath().resolve("values.db"), 8 << 20, 128);
      var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      store.registerGraphNamespace(namespace);
      long generation =
          store
              .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
              .firstInclusive();
      try (var batch = store.newBatch()) {
        var payload = batch.put(bytes, List.of());
        var candidate =
            new Candidate(
                new CandidateKey("files", "immutable-source", codec.formatId()), payload, payload);
        identity =
            new MutableGeneration(namespace, generation, new Digest("ad".repeat(32)), candidate);
        try (var completion = batch.completeMutable(identity, ClearState.NONE)) {
          batch.commit();
          assertThat(await(completion.durableReady())).isEqualTo(candidate);
        }
      }
      registry =
          new MutableGenerationRegistry<>(
              store,
              new MutableGenerationRegistry.Adapter<>() {
                @Override
                public String formatId() {
                  return codec.formatId();
                }

                @Override
                public RuleConfiguredTargetValue decode(
                    SqliteCompletionStore source, SqliteCompletionStore.Pin pin) throws Exception {
                  return nativeAdapter.decode(source, pin);
                }

                @Override
                public void validateMaterialized(
                    RuleConfiguredTargetValue value,
                    SqliteCompletionStore source,
                    SqliteCompletionStore.Pin pin)
                    throws Exception {
                  nativeAdapter.validateMaterialized(value, source, pin);
                  if (clearAfterValidation) {
                    value.clear(false);
                  }
                }

                @Override
                public void bind(RuleConfiguredTargetValue value, MutationAccess access) {
                  nativeAdapter.bind(value, access);
                  binds++;
                }

                @Override
                public void clear(RuleConfiguredTargetValue value, ClearState state) {
                  throw new AssertionError("native mutation requires the exact capability");
                }

                @Override
                public void clear(
                    RuleConfiguredTargetValue value, ClearState state, MutationAccess access) {
                  if (physicalEntered != null) {
                    physicalEntered.countDown();
                  }
                  nativeAdapter.clear(value, state, access);
                  if (failPhysical) {
                    throw new IllegalStateException("injected physical failure");
                  }
                }
              },
              executor,
              resident,
              2);
    }

    @Override
    public void close() throws Exception {
      failPhysical = false;
      clearAfterValidation = false;
      store.setClearStateCommitHookForTesting(unused -> {});
      registry.retry();
      executor.all();
      try {
        await(registry.whenIdle());
      } catch (ExecutionException expected) {
        assertThat(expected.getCause()).isInstanceOf(IOException.class);
      }
      var close = registry.closeAsync();
      executor.all();
      await(close);
      assertThat(resident.snapshot().usedBytes()).isEqualTo(0);
      assertThat(reads.snapshot().usedBytes()).isEqualTo(0);
      store.close();
    }
  }

  @Test
  public void nativeProviderLifetimeTransfersFromProducerToIndependentResultLeases()
      throws Exception {
    var original = materialize();
    var target = original.value().getConfiguredTarget();
    var provider = target.getProvider(FileProvider.class);
    var files = provider.getFilesToBuild();
    var ownership = new ByteBudget(1 << 20);
    try (var fixture = new Fixture(original.prepared().bytes());
        var producer =
            fixture.registry.admitMaterialized(
                fixture.identity, RESIDENT_BYTES, original.value())) {
      fixture.executor.all();
      await(producer.whenReady());
      var bridge = new MutableValueReadBridge<>(fixture.registry, ownership);
      var reference = bridge.reference(fixture.identity, RESIDENT_BYTES);
      try (var first = reference.acquireBlocking();
          var second = reference.acquireBlocking()) {
        producer.close();
        assertThat(first.value()).isSameInstanceAs(original.value());
        assertThat(second.value()).isSameInstanceAs(original.value());
        var value = (RuleConfiguredTargetValue) second.value();
        assertThat(value.getConfiguredTarget()).isSameInstanceAs(target);
        assertThat(value.getConfiguredTarget().getProvider(FileProvider.class))
            .isSameInstanceAs(provider);
        assertThat(provider.getFilesToBuild()).isSameInstanceAs(files);
        assertThat(fixture.registry.snapshot().owners()).isEqualTo(2);
        assertThat(fixture.registry.snapshot().decodes()).isEqualTo(0);
        var closingReads = bridge.closeAsync();
        var closingAuthority = fixture.registry.closeAsync();
        assertThat(closingReads.isDone()).isFalse();
        assertThat(closingAuthority.isDone()).isFalse();
        value.clear(true);
        fixture.executor.all();
        assertThat(value.getConfiguredTarget()).isNull();
        assertThat(files.toList()).hasSize(1);
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
        assertThat(fixture.resident.snapshot().usedBytes()).isAtLeast(RESIDENT_BYTES);
        first.close();
        assertThat(closingReads.isDone()).isFalse();
        assertThat(second.value()).isSameInstanceAs(value);
        second.close();
        await(closingReads);
        fixture.executor.all();
        await(closingAuthority);
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
        assertThat(fixture.resident.snapshot().usedBytes()).isEqualTo(0);
        assertThat(ownership.snapshot().usedBytes()).isEqualTo(0);
        assertThrows(IllegalStateException.class, original.value()::getConfiguredTarget);
      } finally {
        await(bridge.closeAsync());
      }
    }
  }

  @Test
  public void coldNativeReadScopesRestoreOnceAndPreserveDurableClearAfterRetirement()
      throws Exception {
    var prepared = prepare();
    GcFinalization.awaitClear(prepared.wrapper());
    GcFinalization.awaitClear(prepared.target());
    var ownership = new ByteBudget(1 << 20);
    try (var fixture = new Fixture(prepared.bytes())) {
      var bridge = new MutableValueReadBridge<>(fixture.registry, ownership);
      var reference = bridge.reference(fixture.identity, RESIDENT_BYTES);
      try {
        assertThat(reference.residencyForDiagnostics())
            .isEqualTo(SkyValueReference.Residency.NONRESIDENT);
        var first = reference.openReadScope();
        var second = reference.openReadScope();
        try {
          var ready = first.requestResident();
          assertThat(first.acquireResident()).isNull();
          fixture.executor.next();
          await(ready);
          await(second.requestResident());
          try (var a = first.acquireResident();
              var b = second.acquireResident()) {
            var value = (RuleConfiguredTargetValue) a.value();
            assertThat(b.value()).isSameInstanceAs(value);
            assertThat(
                    value
                        .getConfiguredTarget()
                        .getProvider(FileProvider.class)
                        .getFilesToBuild()
                        .toList())
                .hasSize(1);
            value.clear(false);
            fixture.executor.all();
            await(fixture.registry.whenIdle());
            assertThat(((RuleConfiguredTargetValue) b.value()).getTransitivePackages()).isNull();
            assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
          }
        } finally {
          await(first.closeAsync());
          await(second.closeAsync());
        }
        fixture.executor.all();
        await(fixture.registry.whenIdle());
        assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
        var late = reference.openReadScope();
        try {
          var ready = late.requestResident();
          fixture.executor.next();
          await(ready);
          try (var lease = late.acquireResident()) {
            var value = (RuleConfiguredTargetValue) lease.value();
            assertThat(value.getTransitivePackages()).isNull();
            assertThat(
                    value
                        .getConfiguredTarget()
                        .getProvider(FileProvider.class)
                        .getFilesToBuild()
                        .toList())
                .hasSize(1);
            assertThat(fixture.registry.snapshot().decodes()).isEqualTo(2);
          }
        } finally {
          await(late.closeAsync());
        }
      } finally {
        await(bridge.closeAsync());
      }
      fixture.executor.all();
      await(fixture.registry.whenIdle());
      assertThat(fixture.store.pinCountForTesting()).isEqualTo(0);
      assertThat(ownership.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void privateMaterializedPublicationPreservesTheOriginalWrapperAndProviderGraph()
      throws Exception {
    var original = materialize();
    var target = original.value().getConfiguredTarget();
    var provider = target.getProvider(FileProvider.class);
    try (var fixture = new Fixture(original.prepared().bytes());
        var scope =
            fixture.registry.admitMaterialized(
                fixture.identity, RESIDENT_BYTES, original.value())) {
      assertThrows(IllegalStateException.class, scope::value);
      fixture.executor.all();
      await(scope.whenReady());
      assertThat(scope.value()).isSameInstanceAs(original.value());
      assertThat(scope.value().getConfiguredTarget()).isSameInstanceAs(target);
      assertThat(scope.value().getConfiguredTarget().getProvider(FileProvider.class))
          .isSameInstanceAs(provider);
      assertThat(fixture.registry.snapshot().decodes()).isEqualTo(0);
      assertThat(fixture.binds).isEqualTo(1);
      assertThrows(
          IOException.class,
          () ->
              fixture.registry.admitMaterialized(
                  fixture.identity, RESIDENT_BYTES, original.value()));
      try (var alias = fixture.registry.admit(fixture.identity, RESIDENT_BYTES)) {
        await(alias.whenReady());
        assertThat(alias.value()).isSameInstanceAs(original.value());
        alias.value().clear(false);
        assertThat(scope.value().getTransitivePackages()).isNull();
        assertThat(scope.value().getConfiguredTarget()).isSameInstanceAs(target);
      }
      fixture.executor.all();
      await(fixture.registry.whenIdle());
      assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.PACKAGES);
    }
  }

  @Test
  public void ownedClearRequestedBeforeMaterializedValidationIsDurableBeforePublication()
      throws Exception {
    var original = materialize();
    try (var fixture = new Fixture(original.prepared().bytes());
        var scope =
            fixture.registry.admitMaterialized(
                fixture.identity, RESIDENT_BYTES, original.value())) {
      var cleared = scope.clear(ClearState.ALL);
      assertThat(cleared.isDone()).isFalse();
      assertThrows(IllegalStateException.class, scope::value);
      fixture.executor.all();
      await(cleared);
      await(scope.whenReady());
      assertThat(scope.value()).isSameInstanceAs(original.value());
      assertThat(scope.value().isCleared()).isTrue();
      assertThat(scope.value().getTransitivePackages()).isNull();
      assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.ALL);
      assertThat(fixture.registry.snapshot().decodes()).isEqualTo(0);
    }
  }

  @Test
  public void materializedRecordMismatchIsRejectedBeforeBindingWithoutDecoderFallback()
      throws Exception {
    var original = materialize();
    original.value().clear(false);
    try (var fixture = new Fixture(original.prepared().bytes());
        var scope =
            fixture.registry.admitMaterialized(
                fixture.identity, RESIDENT_BYTES, original.value())) {
      fixture.executor.all();
      assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
      assertThrows(IllegalStateException.class, scope::value);
      assertThat(fixture.binds).isEqualTo(0);
      assertThat(fixture.registry.snapshot().decodes()).isEqualTo(0);
      assertThat(fixture.reads.snapshot().usedBytes()).isEqualTo(0);
      assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.NONE);
      assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
    }
  }

  @Test
  public void clearingBetweenMaterializedValidationAndBindingCannotPublishAnUnrecordedState()
      throws Exception {
    var original = materialize();
    try (var fixture = new Fixture(original.prepared().bytes());
        var scope =
            fixture.registry.admitMaterialized(
                fixture.identity, RESIDENT_BYTES, original.value())) {
      fixture.clearAfterValidation = true;
      fixture.executor.all();
      assertThrows(ExecutionException.class, () -> await(scope.whenReady()));
      assertThrows(IllegalStateException.class, scope::value);
      assertThat(fixture.binds).isEqualTo(0);
      assertThat(fixture.registry.snapshot().decodes()).isEqualTo(0);
      assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.NONE);
      assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
    }
  }

  @Test
  public void realDecodedAliasesShareNativeClearsWithoutPerCallObservers() throws Exception {
    var prepared = prepare();
    GcFinalization.awaitClear(prepared.wrapper());
    GcFinalization.awaitClear(prepared.target());
    try (var fixture = new Fixture(prepared.bytes());
        var first = fixture.registry.admit(fixture.identity, RESIDENT_BYTES);
        var second = fixture.registry.admit(fixture.identity, RESIDENT_BYTES)) {
      fixture.executor.all();
      await(first.whenReady());
      await(second.whenReady());
      var value = first.value();
      var actions = value.getActions();
      assertThat(second.value()).isSameInstanceAs(value);
      assertThat(
              value
                  .getConfiguredTarget()
                  .getProvider(FileProvider.class)
                  .getFilesToBuild()
                  .isEmpty())
          .isFalse();
      long used = fixture.resident.snapshot().usedBytes();
      for (int i = 0; i < 10000; i++) {
        second.value().clear(i % 2 != 0);
      }
      assertThat(value.isCleared()).isTrue();
      assertThat(value.getConfiguredTarget()).isNull();
      assertThat(value.getTransitivePackages()).isNull();
      assertThat(value.getActions()).isSameInstanceAs(actions);
      assertThat(fixture.registry.snapshot().observers()).isEqualTo(0);
      assertThat(fixture.resident.snapshot().usedBytes()).isEqualTo(used);
      assertThat(fixture.executor.tasks).hasSize(1);
      fixture.executor.all();
      await(fixture.registry.whenIdle());
      assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.ALL);
      assertThat(fixture.registry.snapshot().decodes()).isEqualTo(1);
      assertThat(fixture.binds).isEqualTo(1);
    }
  }

  @Test
  public void durableClearAppliesBeforeReadmissionAndOldWrapperCannotMutateNewCell()
      throws Exception {
    var prepared = prepare();
    try (var fixture = new Fixture(prepared.bytes())) {
      RuleConfiguredTargetValue retired;
      try (var first = fixture.registry.admit(fixture.identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        retired = first.value();
        retired.clear(true);
        fixture.executor.all();
      }
      fixture.executor.all();
      assertThat(fixture.registry.snapshot().cells()).isEqualTo(0);
      try (var second = fixture.registry.admit(fixture.identity, RESIDENT_BYTES)) {
        assertThrows(IllegalStateException.class, second::value);
        fixture.executor.all();
        var restored = second.value();
        assertThat(restored).isNotSameInstanceAs(retired);
        assertThat(restored.isCleared()).isTrue();
        assertThat(restored.getTransitivePackages()).isNull();
        assertThrows(IllegalStateException.class, () -> retired.clear(false));
        assertThrows(IllegalStateException.class, retired::getConfiguredTarget);
        restored.clear(false);
        assertThat(restored.isCleared()).isTrue();
        assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.ALL);
      }
    }
  }

  @Test
  public void escapedProviderGraphKeepsExplicitDebtAfterWrapperAndScopesClear() throws Exception {
    var prepared = prepare();
    try (var fixture = new Fixture(prepared.bytes())) {
      var scope = fixture.registry.admit(fixture.identity, RESIDENT_BYTES);
      fixture.executor.all();
      var escape = scope.escape();
      try {
        var value = escape.value();
        var provider = value.getConfiguredTarget().getProvider(FileProvider.class);
        value.clear(true);
        scope.close();
        var closing = fixture.registry.closeAsync();
        fixture.executor.all();
        assertThat(closing.isDone()).isFalse();
        assertThat(fixture.registry.snapshot().escapes()).isEqualTo(1);
        assertThat(fixture.store.pinCountForTesting()).isEqualTo(1);
        assertThat(fixture.resident.snapshot().usedBytes()).isAtLeast(RESIDENT_BYTES);
        assertThat(provider.getFilesToBuild().toList()).hasSize(1);
        value.clear(false); // Existing ownership remains usable during retirement of the authority.
        assertThat(value.isCleared()).isTrue();
        escape.close();
        fixture.executor.all();
        await(closing);
        assertThat(fixture.resident.snapshot().usedBytes()).isEqualTo(0);
      } finally {
        scope.close();
        escape.close();
      }
    }
  }

  @Test
  public void nativeFailureFencesReadsAndReportsAfterSuccessfulDurabilityRetry() throws Exception {
    var prepared = prepare();
    for (boolean physical : new boolean[] {false, true}) {
      try (var fixture = new Fixture(prepared.bytes());
          var scope = fixture.registry.admit(fixture.identity, RESIDENT_BYTES)) {
        fixture.executor.all();
        var value = scope.value();
        fixture.failPhysical = physical;
        if (physical) {
          assertThrows(IllegalStateException.class, () -> value.clear(true));
        } else {
          fixture.store.setClearStateCommitHookForTesting(
              unused -> {
                throw new IllegalStateException("injected durable clear failure");
              });
          value.clear(true);
          fixture.executor.all();
        }
        assertThrows(IllegalStateException.class, value::getConfiguredTarget);
        assertThrows(IllegalStateException.class, value::getTransitivePackages);
        assertThrows(IllegalStateException.class, value::isCleared);
        fixture.failPhysical = false;
        fixture.store.setClearStateCommitHookForTesting(unused -> {});
        fixture.registry.retry();
        fixture.executor.all();
        assertThrows(ExecutionException.class, () -> await(fixture.registry.whenIdle()));
        await(fixture.registry.whenIdle());
        assertThat(scope.value()).isSameInstanceAs(value);
        assertThat(value.isCleared()).isTrue();
        assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.ALL);
      }
    }
  }

  private static final class NativeAccess implements MutationAccess {
    final RuleConfiguredTargetValue value;
    int clears;
    int reads;

    NativeAccess(RuleConfiguredTargetValue value) {
      this.value = value;
    }

    @Override
    public MutableGeneration identity() {
      throw new UnsupportedOperationException("Native bridge does not inspect or replace identity");
    }

    @Override
    public void checkReadable() {
      assertThat(Thread.holdsLock(value)).isFalse();
      reads++;
    }

    @Override
    public void clear(ClearState state) {
      assertThat(Thread.holdsLock(value)).isFalse();
      clears++;
      ConfiguredTargetValueMutation.apply(value, this, state);
    }
  }

  @Test
  public void nativeActionsAndUnboundClearBehaviorSurviveAndLateBindingIsRefused()
      throws Exception {
    sourceFiles();
    var target = (RuleConfiguredTarget) getConfiguredTarget("//mutation:producer");
    var original =
        (RuleConfiguredTargetValue)
            skyframeExecutor
                .getEvaluator()
                .getExistingValue(ConfiguredTargetKey.fromConfiguredTarget(target));
    var actions = original.getActions();
    assertThat(actions).isNotEmpty();
    original.clear(false);
    assertThat(original.getConfiguredTarget()).isSameInstanceAs(target);
    assertThat(original.getTransitivePackages()).isNull();
    assertThat(original.isCleared()).isFalse();
    assertThrows(
        IllegalStateException.class,
        () -> ConfiguredTargetValueMutation.bind(original, new NativeAccess(original)));
    original.clear(true);
    assertThat(original.getConfiguredTarget()).isNull();
    assertThat(original.getActions()).isSameInstanceAs(actions);
    var bound = new RuleConfiguredTargetValue(target, null);
    var access = new NativeAccess(bound);
    ConfiguredTargetValueMutation.bind(bound, access);
    bound.clear(true);
    bound.clear(false);
    assertThat(bound.isCleared()).isTrue();
    assertThat(bound.getActions()).isSameInstanceAs(actions);
    assertThat(access.clears).isEqualTo(2);
  }

  @Test
  public void nativeBindingAndBypassRequireTheExactCapabilityWithoutRecursiveCallbacks()
      throws Exception {
    var prepared = prepare();
    var value = codec().read(prepared.bytes());
    var first = new NativeAccess(value);
    var other = new NativeAccess(value);
    ConfiguredTargetValueMutation.bind(value, first);
    ConfiguredTargetValueMutation.bind(value, first);
    assertThrows(
        IllegalStateException.class, () -> ConfiguredTargetValueMutation.bind(value, other));
    assertThrows(
        IllegalStateException.class,
        () -> ConfiguredTargetValueMutation.apply(value, other, ClearState.ALL));
    assertThat(value.getConfiguredTarget()).isNotNull();
    assertThat(value.getTransitivePackages()).isNotNull();
    value.clear(false);
    assertThat(first.clears).isEqualTo(1);
    assertThat(value.getConfiguredTarget()).isNotNull();
    assertThat(value.getTransitivePackages()).isNull();
    ConfiguredTargetValueMutation.apply(value, first, ClearState.ALL);
    assertThat(first.clears).isEqualTo(1);
    assertThat(value.isCleared()).isTrue();
    assertThat(first.reads).isEqualTo(5);
  }

  @Test
  public void externallyLockedNativeReadsAndClearsFailBeforeEnteringTheCell() throws Exception {
    var prepared = prepare();
    try (var fixture = new Fixture(prepared.bytes());
        var scope = fixture.registry.admit(fixture.identity, RESIDENT_BYTES)) {
      fixture.executor.all();
      var value = scope.value();
      value.clear(false);
      var entered = new CountDownLatch(1);
      fixture.physicalEntered = entered;
      var failure = new AtomicReference<Throwable>();
      var worker =
          new Thread(
              () -> {
                try {
                  fixture.executor.all();
                } catch (Throwable e) {
                  failure.set(e);
                }
              },
              "native-mutation-lock-test");
      synchronized (value) {
        worker.start();
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        // The worker owns the cell and awaits this native monitor. These calls must not take it.
        assertThrows(IllegalStateException.class, value::getConfiguredTarget);
        assertThrows(IllegalStateException.class, value::getTransitivePackages);
        assertThrows(IllegalStateException.class, value::isCleared);
        assertThrows(IllegalStateException.class, () -> value.clear(true));
      }
      worker.join(TimeUnit.SECONDS.toMillis(10));
      assertThat(worker.isAlive()).isFalse();
      assertThat(failure.get()).isNull();
      assertThat(value.isCleared()).isFalse();
      assertThat(value.getTransitivePackages()).isNull();
      assertThat(fixture.store.readClearState(fixture.identity)).isEqualTo(ClearState.PACKAGES);
    }
  }

  private static <T> T await(ListenableFuture<T> future) throws Exception {
    return future.get(10, TimeUnit.SECONDS);
  }
}
