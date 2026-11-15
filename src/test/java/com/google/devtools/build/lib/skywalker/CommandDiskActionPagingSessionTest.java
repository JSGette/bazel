// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.skyframe.DiskGraphSessionTestAccess;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Actual external graph ownership inside a command session; keys/other values stay opaque. */
@RunWith(JUnit4.class)
public final class CommandDiskActionPagingSessionTest {
  private static final ActionLookupData KEY =
      ActionLookupData.create(
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonicalUnchecked("//command:ordinary"))
              .setConfigurationKey(BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of())))
              .build(),
          0);
  private static final long BUFFER_BYTES = 8L << 20;
  private static final long BUDGET_BYTES =
      CommandDiskGraphSession.MINIMUM_BUDGET_BYTES
          + BUFFER_BYTES
          + CommandDiskGraphSession.ACTION_STORE_PENDING_BYTES;
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final Scratch scratch = new Scratch();

  private CommandDiskGraphSession open() throws Exception {
    var session =
        new CommandDiskGraphSession(
            temporary.getRoot().toPath(),
            BUDGET_BYTES,
            new CommandDiskGraphSession.ActionPaging(scratch.getFileSystem(), BUFFER_BYTES, 0));
    session.open();
    return session;
  }

  private ActionExecutionValue value() throws Exception {
    var root =
        ArtifactRoot.asDerivedRoot(
            scratch.resolve("/execroot"), ArtifactRoot.RootType.OUTPUT, "out");
    var output =
        DerivedArtifact.create(
            root, root.getExecPath().getRelative("result"), KEY.getActionLookupKey());
    output.setGeneratingActionKey(KEY);
    return ActionExecutionValue.create(
        ImmutableMap.<Artifact, FileArtifactValue>of(
            output, FileArtifactValue.createForNormalFile(new byte[] {1, 2, 3}, null, 7)),
        ImmutableMap.of(),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private record Published(
      SkyWalkerActionValuePager.Handle handle, WeakReference<ActionExecutionValue> payload) {}

  private Published publish(CommandDiskGraphSession session) throws Exception {
    var graph = session.backendForTesting();
    var entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(KEY)).get(KEY);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    var value = value();
    var handle = session.actionPager().register(KEY, value);
    var prepared = graph.prepareExternalValue(KEY, handle).get(30, TimeUnit.SECONDS);
    entry.setValue(prepared, IntVersion.of(1), null);
    assertThat(session.actionPager().find(KEY)).isNull();
    return new Published(handle, new WeakReference<>(value));
  }

  private void assertColdSqlRead(CommandDiskGraphSession session) throws Exception {
    var graph = session.backendForTesting();
    long before = graph.snapshot().payloadBytesRead();
    var entry = graph.get(null, Reason.OTHER, KEY);
    assertThat(entry.isDone()).isTrue();
    assertThat(entry.getVersion()).isEqualTo(IntVersion.of(1));
    var reference = (SkyValueReference) entry.getValueMaybeWithMetadataNonBlocking();
    assertThat(graph.snapshot().payloadBytesRead()).isGreaterThan(before);
    reference.requestResident().get(30, TimeUnit.SECONDS);
    try (var lease = reference.acquireResident()) {
      assertThat(lease).isNotNull();
      assertThat(lease.value()).isEqualTo(value());
    } finally {
      ((AutoCloseable) reference).close();
    }
  }

  @Test(timeout = 60000)
  public void payloadIsReclaimableAndLateSqlReadWorksWhileOriginalHandleRemainsOwned()
      throws Exception {
    var session = open();
    var ownership = session.claimEvaluator();
    try {
      var published = publish(session);
      GcFinalization.awaitDone(
          () ->
              published.handle().residencyForDiagnostics()
                  == SkyValueReference.Residency.NONRESIDENT);
      assertThat(session.snapshot().actions().pressureEvictions()).isGreaterThan(0);
      GcFinalization.awaitClear(published.payload());
      assertThat(session.snapshot().opaque().values()).isEqualTo(0);
      assertThat(session.snapshot().opaque().keyRepresentatives()).isGreaterThan(0);
      assertThat(session.snapshot().graph().activeDelegates()).isEqualTo(0);
      assertColdSqlRead(session);
      assertThat(session.snapshot().actions().deserializations()).isGreaterThan(0);
      assertThat(session.snapshot().actions().unsupportedValues()).isEqualTo(0);
      assertThat(session.snapshot().actions().failures()).isEqualTo(0);
      assertThat(published.handle().key()).isEqualTo(KEY);
    } finally {
      ownership.close();
      session.finishCommand();
    }
    assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(0);
    assertThat(session.snapshot().actionBuffers().usedBytes()).isEqualTo(0);
    assertThat(temporary.getRoot().list()).isEmpty();
  }

  @Test(timeout = 60000)
  public void releasedEvaluatorPreservesFinalObserverPagerAndOriginalHandleCanCollect()
      throws Exception {
    var session = open();
    var ownership = session.claimEvaluator();
    try {
      var originals = publishAndForget(session);
      ownership.close();
      for (WeakReference<?> original : originals) {
        GcFinalization.awaitClear(original);
      }
      assertThat(session.snapshot().evaluatorReleased()).isTrue();
      assertThat(session.snapshot().closed()).isFalse();
      assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(BUDGET_BYTES);
      assertThat(session.snapshot().actionBuffers().limitBytes()).isEqualTo(BUFFER_BYTES);
      assertThat(session.snapshot().declaredActionStorePendingBytes())
          .isEqualTo(CommandDiskGraphSession.ACTION_STORE_PENDING_BYTES);
      assertColdSqlRead(session);
    } finally {
      ownership.close();
      session.finishCommand();
    }
    assertThat(session.snapshot().closed()).isTrue();
  }

  private List<WeakReference<?>> publishAndForget(CommandDiskGraphSession session)
      throws Exception {
    var published = publish(session);
    return List.of(published.payload(), new WeakReference<>(published.handle()));
  }

  @Test(timeout = 60000)
  public void repeatedPhysicalCloseFailureKeepsExactPagerAndCapacityUntilRetry() throws Exception {
    var session = open();
    session.claimEvaluator().close();
    var pager = session.actionPager();
    var closes = DiskGraphSessionTestAccess.failPhysicalCloses(session.backendForTesting(), 2);
    assertThrows(IOException.class, session::finishCommand);
    assertThat(session.actionPager()).isSameInstanceAs(pager);
    assertThat(session.snapshot().closed()).isFalse();
    assertThat(session.snapshot().opaque().closed()).isFalse();
    assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(BUDGET_BYTES);
    session.finishCommand();
    assertThat(closes.get()).isEqualTo(3);
    assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(0);
    assertThat(temporary.getRoot().list()).isEmpty();
  }

  @Test
  public void actionCapacityCannotBeSilentlyAddedToUndersizedCommandBudget() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CommandDiskGraphSession(
                temporary.getRoot().toPath(),
                BUDGET_BYTES - 1,
                new CommandDiskGraphSession.ActionPaging(
                    scratch.getFileSystem(), BUFFER_BYTES, 0)));
    assertThat(temporary.getRoot().list()).isEmpty();
  }

  @Test
  public void lateModeAndBudgetChangesCannotReplaceTheAdmittedPager() throws Exception {
    var session = open();
    try {
      var pager = session.actionPager();
      assertThrows(IOException.class, () -> session.validateActionPaging(false, false, 0));
      assertThrows(IOException.class, () -> session.validateActionPaging(true, true, 0));
      assertThrows(IOException.class, () -> session.validateActionPaging(true, false, 1));
      assertThrows(IOException.class, () -> session.validatePagingBudget(BUFFER_BYTES + 1));
      session.validateActionPaging(true, false, 0);
      session.validatePagingBudget(BUFFER_BYTES);
      assertThat(session.actionPager()).isSameInstanceAs(pager);
    } finally {
      session.finishCommand();
    }
  }

  @Test(timeout = 60000)
  public void retirementDoesNotHoldSessionMonitorAcrossReentrantIoBudgetCallbacks()
      throws Exception {
    var session = open();
    session.claimEvaluator().close();
    var held = session.actionPagingBudget().tryAcquire(1);
    var commitEntered = new CountDownLatch(1);
    var releaseCommit = new CountDownLatch(1);
    var reentered = new AtomicBoolean();
    var closer = Executors.newSingleThreadExecutor();
    session
        .actionStoreForTesting()
        .setCommitHookForTesting(
            point -> {
              if (point == SqliteCompletionStore.CommitPoint.BEFORE_COMMIT) {
                commitEntered.countDown();
                try {
                  if (!releaseCommit.await(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to release native publication");
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
                held.close();
              }
            });
    try {
      var handle = session.actionPager().register(KEY, value());
      assertThat(commitEntered.await(30, TimeUnit.SECONDS)).isTrue();
      session
          .actionPagingBudget()
          .whenAvailable(BUFFER_BYTES)
          .addListener(
              () -> {
                assertThat(session.snapshot().closing()).isTrue();
                assertThat(session.actionPager()).isNotNull();
                assertThat(session.actionPagingBudget()).isNotNull();
                reentered.set(true);
              },
              MoreExecutors.directExecutor());
      var retirement =
          closer.submit(
              () -> {
                session.finishCommand();
                return null;
              });
      GcFinalization.awaitDone(() -> session.snapshot().closing());
      assertThrows(IOException.class, session::finishCommand);
      releaseCommit.countDown();
      retirement.get(30, TimeUnit.SECONDS);
      assertThat(reentered.get()).isTrue();
      assertThrows(SkyValueReference.UnavailableException.class, handle::acquireResident);
      assertThat(session.snapshot().closed()).isTrue();
      assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(0);
      assertThat(session.snapshot().actionBuffers().usedBytes()).isEqualTo(0);
    } finally {
      releaseCommit.countDown();
      held.close();
      closer.shutdownNow();
      assertThat(closer.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      session.finishCommand();
    }
  }
}
