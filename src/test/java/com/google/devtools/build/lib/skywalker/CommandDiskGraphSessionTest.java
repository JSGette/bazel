// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.DiskGraphSessionTestAccess;
import com.google.devtools.build.skyframe.EmittedEventState;
import com.google.devtools.build.skyframe.EvaluationProgressReceiver;
import com.google.devtools.build.skyframe.EventFilter;
import com.google.devtools.build.skyframe.GraphInconsistencyReceiver;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class CommandDiskGraphSessionTest {
  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private record Key(String name) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }
  }

  private record Payload(String text) implements SkyValue {}

  private CommandDiskGraphSession open() throws IOException {
    var session =
        new CommandDiskGraphSession(
            temporaryFolder.getRoot().toPath(), CommandDiskGraphSession.MINIMUM_BUDGET_BYTES);
    session.open();
    return session;
  }

  @Test
  public void evaluatorReleaseKeepsFinalObserverObjectsAndGraphUntilTerminalCommandRetirement()
      throws Exception {
    var session = open();
    var ownership = session.claimEvaluator();
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(),
            new SequencedRecordingDifferencer(),
            EvaluationProgressReceiver.NULL,
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            session.graph(),
            ownership);
    var key = new Key("original");
    var value = new Payload("exact original");
    var node = session.graph().createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    node.addReverseDepAndCheckIfDone(null);
    node.markRebuilding();
    node.setValue(value, IntVersion.of(1), null);
    assertThrows(IOException.class, session::finishCommand);
    evaluator.prepareForDiscard();
    evaluator.cleanupInterningPools();
    assertThat(session.evaluatorReleased()).isTrue();
    assertThat(session.snapshot().closed()).isFalse();
    assertThat(session.snapshot().reservedCapacityBytes())
        .isEqualTo(CommandDiskGraphSession.MINIMUM_BUDGET_BYTES);
    assertThat(node.getValue()).isSameInstanceAs(value);
    assertThat(session.graph().get(null, Reason.OTHER, key).getValue()).isSameInstanceAs(value);
    session.finishCommand();
    assertThat(session.snapshot().closed()).isTrue();
    assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(0);
    assertThat(session.snapshot().opaque().declaredPinBytes()).isEqualTo(0);
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, node::getVersion);
    assertThrows(IOException.class, session::open);
    assertThrows(IllegalStateException.class, session::claimEvaluator);
    session.finishCommand();
  }

  @Test
  public void failedPhysicalCloseRetainsExactGraphRegistryAndReservationsForRetry()
      throws Exception {
    var session = open();
    session.claimEvaluator().close();
    var closes = DiskGraphSessionTestAccess.failFirstPhysicalClose(session.backendForTesting());
    assertThrows(IOException.class, session::finishCommand);
    assertThat(session.snapshot().closing()).isTrue();
    assertThat(session.snapshot().closed()).isFalse();
    assertThat(session.snapshot().opaque().closed()).isFalse();
    assertThat(session.snapshot().reservedCapacityBytes())
        .isEqualTo(CommandDiskGraphSession.MINIMUM_BUDGET_BYTES);
    session.finishCommand();
    assertThat(closes.get()).isEqualTo(2);
    assertThat(session.snapshot().closed()).isTrue();
    assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(0);
  }

  @Test
  public void failedOpenStillOwnsAllocatedRegistryUntilExplicitRetirement() throws Exception {
    var parentFile = temporaryFolder.getRoot().toPath().resolve("not-a-directory");
    Files.writeString(parentFile, "owned test file");
    var session =
        new CommandDiskGraphSession(parentFile, CommandDiskGraphSession.MINIMUM_BUDGET_BYTES);
    assertThrows(IOException.class, session::open);
    assertThat(session.snapshot().reservedCapacityBytes())
        .isEqualTo(CommandDiskGraphSession.MINIMUM_BUDGET_BYTES);
    assertThrows(IOException.class, session::open);
    session.finishCommand();
    assertThat(session.snapshot().closed()).isTrue();
    assertThat(session.snapshot().reservedCapacityBytes()).isEqualTo(0);
    assertThat(Files.readString(parentFile)).isEqualTo("owned test file");
  }

  @Test
  public void freshCommandsHaveDistinctHandleAuthorityAndCannotShareEvaluatorOwnership()
      throws Exception {
    var first = open();
    var lease = first.claimEvaluator();
    assertThrows(IllegalStateException.class, first::claimEvaluator);
    var epoch = first.snapshot().opaque().epoch();
    lease.close();
    first.finishCommand();
    var second = open();
    assertThat(second.snapshot().opaque().epoch()).isNotEqualTo(epoch);
    second.finishCommand();
    assertThat(second.snapshot().closed()).isTrue();
  }

  @Test
  public void evaluatorReleaseFailureRetriesSameCallbackAndNeverReleasesTwiceAfterSuccess() {
    var attempts = new AtomicInteger();
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(),
            new SequencedRecordingDifferencer(),
            EvaluationProgressReceiver.NULL,
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            InMemoryGraph.create(false),
            () -> {
              if (attempts.incrementAndGet() == 1) {
                throw new IOException("injected exact-owner release failure");
              }
            });
    assertThrows(IllegalStateException.class, evaluator::cleanupInterningPools);
    assertThat(attempts.get()).isEqualTo(1);
    evaluator.cleanupInterningPools();
    evaluator.cleanupInterningPools();
    assertThat(attempts.get()).isEqualTo(2);
  }

  @Test
  public void undersizedBudgetFailsBeforeAllocatingCommandResources() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new CommandDiskGraphSession(temporaryFolder.getRoot().toPath(), 8L << 20));
    assertThat(temporaryFolder.getRoot().list()).isEmpty();
  }
}
