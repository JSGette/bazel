// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableSortedSet;
import com.google.common.eventbus.EventBus;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.analysis.TopLevelArtifactContext;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.buildtool.ExecutionProgressReceiver;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.TopLevelStatusEvents.TopLevelTargetBuiltEvent;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.skyframe.EvaluationProgressReceiver.EvaluationState;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Build-driver completion owns references; only coordinator result reads resolve their payloads.
 */
@RunWith(JUnit4.class)
public final class BuildDriverValueTest {
  private static final ConfiguredTargetKey CANONICAL =
      ConfiguredTargetKey.builder()
          .setLabel(Label.parseCanonicalUnchecked("//test:canonical"))
          .setConfigurationKey(BuildConfigurationKey.create(BuildOptions.builder().build()))
          .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:chosen"))
          .setShouldApplyRuleTransition(false)
          .build();
  private static final ConfiguredTargetKey ALIAS =
      ConfiguredTargetKey.builder().setLabel(Label.parseCanonicalUnchecked("//test:alias")).build();

  @Test
  public void commandResultOwnerKeepsTheExactDriverScopeUntilFinalCleanup() throws Exception {
    var reference = new ScopedReference();
    var driver = new BuildDriverValue(value(CANONICAL), reference, false);
    var restored = value(CANONICAL);
    reference.restore(restored);
    try (var owner = new SkyWalkerRequest.ResultTargets()) {
      assertThat(owner.acquireResultValue(driver)).isSameInstanceAs(restored);
      assertThat(reference.scopes).isEqualTo(1);
      assertThat(reference.leaseCloses).isEqualTo(0);
      assertThat(reference.scopeCloses).isEqualTo(0);
      owner.close();
      assertThat(reference.leaseCloses).isEqualTo(1);
      assertThat(reference.scopeCloses).isEqualTo(1);
      assertThrows(IllegalStateException.class, () -> owner.acquireResultValue(driver));
    }
    assertThat(reference.scopes).isEqualTo(1);
  }

  @Test
  public void directDriverResultLeaseRetainsItsValueOnlyUntilClose() throws Exception {
    var original = value(CANONICAL);
    var driver = new BuildDriverValue(original, false);
    var lease = driver.acquireWrappedValueForResult();
    assertThat(lease.value()).isSameInstanceAs(original);
    lease.close();
    lease.close();
    assertThrows(IllegalStateException.class, lease::value);
    assertThat(driver.getWrappedSkyValue()).isSameInstanceAs(original);
  }

  @Test
  public void workerCompletionUsesCanonicalKeyWithoutReadingRetainedValue() {
    var reference = new ScopedReference();
    var driver = new BuildDriverValue(value(CANONICAL), reference, false);
    var events = new ArrayList<TopLevelTargetBuiltEvent>();
    var bus = eventBus(events);

    new ExecutionProgressReceiver(0, bus)
        .evaluated(driverKey(), EvaluationState.SUCCESS_VERSION_CHANGED, driver, null, null);

    assertThat(events).containsExactly(TopLevelTargetBuiltEvent.create(CANONICAL));
    assertThat(driver.getConfiguredTargetKey()).isEqualTo(CANONICAL);
    assertThat(reference.scopes).isEqualTo(0);
    assertThrows(IllegalStateException.class, driver::getWrappedSkyValue);
    assertThat(reference.scopes).isEqualTo(0);
  }

  @Test
  public void skippedCompletionDoesNotReadOrEmitBuiltEvent() {
    var reference = new ScopedReference();
    var driver = new BuildDriverValue(value(CANONICAL), reference, true);
    var events = new ArrayList<TopLevelTargetBuiltEvent>();

    new ExecutionProgressReceiver(0, eventBus(events))
        .evaluated(driverKey(), EvaluationState.SUCCESS_VERSION_CHANGED, driver, null, null);

    assertThat(events).isEmpty();
    assertThat(driver.isSkipped()).isTrue();
    assertThat(reference.scopes).isEqualTo(0);
  }

  @Test
  public void coordinatorReadWaitsForHydrationThenClosesLeaseAndIndependentScope()
      throws Exception {
    var reference = new ScopedReference();
    var driver = new BuildDriverValue(value(CANONICAL), reference, false);
    var restored = value(CANONICAL);
    var executor = Executors.newSingleThreadExecutor();
    try {
      var read = executor.submit(driver::readWrappedValueForResult);
      assertThat(reference.requested.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(read.isDone()).isFalse();
      reference.restore(restored);
      assertThat(read.get(10, TimeUnit.SECONDS)).isSameInstanceAs(restored);
      assertThat(reference.scopes).isEqualTo(1);
      assertThat(reference.leaseCloses).isEqualTo(1);
      assertThat(reference.scopeCloses).isEqualTo(1);
    } finally {
      reference.ready.setException(new IOException("test cleanup"));
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  public void failedCoordinatorReadPreservesCauseAndClosesIndependentScope() {
    var reference = new ScopedReference();
    var driver = new BuildDriverValue(value(CANONICAL), reference, false);
    var failure = new IOException("injected retained target failure");
    reference.ready.setException(failure);

    var thrown =
        assertThrows(
            SkyValueReference.UnavailableException.class, driver::readWrappedValueForResult);

    assertThat(thrown).hasCauseThat().isSameInstanceAs(failure);
    assertThat(reference.scopeCloses).isEqualTo(1);
    assertThat(reference.leaseCloses).isEqualTo(0);
  }

  @Test
  public void exactAliasReferenceDelegatesCoordinatorScopeToCanonicalGeneration() {
    var reference = new ScopedReference();
    var alias = new ConfiguredTargetValueReference(ALIAS, CANONICAL, reference);
    var driver = new BuildDriverValue(value(CANONICAL), alias, false);
    var restored = value(CANONICAL);
    reference.restore(restored);

    assertThat(driver.getConfiguredTargetKey()).isEqualTo(CANONICAL);
    assertThat(driver.readWrappedValueForResult()).isSameInstanceAs(restored);
    assertThat(reference.scopes).isEqualTo(1);
    assertThat(reference.scopeCloses).isEqualTo(1);
    assertThat(reference.leaseCloses).isEqualTo(1);
  }

  @Test
  public void exclusiveResultReturnsHydratedTargetInsteadOfOriginalTarget() {
    var reference = new ScopedReference();
    var original = value(CANONICAL);
    var driver = new ExclusiveTestBuildDriverValue(original, reference);
    var restored = value(CANONICAL);
    reference.restore(restored);

    assertThrows(IllegalStateException.class, driver::getExclusiveTestConfiguredTarget);
    assertThat(driver.readExclusiveTestConfiguredTargetForResult())
        .isSameInstanceAs(restored.getConfiguredTarget());
    assertThat(driver.readExclusiveTestConfiguredTargetForResult())
        .isNotSameInstanceAs(original.getConfiguredTarget());
    assertThat(driver.isSkipped()).isFalse();
    assertThat(driver.getConfiguredTargetKey()).isEqualTo(CANONICAL);
    assertThat(reference.scopes).isEqualTo(2);
    assertThat(reference.scopeCloses).isEqualTo(2);
    assertThat(reference.leaseCloses).isEqualTo(2);
    assertThrows(IllegalStateException.class, driver::getWrappedSkyValue);
  }

  @Test
  public void exclusiveReferenceDoesNotRetainOriginalValueOrTarget() {
    var reference = new ScopedReference();
    var original = exclusiveOriginal(reference);
    GcFinalization.awaitClear(original.value());
    GcFinalization.awaitClear(original.target());
    var restored = value(CANONICAL);
    reference.restore(restored);
    assertThat(original.driver().readExclusiveTestConfiguredTargetForResult())
        .isSameInstanceAs(restored.getConfiguredTarget());
    assertThat(reference.scopeCloses).isEqualTo(1);
  }

  private record ExclusiveOriginal(
      ExclusiveTestBuildDriverValue driver,
      WeakReference<ConfiguredTargetValue> value,
      WeakReference<ConfiguredTarget> target) {}

  private static ExclusiveOriginal exclusiveOriginal(ScopedReference reference) {
    // Keep this GC proof independent of Mockito's per-thread last-invocation bookkeeping.
    // JDK proxies cache their classes, not these handler instances or their captured targets.
    var target =
        (ConfiguredTarget)
            Proxy.newProxyInstance(
                ConfiguredTarget.class.getClassLoader(),
                new Class<?>[] {ConfiguredTarget.class},
                (proxy, method, arguments) ->
                    switch (method.getName()) {
                      case "unwrapIfMerged" -> proxy;
                      case "getLookupKey" -> CANONICAL;
                      default -> throw new AssertionError(method);
                    });
    var original =
        (ConfiguredTargetValue)
            Proxy.newProxyInstance(
                ConfiguredTargetValue.class.getClassLoader(),
                new Class<?>[] {ConfiguredTargetValue.class},
                (proxy, method, arguments) -> {
                  if (method.getName().equals("getConfiguredTarget")) {
                    return target;
                  }
                  throw new AssertionError(method);
                });
    return new ExclusiveOriginal(
        new ExclusiveTestBuildDriverValue(original, reference),
        new WeakReference<>(original),
        new WeakReference<>(target));
  }

  @Test
  public void borrowedTargetExclusiveAndNonTargetValuesKeepExistingAccess() {
    var configured = value(CANONICAL);
    var driver = new BuildDriverValue(configured, false);
    var exclusive = new ExclusiveTestBuildDriverValue(configured, null);
    SkyValue aspect = mock(SkyValue.class);
    var aspectDriver = new BuildDriverValue(aspect, false);

    assertThat(driver.getWrappedSkyValue()).isSameInstanceAs(configured);
    assertThat(driver.readWrappedValueForResult()).isSameInstanceAs(configured);
    assertThat(driver.getConfiguredTargetKey()).isEqualTo(CANONICAL);
    assertThat(exclusive.getWrappedSkyValue()).isSameInstanceAs(configured);
    assertThat(exclusive.getExclusiveTestConfiguredTarget())
        .isSameInstanceAs(configured.getConfiguredTarget());
    assertThat(exclusive.readExclusiveTestConfiguredTargetForResult())
        .isSameInstanceAs(configured.getConfiguredTarget());
    assertThat(aspectDriver.getWrappedSkyValue()).isSameInstanceAs(aspect);
    assertThat(aspectDriver.readWrappedValueForResult()).isSameInstanceAs(aspect);
  }

  private static ConfiguredTargetValue value(ConfiguredTargetKey key) {
    var target = mock(ConfiguredTarget.class);
    when(target.unwrapIfMerged()).thenReturn(target);
    when(target.getLookupKey()).thenReturn(key);
    var value = mock(ConfiguredTargetValue.class);
    when(value.getConfiguredTarget()).thenReturn(target);
    return value;
  }

  private static BuildDriverKey driverKey() {
    return BuildDriverKey.ofConfiguredTarget(
        ALIAS,
        new TopLevelArtifactContext(false, ImmutableSortedSet.of(), false, false),
        true,
        false,
        false,
        false);
  }

  private static EventBus eventBus(ArrayList<TopLevelTargetBuiltEvent> events) {
    var bus = new EventBus();
    bus.register(
        new Object() {
          @Subscribe
          public void built(TopLevelTargetBuiltEvent event) {
            events.add(event);
          }
        });
    return bus;
  }

  /**
   * The original resolved target is never held here; a later read gets the supplied restoration.
   */
  private static final class ScopedReference implements SkyValueReference {
    private final SettableFuture<Void> ready = SettableFuture.create();
    private final CountDownLatch requested = new CountDownLatch(1);
    private volatile SkyValue resident;
    private int scopes;
    private int leaseCloses;
    private int scopeCloses;

    void restore(SkyValue value) {
      resident = value;
      ready.set(null);
    }

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    public ReadScope openReadScope() {
      scopes++;
      return new ReadScope() {
        private boolean closed;

        @Override
        public Lease acquireResident() {
          assertThat(closed).isFalse();
          if (resident == null) {
            return null;
          }
          return new Lease() {
            private final SkyValue value = resident;
            private boolean released;

            @Override
            public SkyValue value() {
              assertThat(released).isFalse();
              return value;
            }

            @Override
            public void close() {
              if (!released) {
                released = true;
                leaseCloses++;
              }
            }
          };
        }

        @Override
        public ListenableFuture<Void> requestResident() {
          requested.countDown();
          return ready;
        }

        @Override
        public ListenableFuture<Void> closeAsync() {
          if (!closed) {
            closed = true;
            scopeCloses++;
          }
          return Futures.immediateVoidFuture();
        }
      };
    }

    @Override
    public Lease acquireResident() {
      throw new AssertionError("Unscoped driver payload read");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("Unscoped driver payload hydration");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      throw new AssertionError("BuildDriver does not republish its dependency");
    }
  }
}
