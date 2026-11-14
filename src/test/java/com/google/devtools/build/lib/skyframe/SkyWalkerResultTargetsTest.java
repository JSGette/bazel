// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedSet;
import com.google.devtools.build.lib.analysis.TopLevelArtifactContext;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.WalkableGraph;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Post-evaluation ownership survives failed cleanup and prevents overlapping command owners. */
@RunWith(JUnit4.class)
public final class SkyWalkerResultTargetsTest {
  private static final BuildConfigurationKey CONFIGURATION =
      BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of()));
  private static final TopLevelArtifactContext ARTIFACTS =
      new TopLevelArtifactContext(false, ImmutableSortedSet.of("default"), false, false);
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Test
  public void configurationResultLeaseRetainsExactGraphValueUntilCommandClose() throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      var configuration = new TestLease(mock(SkyValue.class));
      when(fixture.graph.acquireValue(CONFIGURATION)).thenReturn(configuration);
      assertThat(fixture.owner().acquireResultValue(CONFIGURATION, fixture.graph))
          .isSameInstanceAs(configuration.value);
      assertThat(configuration.released).isFalse();
      fixture.owner().close();
      assertThat(configuration.releases.get()).isEqualTo(1);
      assertThat(fixture.leases.getFirst().released).isTrue();
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void missingGraphResultPreservesNullableContractAndDoesNotCloseOwner() throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      assertThat(fixture.owner().acquireResultValue(CONFIGURATION, fixture.graph)).isNull();
      assertThat(fixture.owner().isClosing()).isFalse();
      assertThat(fixture.leases.getFirst().released).isFalse();
      fixture.owner().close();
      assertThat(fixture.leases.getFirst().releases.get()).isEqualTo(1);
    }
  }

  @Test
  public void interruptedGraphResultRetiresPriorPinsAndPreservesCleanupFailure() throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      TestLease previous = fixture.leases.getFirst();
      previous.failuresBeforeRelease = 1;
      var interruption = new InterruptedException("interrupted configuration hydration");
      when(fixture.graph.acquireValue(CONFIGURATION)).thenThrow(interruption);
      assertThat(
              assertThrows(
                  InterruptedException.class,
                  () -> fixture.owner().acquireResultValue(CONFIGURATION, fixture.graph)))
          .isSameInstanceAs(interruption);
      assertThat(interruption.getSuppressed()).asList().containsExactly(previous.failure);
      assertThat(fixture.owner().isClosed()).isFalse();
      fixture.owner().close();
      assertThat(previous.releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void targetResultLeaseRetiresWithPackagePinsAndSurvivesFailedCleanup() throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      var target = new TestLease(mock(SkyValue.class));
      var driver = mock(BuildDriverValue.class);
      when(driver.acquireWrappedValueForResult()).thenReturn(target);
      assertThat(fixture.owner().acquireResultValue(driver)).isSameInstanceAs(target.value);
      target.failuresBeforeRelease = 1;
      assertThat(assertThrows(IllegalStateException.class, fixture.owner()::close))
          .isSameInstanceAs(target.failure);
      assertThat(fixture.leases.getFirst().released).isTrue();
      assertThat(target.released).isFalse();
      assertThat(fixture.owner().isClosed()).isFalse();
      fixture.owner().close();
      assertThat(target.releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test(timeout = 30000)
  public void targetAcquisitionArrivingAfterCommandCloseIsOwnedBeforeRejection() throws Exception {
    try (var fixture = new Fixture(0);
        var worker = Executors.newSingleThreadExecutor()) {
      var target = new TestLease(mock(SkyValue.class));
      var driver = mock(BuildDriverValue.class);
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      when(driver.acquireWrappedValueForResult())
          .thenAnswer(
              invocation -> {
                assertThat(Thread.holdsLock(fixture.owner())).isFalse();
                entered.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                return target;
              });
      var pending = worker.submit(() -> fixture.owner().acquireResultValue(driver));
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        fixture.owner().close();
        assertThat(fixture.owner().isClosed()).isFalse();
        assertThat(fixture.store.isClosedForTesting()).isFalse();
      } finally {
        release.countDown();
      }
      assertThat(assertThrows(ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS)))
          .hasCauseThat()
          .hasMessageThat()
          .contains("outlived their command");
      assertThat(target.releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void commandCloseDuringTargetDereferencePreventsPublicationAndPreservesCleanupFailure()
      throws Exception {
    try (var fixture = new Fixture(0)) {
      var target = new TestLease(mock(SkyValue.class));
      target.failuresBeforeRelease = 1;
      target.beforeValue =
          () -> {
            assertThat(Thread.holdsLock(fixture.owner())).isFalse();
            fixture.owner().close();
            assertThat(target.released).isFalse();
          };
      var driver = mock(BuildDriverValue.class);
      when(driver.acquireWrappedValueForResult()).thenReturn(target);
      var failure =
          assertThrows(
              IllegalStateException.class, () -> fixture.owner().acquireResultValue(driver));
      assertThat(failure).hasMessageThat().contains("outlived their command");
      assertThat(failure.getSuppressed()).asList().containsExactly(target.failure);
      assertThat(fixture.owner().isClosed()).isFalse();
      fixture.owner().close();
      assertThat(target.releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void failedPinSurvivesStoreClosureWhileSuccessfulSiblingsRelease() throws Exception {
    try (var fixture = new Fixture(2)) {
      fixture.load();
      TestLease first = fixture.leases.get(0);
      TestLease sibling = fixture.leases.get(1);
      first.failuresBeforeRelease = -1;
      assertThat(assertThrows(IllegalStateException.class, fixture.owner()::close))
          .isSameInstanceAs(first.failure);
      assertThat(first.released).isFalse();
      assertThat(sibling.released).isTrue();
      assertThat(fixture.store.isClosedForTesting()).isTrue();
      assertThat(fixture.owner().isClosed()).isFalse();
      first.failuresBeforeRelease = 0;
      fixture.owner().close();
      assertThat(first.releases.get()).isEqualTo(1);
      assertThat(first.attempts.get()).isEqualTo(2);
      assertThat(sibling.attempts.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void nextCommandRetriesTransientFailureBeforeInstallingItsOwner() throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      SkyframeExecutor executor = mock(SkyframeExecutor.class, CALLS_REAL_METHODS);
      executor.setSkyWalkerRequest(fixture.request);
      executor.setSkyWalkerRequest(null);
      fixture.leases.get(0).failuresBeforeRelease = 1;
      assertThrows(IllegalStateException.class, executor::finishSkyWalkerResultTargets);
      assertThat(executor.getSkyWalkerResultTargetsForTesting()).isSameInstanceAs(fixture.owner());
      SkyWalkerRequest next = request();
      executor.setSkyWalkerRequest(next);
      assertThat(fixture.owner().isClosed()).isTrue();
      assertThat(executor.getSkyWalkerRequest()).isSameInstanceAs(next);
      assertThat(executor.getSkyWalkerResultTargetsForTesting())
          .isSameInstanceAs(next.resultTargets());
      executor.setSkyWalkerRequest(null);
      executor.finishSkyWalkerResultTargets();
      assertThat(executor.getSkyWalkerResultTargetsForTesting()).isNull();
    }
  }

  @Test
  public void permanentFailureBlocksEveryNewOwnerAndActiveCommandsAreNeverRetiredByReplacement()
      throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      SkyframeExecutor executor = mock(SkyframeExecutor.class, CALLS_REAL_METHODS);
      executor.setSkyWalkerRequest(fixture.request);
      assertThrows(IllegalStateException.class, () -> executor.setSkyWalkerRequest(request()));
      assertThat(fixture.leases.get(0).attempts.get()).isEqualTo(0);
      executor.setSkyWalkerRequest(null);
      fixture.leases.get(0).failuresBeforeRelease = -1;
      assertThrows(IllegalStateException.class, executor::finishSkyWalkerResultTargets);
      for (int i = 0; i < 3; i++) {
        assertThat(
                assertThrows(
                    IllegalStateException.class, () -> executor.setSkyWalkerRequest(request())))
            .isSameInstanceAs(fixture.leases.get(0).failure);
        assertThat(executor.getSkyWalkerRequest()).isNull();
        assertThat(executor.getSkyWalkerResultTargetsForTesting())
            .isSameInstanceAs(fixture.owner());
      }
      assertThat(fixture.leases.get(0).released).isFalse();
      fixture.leases.get(0).failuresBeforeRelease = 0;
      executor.finishSkyWalkerResultTargets();
      assertThat(executor.getSkyWalkerResultTargetsForTesting()).isNull();
    }
  }

  @Test
  public void failedHandoffKeepsPrimaryFailureAndRetainsItsFailedCleanup() throws Exception {
    try (var fixture = new Fixture(2)) {
      TestLease first = fixture.leases.get(0);
      first.failuresBeforeRelease = 1;
      var primary = new IllegalStateException("injected graph acquisition failure");
      when(fixture.graph.acquireValue(fixture.labels.get(1).getPackageIdentifier()))
          .thenThrow(primary);
      assertThat(assertThrows(IllegalStateException.class, fixture::load))
          .isSameInstanceAs(primary);
      assertThat(primary.getSuppressed()).asList().containsExactly(first.failure);
      assertThat(first.released).isFalse();
      assertThat(fixture.owner().isClosing()).isTrue();
      assertThat(fixture.owner().isClosed()).isFalse();
      assertThat(fixture.store.isClosedForTesting()).isTrue();
      assertThrows(IllegalStateException.class, fixture::load);
      fixture.owner().close();
      assertThat(first.releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void closeAfterReleaseFailureIsAmbiguousUntilIdempotentRetrySucceeds() throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      TestLease lease = fixture.leases.get(0);
      lease.failAfterRelease = true;
      assertThat(assertThrows(IllegalStateException.class, fixture.owner()::close))
          .isSameInstanceAs(lease.failure);
      assertThat(lease.released).isTrue();
      assertThat(fixture.owner().isClosed()).isFalse();
      fixture.owner().close();
      assertThat(lease.releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test(timeout = 30000)
  public void concurrentAndReentrantCloseNeverHoldOwnerMonitorOrCloseOnePinTwice()
      throws Exception {
    try (var fixture = new Fixture(1);
        var threads = Executors.newFixedThreadPool(2)) {
      fixture.load();
      TestLease lease = fixture.leases.get(0);
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      lease.beforeClose =
          () -> {
            assertThat(Thread.holdsLock(fixture.owner())).isFalse();
            fixture.owner().close();
            entered.countDown();
            try {
              assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException failure) {
              throw new AssertionError(failure);
            }
          };
      var first = threads.submit(fixture.owner()::close);
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        threads.submit(fixture.owner()::close).get(10, TimeUnit.SECONDS);
        assertThat(lease.attempts.get()).isEqualTo(1);
        assertThat(fixture.owner().isClosed()).isFalse();
      } finally {
        release.countDown();
      }
      first.get(10, TimeUnit.SECONDS);
      assertThat(lease.releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test(timeout = 30000)
  public void acquisitionArrivingAfterCloseIsStillOwnedAndRetired() throws Exception {
    try (var fixture = new Fixture(1);
        var thread = Executors.newSingleThreadExecutor()) {
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      when(fixture.graph.acquireValue(fixture.labels.get(0).getPackageIdentifier()))
          .thenAnswer(
              invocation -> {
                assertThat(Thread.holdsLock(fixture.owner())).isFalse();
                entered.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                return fixture.leases.get(0);
              });
      var loading = thread.submit(fixture::load);
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        fixture.owner().close();
        assertThat(fixture.owner().isClosed()).isFalse();
      } finally {
        release.countDown();
      }
      assertThat(assertThrows(ExecutionException.class, () -> loading.get(10, TimeUnit.SECONDS)))
          .hasCauseThat()
          .hasMessageThat()
          .contains("outlived their command");
      assertThat(fixture.leases.get(0).releases.get()).isEqualTo(1);
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void closeDefersPinRetirementUntilTheActiveHandoffFinishesUsingItsValue()
      throws Exception {
    try (var fixture = new Fixture(1);
        var thread = Executors.newSingleThreadExecutor()) {
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      TestLease lease = fixture.leases.get(0);
      lease.beforeValue =
          () -> {
            entered.countDown();
            try {
              assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException failure) {
              throw new AssertionError(failure);
            }
          };
      var loading = thread.submit(fixture::load);
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        fixture.owner().close();
        assertThat(fixture.owner().isClosing()).isTrue();
        assertThat(fixture.owner().isClosed()).isFalse();
        assertThat(fixture.store.isClosedForTesting()).isFalse();
        assertThat(lease.released).isFalse();
        assertThat(lease.attempts.get()).isEqualTo(0);
      } finally {
        release.countDown();
      }
      assertThat(assertThrows(ExecutionException.class, () -> loading.get(10, TimeUnit.SECONDS)))
          .hasCauseThat()
          .hasMessageThat()
          .contains("outlived their command");
      assertThat(lease.releases.get()).isEqualTo(1);
      assertThat(fixture.store.isClosedForTesting()).isTrue();
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  @Test
  public void leaseAndStoreFailuresBothRetainOwnershipUntilTheirSuccessfulRetry() throws Exception {
    try (var fixture = new Fixture(1)) {
      fixture.load();
      fixture.leases.get(0).failuresBeforeRelease = 1;
      var once = new AtomicBoolean(true);
      fixture.store.setCleanupHookForTesting(
          () -> {
            if (once.getAndSet(false)) {
              throw new IOException("injected store cleanup failure");
            }
            return null;
          });
      var failure = assertThrows(IllegalStateException.class, fixture.owner()::close);
      assertThat(failure).isSameInstanceAs(fixture.leases.get(0).failure);
      assertThat(failure.getSuppressed()).hasLength(1);
      assertThat(fixture.owner().isClosed()).isFalse();
      assertThat(fixture.store.isClosedForTesting()).isFalse();
      fixture.owner().close();
      assertThat(fixture.leases.get(0).releases.get()).isEqualTo(1);
      assertThat(fixture.store.isClosedForTesting()).isTrue();
      assertThat(fixture.owner().isClosed()).isTrue();
    }
  }

  private static SkyWalkerRequest request() throws Exception {
    return new SkyWalkerRequest(List.of("//p0:t"), PathFragment.EMPTY_FRAGMENT, 2, false, false);
  }

  private final class Fixture implements AutoCloseable {
    final SkyWalkerRequest request = request();
    final SkyWalkerRequestStore store;
    final WalkableGraph graph = mock(WalkableGraph.class);
    final List<TestLease> leases = new ArrayList<>();
    final List<Label> labels = new ArrayList<>();

    Fixture(int packageCount) throws Exception {
      request.configure(CONFIGURATION, ARTIFACTS, false, false);
      request.prepareInvocation(temporary.getRoot().toPath(), List.of());
      store = (SkyWalkerRequestStore) request.completionLedger();
      store.ready().get(10, TimeUnit.SECONDS);
      store.claim(request.invocationId());
      for (int i = 0; i < packageCount; i++) {
        Label label = Label.parseCanonicalUnchecked("//p" + i + ":t");
        labels.add(label);
        Package pkg = mock(Package.class);
        Target target = mock(Target.class);
        when(target.getLabel()).thenReturn(label);
        when(pkg.getTarget("t")).thenReturn(target);
        TestLease lease = new TestLease(new PackageValue(pkg));
        leases.add(lease);
        when(graph.acquireValue(label.getPackageIdentifier())).thenReturn(lease);
        store
            .admit(
                BuildDriverKey.ofConfiguredTarget(
                    ConfiguredTargetKey.builder()
                        .setLabel(label)
                        .setConfigurationKey(CONFIGURATION)
                        .build(),
                    ARTIFACTS,
                    true,
                    false,
                    false,
                    false))
            .get(10, TimeUnit.SECONDS);
      }
    }

    SkyWalkerRequest.ResultTargets owner() {
      return request.resultTargets();
    }

    ImmutableMap<Label, Target> load() throws InterruptedException {
      return request.targets(graph);
    }

    @Override
    public void close() {
      for (TestLease lease : leases) {
        lease.failuresBeforeRelease = 0;
        lease.beforeClose = () -> {};
      }
      owner().close();
    }
  }

  private static final class TestLease implements SkyValueReference.Lease {
    final SkyValue value;
    final IllegalStateException failure = new IllegalStateException("injected pin cleanup failure");
    final AtomicInteger attempts = new AtomicInteger();
    final AtomicInteger releases = new AtomicInteger();
    int failuresBeforeRelease;
    boolean failAfterRelease;
    volatile boolean released;
    Runnable beforeClose = () -> {};
    Runnable beforeValue = () -> {};

    TestLease(SkyValue value) {
      this.value = value;
    }

    @Override
    public SkyValue value() {
      beforeValue.run();
      assertThat(released).isFalse();
      return value;
    }

    @Override
    public void close() {
      attempts.incrementAndGet();
      beforeClose.run();
      if (released) {
        return;
      }
      if (failuresBeforeRelease != 0) {
        if (failuresBeforeRelease > 0) {
          failuresBeforeRelease--;
        }
        throw failure;
      }
      released = true;
      releases.incrementAndGet();
      if (failAfterRelease) {
        throw failure;
      }
    }
  }
}
