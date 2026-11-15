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
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.skywalker.BoundedOpaqueGraphCodec;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.GrowthLimits;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.Limits;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.NodeEntry.DependencyState;
import com.google.devtools.build.skyframe.NodeEntry.DirtyType;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyFunction.Environment.ClassToInstanceMapSkyKeyComputeState;
import com.google.devtools.build.skyframe.SkyFunction.Environment.SkyKeyComputeState;
import com.google.devtools.build.skyframe.SkyFunctionException.ReifiedSkyFunctionException;
import com.google.testing.junit.testparameterinjector.TestParameter;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Real GraphTest and ParallelEvaluator semantics over an experimental codec-limited disk graph. */
public final class DiskBackedProcessableGraphTest extends GraphTest {
  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private static final Limits LIMITS = new Limits(128L << 20, 1 << 16, 1 << 12);
  private DiskBackedProcessableGraph disk;
  private Path path;

  @Override
  protected void makeGraph() throws Exception {
    path = temporaryFolder.getRoot().toPath().resolve("graph.sqlite");
    disk = new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS);
    graph = disk;
  }

  @Override
  protected ProcessableGraph getGraph(Version version) {
    return disk;
  }

  @Override
  protected Version getStartingVersion() {
    return IntVersion.of(0);
  }

  @Override
  protected Version getNextVersion(Version version) {
    return ((IntVersion) version).next();
  }

  @Override
  protected int concurrentCreationKeyCount() {
    return 12;
  }

  @Override
  protected int concurrentCreationRepetitions() {
    return 2;
  }

  @Override
  protected int dirtyTransitionKeyCount() {
    return 32;
  }

  @After
  public void closeGraph() throws Exception {
    if (disk != null) {
      try {
        disk.close();
      } catch (IOException pending) {
        if (!pending.getMessage().contains("cleanup is pending")) {
          throw pending;
        }
        disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
        disk.close();
      }
    }
  }

  @Test
  public void doneReverseDependencyCapabilityDoesNotLoadOrReserveDiskEntry() throws Exception {
    SkyKey key = key("done-reverse-dependency-capability");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(key)).get(key);
    complete(entry, new StringValue("durable"), 1);
    reopen();
    NodeEntry restored = graph.get(null, Reason.OTHER, key);
    var before = disk.snapshot();

    assertThat(restored.retainsReverseDepsAfterDone()).isTrue();

    assertThat(disk.snapshot()).isEqualTo(before);
  }

  @Test
  public void nodeIdentityIsPureAndDecoratorRetainsCanonicalProxy() throws Exception {
    SkyKey key = key("decorated-node-identity");
    NodeEntry initial =
        graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(key)).get(key);
    complete(initial, new StringValue("durable"), 1);
    reopen();
    RetainedNodeDecorator retained = retainDecoratedNode(key);

    // The registry is weak, but a pending entry decorator strongly owns its delegate. Its token
    // must remain the canonical proxy, not an ephemeral NativeEntry reconstructed from disk.
    GcFinalization.awaitFullGc();
    NodeEntry proxy = retained.proxy().get();
    assertThat(proxy).isNotNull();
    var before = disk.snapshot();
    assertThat(retained.decorator().getNodeIdentity()).isSameInstanceAs(proxy);
    assertThat(retained.decorator().getNodeIdentity()).isSameInstanceAs(proxy);
    assertThat(proxy.getNodeIdentity()).isSameInstanceAs(proxy);
    assertThat(disk.snapshot()).isEqualTo(before);
    assertThat(graph.get(null, Reason.OTHER, key)).isSameInstanceAs(proxy);

    NodeEntry second =
        NotifyingHelper.makeNotifyingTransformer((unused, type, order, context) -> {})
            .transform(graph)
            .get(null, Reason.OTHER, key);
    assertThat(second).isNotSameInstanceAs(retained.decorator());
    before = disk.snapshot();
    assertThat(second.getNodeIdentity()).isSameInstanceAs(retained.decorator().getNodeIdentity());
    assertThat(disk.snapshot()).isEqualTo(before);
  }

  private record RetainedNodeDecorator(NodeEntry decorator, WeakReference<NodeEntry> proxy) {}

  private RetainedNodeDecorator retainDecoratedNode(SkyKey key) throws Exception {
    NodeEntry proxy = graph.get(null, Reason.OTHER, key);
    return new RetainedNodeDecorator(
        NotifyingHelper.makeNotifyingTransformer((unused, type, order, context) -> {})
            .transform(graph)
            .get(null, Reason.OTHER, key),
        new WeakReference<>(proxy));
  }

  @Test
  public void completedNodeAndKeyAreCollectibleAndLateLookupDoesNotReevaluate() throws Exception {
    List<WeakReference<?>> originals = publishCollectible();
    for (WeakReference<?> original : originals) {
      GcFinalization.awaitClear(original);
    }
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(disk.snapshot().liveWrappers()).isEqualTo(0);
    assertThat(disk.snapshot().reservedBytes()).isEqualTo(0);

    NodeEntry late = graph.get(null, Reason.OTHER, key("collectible"));
    assertThat(late.isDone()).isTrue();
    assertThat(late.getValue()).isEqualTo(new StringValue("durable"));
    assertThat(late.getVersion()).isEqualTo(IntVersion.of(1));
    assertThat(late.addReverseDepAndCheckIfDone(null)).isEqualTo(DependencyState.DONE);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  private List<WeakReference<?>> publishCollectible() throws Exception {
    SkyKey key = key("collectible");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(key)).get(key);
    StringValue value = new StringValue("durable");
    complete(entry, value, 1);
    return List.of(
        new WeakReference<>(entry), new WeakReference<>(key), new WeakReference<>(value));
  }

  @Test
  public void opaqueSqlRowRetainsOriginalUntilFinalRemoval() throws Exception {
    try (var fixture = new OpaqueGraphFixture(1, null)) {
      WeakReference<StringValue> original = publishOpaqueValue("payload", "opaque-original");
      byte[] descriptor = opaqueRows().get(0).descriptor();
      GcFinalization.awaitFullGc();
      assertOpaqueIdentity(fixture.codec, descriptor, original, "opaque-original");
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().pendingValueEncodings()).isEqualTo(0);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
      AtomicBoolean refundedOutsideMonitors = new AtomicBoolean();
      fixture
          .budget
          .whenAvailable(fixture.budget.snapshot().limitBytes())
          .addListener(
              () -> {
                assertThat(Thread.holdsLock(disk)).isFalse();
                assertThat(Thread.holdsLock(fixture.codec)).isFalse();
                assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(0);
                refundedOutsideMonitors.set(true);
              },
              MoreExecutors.directExecutor());

      disk.remove(key("opaque-original"));

      assertThat(refundedOutsideMonitors.get()).isTrue();
      assertThat(opaqueRows()).isEmpty();
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(0);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(0);
      GcFinalization.awaitClear(original);
      assertThrows(IOException.class, () -> fixture.codec.decodeValue(descriptor));
      // This collection happens while the command registry and graph are still open.
      assertThat(fixture.codec.snapshot().closed()).isFalse();
      assertThat(disk.isResourceClosedForTesting()).isFalse();
    }
  }

  @Test
  public void opaqueIdenticalValueInTwoSqlRowsSurvivesFirstRemoval() throws Exception {
    try (var fixture = new OpaqueGraphFixture(1, null)) {
      WeakReference<StringValue> original =
          publishOpaqueValue("shared", "opaque-shared-first", "opaque-shared-second");
      List<OpaqueRow> rows = opaqueRows();
      assertThat(rows).hasSize(2);
      assertThat(rows.get(0).descriptor()).isEqualTo(rows.get(1).descriptor());
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(2);

      disk.remove(key("opaque-shared-first"));
      GcFinalization.awaitFullGc();

      assertThat(opaqueRows()).hasSize(1);
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      assertOpaqueIdentity(
          fixture.codec, rows.get(1).descriptor(), original, "opaque-shared-second");
      disk.remove(key("opaque-shared-second"));
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(0);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(0);
      GcFinalization.awaitClear(original);
    }
  }

  @Test
  public void opaqueEqualButDistinctSqlValuesRetireIndependently() throws Exception {
    try (var fixture = new OpaqueGraphFixture(2, null)) {
      WeakReference<StringValue> first = publishOpaqueValue("equal", "opaque-equal-first");
      WeakReference<StringValue> second = publishOpaqueValue("equal", "opaque-equal-second");
      assertEqualDistinctOpaqueValues(first, second);
      List<OpaqueRow> rows = opaqueRows();
      assertThat(rows.get(0).descriptor()).isNotEqualTo(rows.get(1).descriptor());
      assertThat(fixture.codec.snapshot().values()).isEqualTo(2);
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(2);

      disk.remove(key("opaque-equal-first"));

      GcFinalization.awaitClear(first);
      assertOpaqueIdentity(fixture.codec, rows.get(1).descriptor(), second, "opaque-equal-second");
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      disk.remove(key("opaque-equal-second"));
      GcFinalization.awaitClear(second);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(0);
    }
  }

  @Test
  public void opaqueSqlSlotReuseRejectsRetiredDescriptor() throws Exception {
    try (var fixture = new OpaqueGraphFixture(1, null)) {
      WeakReference<StringValue> original = publishOpaqueValue("same", "opaque-reused");
      OpaqueRow first = opaqueRows().get(0);
      disk.remove(key("opaque-reused"));
      GcFinalization.awaitClear(original);

      WeakReference<StringValue> replacement = publishOpaqueValue("same", "opaque-reused");
      OpaqueRow second = opaqueRows().get(0);

      // A one-slot quota forces actual storage reuse. A fresh node incarnation and slot nonce
      // must not authorize the old descriptor even though the native values compare equal.
      assertThat(second.nodeId()).isNotEqualTo(first.nodeId());
      assertThat(second.descriptor()).isNotEqualTo(first.descriptor());
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThrows(IOException.class, () -> fixture.codec.decodeValue(first.descriptor()));
      assertOpaqueIdentity(fixture.codec, second.descriptor(), replacement, "opaque-reused");
      disk.remove(key("opaque-reused"));
      GcFinalization.awaitClear(replacement);
    }
  }

  @Test
  public void opaqueSuccessfulReplacementAndEqualityPruningKeepOneSqlOwner() throws Exception {
    try (var fixture = new OpaqueGraphFixture(2, null)) {
      WeakReference<StringValue> original = publishOpaqueValue("old", "opaque-pruned");
      byte[] oldDescriptor = opaqueRows().get(0).descriptor();

      WeakReference<StringValue> replacement =
          completeOpaqueReplacement("opaque-pruned", "replacement", 2);

      GcFinalization.awaitClear(original);
      assertThrows(IOException.class, () -> fixture.codec.decodeValue(oldDescriptor));
      byte[] replacementDescriptor = opaqueRows().get(0).descriptor();
      assertOpaqueIdentity(fixture.codec, replacementDescriptor, replacement, "opaque-pruned");
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);

      WeakReference<StringValue> equalButUnused =
          completeOpaqueReplacement("opaque-pruned", "replacement", 3);

      // Native equality pruning keeps the previous exact value, but still rewrites the SQL row.
      // Transferring then retiring that same slot must not remove or accumulate its row owner.
      GcFinalization.awaitClear(equalButUnused);
      assertThat(opaqueRows().get(0).descriptor()).isEqualTo(replacementDescriptor);
      assertOpaqueIdentity(fixture.codec, replacementDescriptor, replacement, "opaque-pruned");
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().pendingValueEncodings()).isEqualTo(0);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      disk.remove(key("opaque-pruned"));
      GcFinalization.awaitClear(replacement);
    }
  }

  @Test
  public void opaqueSqlReplacementRetiresOldOwnerEvenAfterPostCommitFailure() throws Exception {
    try (var fixture = new OpaqueGraphFixture(2, null)) {
      WeakReference<StringValue> original = publishOpaqueValue("old", "opaque-replacement");
      OpaqueRow before = opaqueRows().get(0);
      NodeEntry entry = beginOpaqueReplacement("opaque-replacement");
      RuntimeException injected = new RuntimeException("injected after opaque SQL commit");
      disk.setExternalCommitHookForTesting(
          point -> {
            if (point == DiskBackedProcessableGraph.ExternalCommitPoint.AFTER_COMMIT) {
              throw injected;
            }
          });

      WeakReference<StringValue> replacement = failOpaqueReplacement(entry, injected, "new");

      OpaqueRow after = opaqueRows().get(0);
      assertThat(after.nodeId()).isEqualTo(before.nodeId());
      assertThat(after.generation()).isGreaterThan(before.generation());
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().pendingValueEncodings()).isEqualTo(0);
      assertThat(fixture.codec.snapshot().declaredTicketBytes()).isEqualTo(0);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      GcFinalization.awaitClear(original);
      assertOpaqueDecodedIdentity(fixture.codec, after.descriptor(), replacement);
      assertThrows(IOException.class, () -> fixture.codec.decodeValue(before.descriptor()));
      assertThrows(RuntimeException.class, () -> disk.getIfPresent(key("opaque-replacement")));
    }
  }

  @Test
  public void opaquePreCommitRollbackKeepsOldSqlOwnerAndRefundsNewTicket() throws Exception {
    try (var fixture = new OpaqueGraphFixture(2, null)) {
      WeakReference<StringValue> original = publishOpaqueValue("old", "opaque-rollback");
      OpaqueRow before = opaqueRows().get(0);
      NodeEntry entry = beginOpaqueReplacement("opaque-rollback");
      RuntimeException injected = new RuntimeException("injected before opaque SQL commit");
      disk.setExternalCommitHookForTesting(
          point -> {
            if (point == DiskBackedProcessableGraph.ExternalCommitPoint.BEFORE_COMMIT) {
              throw injected;
            }
          });

      failOpaqueReplacement(entry, injected, "rolled-back");

      OpaqueRow after = opaqueRows().get(0);
      assertThat(after.nodeId()).isEqualTo(before.nodeId());
      assertThat(after.generation()).isEqualTo(before.generation());
      assertThat(after.descriptor()).isEqualTo(before.descriptor());
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().pendingValueEncodings()).isEqualTo(0);
      assertThat(fixture.codec.snapshot().declaredTicketBytes()).isEqualTo(0);
      GcFinalization.awaitFullGc();
      assertOpaqueDecodedIdentity(fixture.codec, after.descriptor(), original);
      assertThrows(RuntimeException.class, () -> disk.getIfPresent(key("opaque-rollback")));
    }
  }

  @Test
  public void opaqueAmbiguousReplacementCommitRetainsBoundedOwners(
      @TestParameter boolean commitBeforeThrowing) throws Exception {
    var connection = new OpaqueCommitFailureConnection(commitBeforeThrowing);
    WeakReference<StringValue> original;
    WeakReference<StringValue> replacement;
    try (var fixture = new OpaqueGraphFixture(2, connection)) {
      original = publishOpaqueValue("old", "opaque-ambiguous");
      OpaqueRow before = opaqueRows().get(0);
      NodeEntry entry = beginOpaqueReplacement("opaque-ambiguous");
      connection.armed = true;
      replacement = failOpaqueReplacement(entry, connection.failure, "uncertain");

      OpaqueRow after = opaqueRows().get(0);
      assertThat(connection.failedCommits).isEqualTo(1);
      assertThat(after.nodeId()).isEqualTo(before.nodeId());
      assertThat(after.generation() > before.generation()).isEqualTo(commitBeforeThrowing);
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(2);
      assertThat(fixture.codec.snapshot().pendingValueEncodings()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().declaredTicketBytes()).isGreaterThan(0);
      assertThat(fixture.budget.snapshot().usedBytes())
          .isAtMost(fixture.budget.snapshot().limitBytes());
      GcFinalization.awaitFullGc();
      assertOpaqueDecodedIdentity(fixture.codec, before.descriptor(), original);
      assertOpaqueDecodedIdentity(
          fixture.codec, after.descriptor(), commitBeforeThrowing ? replacement : original);
      long retained = fixture.budget.snapshot().usedBytes();
      assertThrows(RuntimeException.class, () -> startNode("opaque-unadmitted"));
      assertThat(fixture.codec.snapshot().pendingValueEncodings()).isEqualTo(1);
      assertThat(fixture.budget.snapshot().usedBytes()).isEqualTo(retained);
    }
    GcFinalization.awaitClear(original);
    GcFinalization.awaitClear(replacement);
  }

  @Test
  public void opaqueAmbiguousRemovalRetainsOriginalUntilTerminalCleanup(
      @TestParameter boolean commitBeforeThrowing) throws Exception {
    var connection = new OpaqueCommitFailureConnection(commitBeforeThrowing);
    WeakReference<StringValue> original;
    try (var fixture = new OpaqueGraphFixture(1, connection)) {
      original = publishOpaqueValue("retained", "opaque-remove-ambiguous");
      byte[] descriptor = opaqueRows().get(0).descriptor();
      connection.armed = true;

      RuntimeException failure =
          assertThrows(RuntimeException.class, () -> disk.remove(key("opaque-remove-ambiguous")));

      assertThat(failure).hasCauseThat().isSameInstanceAs(connection.failure);
      assertThat(opaqueRows()).hasSize(commitBeforeThrowing ? 0 : 1);
      assertThat(fixture.codec.snapshot().ownedValueRecords()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().values()).isEqualTo(1);
      assertThat(fixture.codec.snapshot().pendingValueEncodings()).isEqualTo(0);
      GcFinalization.awaitFullGc();
      assertOpaqueDecodedIdentity(fixture.codec, descriptor, original);
    }
    GcFinalization.awaitClear(original);
  }

  private final class OpaqueGraphFixture implements AutoCloseable {
    final ByteBudget budget = new ByteBudget(1 << 20);
    final BoundedOpaqueGraphCodec codec;

    OpaqueGraphFixture(int valueSlots, @Nullable OpaqueCommitFailureConnection connection)
        throws IOException {
      disk.close();
      path = temporaryFolder.getRoot().toPath().resolve("opaque-owned.sqlite");
      codec =
          new BoundedOpaqueGraphCodec(
              budget, new BoundedOpaqueGraphCodec.Limits(32, 32, valueSlots, 16));
      if (connection == null) {
        disk = new DiskBackedProcessableGraph(path, codec, LIMITS);
      } else {
        disk =
            new DiskBackedProcessableGraph(
                path,
                codec,
                LIMITS,
                new GrowthLimits(16, 16, 16, 16, 16, 4096),
                null,
                connection::open);
      }
      graph = disk;
    }

    @Override
    public void close() throws IOException {
      disk.discardAndClose();
      codec.close();
      assertThat(codec.snapshot().ownedValueRecords()).isEqualTo(0);
      assertThat(codec.snapshot().pendingValueEncodings()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  private WeakReference<StringValue> publishOpaqueValue(String payload, String... nodeNames)
      throws Exception {
    StringValue value = new StringValue(payload);
    for (String name : nodeNames) {
      startNode(name).setValue(value, IntVersion.of(1), null);
    }
    return new WeakReference<>(value);
  }

  private NodeEntry beginOpaqueReplacement(String name) throws Exception {
    NodeEntry entry = disk.get(null, Reason.OTHER, key(name));
    entry.markDirty(DirtyType.CHANGE);
    assertThat(entry.addReverseDepAndCheckIfDone(null)).isEqualTo(DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    return entry;
  }

  private WeakReference<StringValue> completeOpaqueReplacement(
      String name, String payload, long version) throws Exception {
    NodeEntry entry = beginOpaqueReplacement(name);
    StringValue proposed = new StringValue(payload);
    entry.setValue(proposed, IntVersion.of(version), null);
    return new WeakReference<>(proposed);
  }

  private static WeakReference<StringValue> failOpaqueReplacement(
      NodeEntry entry, Throwable injected, String payload) {
    StringValue value = new StringValue(payload);
    RuntimeException failure =
        assertThrows(RuntimeException.class, () -> entry.setValue(value, IntVersion.of(2), null));
    if (injected instanceof RuntimeException) {
      assertThat(failure).isSameInstanceAs(injected);
    } else {
      assertThat(failure).hasCauseThat().isSameInstanceAs(injected);
    }
    return new WeakReference<>(value);
  }

  private void assertOpaqueIdentity(
      BoundedOpaqueGraphCodec codec,
      byte[] descriptor,
      WeakReference<StringValue> original,
      String name)
      throws Exception {
    assertOpaqueDecodedIdentity(codec, descriptor, original);
    assertThat(disk.get(null, Reason.OTHER, key(name)).getValue()).isSameInstanceAs(original.get());
  }

  private static void assertOpaqueDecodedIdentity(
      BoundedOpaqueGraphCodec codec, byte[] descriptor, WeakReference<StringValue> original)
      throws IOException {
    assertThat(original.get()).isNotNull();
    assertThat(codec.decodeValue(descriptor)).isSameInstanceAs(original.get());
  }

  private static void assertEqualDistinctOpaqueValues(
      WeakReference<StringValue> first, WeakReference<StringValue> second) {
    assertThat(first.get()).isNotNull();
    assertThat(first.get()).isEqualTo(second.get());
    assertThat(first.get()).isNotSameInstanceAs(second.get());
  }

  private record OpaqueRow(long nodeId, long generation, byte[] descriptor) {}

  private List<OpaqueRow> opaqueRows() throws SQLException {
    List<OpaqueRow> result = new ArrayList<>();
    try (Connection inspection =
            DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
        Statement query = inspection.createStatement();
        ResultSet rows =
            query.executeQuery(
                "SELECT node_id,generation,data FROM node_values ORDER BY node_id")) {
      while (rows.next()) {
        byte[] data = rows.getBytes(3);
        assertThat(data.length).isEqualTo(1 + BoundedOpaqueGraphCodec.HANDLE_BYTES);
        assertThat(data[0]).isEqualTo((byte) 0);
        result.add(
            new OpaqueRow(
                rows.getLong(1), rows.getLong(2), Arrays.copyOfRange(data, 1, data.length)));
      }
    }
    return result;
  }

  /** A real SQLite commit with one explicitly armed, optionally post-commit driver failure. */
  private static final class OpaqueCommitFailureConnection {
    final SQLException failure = new SQLException("injected uncertain opaque commit");
    final boolean commitBeforeThrowing;
    boolean armed;
    int failedCommits;

    OpaqueCommitFailureConnection(boolean commitBeforeThrowing) {
      this.commitBeforeThrowing = commitBeforeThrowing;
    }

    Connection open(Path path) throws SQLException {
      Connection opened = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, arguments) -> {
                if (armed && method.getName().equals("commit")) {
                  armed = false;
                  failedCommits++;
                  if (commitBeforeThrowing) {
                    opened.commit();
                  }
                  throw failure;
                }
                try {
                  return method.invoke(opened, arguments);
                } catch (InvocationTargetException exception) {
                  throw exception.getCause();
                }
              });
    }
  }

  @Test
  public void deletedIncarnationCannotModifyRecreatedNodeAndRemainsCharged() throws Exception {
    SkyKey key = key("recreated");
    NodeEntry old = graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(key)).get(key);
    complete(old, new StringValue("old"), 1);
    long before = disk.snapshot().reservedBytes();
    graph.remove(key);
    assertThat(disk.snapshot().reservedBytes()).isEqualTo(before);
    NodeEntry replacement =
        graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(key)).get(key);
    assertThat(replacement).isNotSameInstanceAs(old);
    var beforeIdentityQuery = disk.snapshot();
    assertThat(old.getNodeIdentity()).isSameInstanceAs(old);
    assertThat(replacement.getNodeIdentity()).isSameInstanceAs(replacement);
    assertThat(replacement.getNodeIdentity()).isNotSameInstanceAs(old.getNodeIdentity());
    assertThat(disk.snapshot()).isEqualTo(beforeIdentityQuery);
    complete(replacement, new StringValue("replacement"), 2);
    assertThrows(
        DiskBackedProcessableGraph.StaleEntryException.class,
        () -> old.addReverseDepAndCheckIfDone(key("wrong-parent")));
    assertThat(replacement.getReverseDepsForDoneEntry()).isEmpty();
    assertThat(replacement.getValue()).isEqualTo(new StringValue("replacement"));
    assertThat(disk.snapshot().liveWrappers()).isEqualTo(2);
  }

  @Test
  public void orderedGroupsReverseEdgesAndVersionsSurviveCloseAndReopen() throws Exception {
    SkyKey parent = key("groups");
    NodeEntry entry =
        graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(parent)).get(parent);
    entry.addReverseDepAndCheckIfDone(key("rdep"));
    entry.markRebuilding();
    entry.addTemporaryDirectDepGroup(List.of(key("first"), key("second")));
    entry.addSingletonTemporaryDirectDep(key("third"));
    for (SkyKey dep : List.of(key("first"), key("second"), key("third"))) {
      entry.signalDep(IntVersion.of(1), dep);
    }
    entry.setValue(new StringValue("groups"), IntVersion.of(1), null);
    reopen();

    NodeEntry restored = graph.get(null, Reason.OTHER, parent);
    assertThat(restored.getDirectDeps())
        .containsExactly(key("first"), key("second"), key("third"))
        .inOrder();
    assertThat(restored.getReverseDepsForDoneEntry()).containsExactly(key("rdep"));
    restored.markDirty(DirtyType.DIRTY);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    reopen();
    restored = graph.get(null, Reason.OTHER, parent);
    assertThat(restored.isDirty()).isTrue();
    assertThat(restored.addReverseDepAndCheckIfDone(null))
        .isEqualTo(DependencyState.NEEDS_SCHEDULING);
    assertThat(restored.getNextDirtyDirectDeps())
        .containsExactly(key("first"), key("second"))
        .inOrder();
    restored.addTemporaryDirectDepGroup(List.of(key("first"), key("second")));
    restored.signalDep(IntVersion.of(1), key("first"));
    restored.signalDep(IntVersion.of(1), key("second"));
    assertThat(restored.getNextDirtyDirectDeps()).containsExactly(key("third"));
    restored.addSingletonTemporaryDirectDep(key("third"));
    restored.signalDep(IntVersion.of(1), key("third"));
    restored.markClean();
    assertThat(restored.getVersion()).isEqualTo(IntVersion.of(1));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void nativeEvaluatorReusesDiskDiamondAndChangePrunesThenRebuilds() throws Exception {
    GraphTester tester = new GraphTester();
    AtomicInteger leafCalls = new AtomicInteger();
    AtomicInteger parentCalls = new AtomicInteger();
    AtomicReference<String> leafValue = new AtomicReference<>("one");
    SkyKey leaf = key("leaf");
    SkyKey left = key("left");
    SkyKey right = key("right");
    SkyKey root = key("root");
    tester
        .getOrCreate(leaf)
        .setBuilder(
            (unused, env) -> {
              leafCalls.incrementAndGet();
              return new StringValue(leafValue.get());
            });
    for (SkyKey child : List.of(left, right)) {
      tester
          .getOrCreate(child)
          .setBuilder(
              (unused, env) -> {
                parentCalls.incrementAndGet();
                SkyValue value = env.getValue(leaf);
                return value == null ? null : new StringValue(((StringValue) value).getValue());
              });
    }
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              parentCalls.incrementAndGet();
              SkyframeLookupResult deps = env.getValuesAndExceptions(ImmutableList.of(left, right));
              SkyValue a = deps.get(left);
              SkyValue b = deps.get(right);
              return a == null || b == null
                  ? null
                  : new StringValue(((StringValue) a).getValue() + ((StringValue) b).getValue());
            });

    assertThat(evaluate(tester, root, 1).get(root)).isEqualTo(new StringValue("oneone"));
    assertThat(leafCalls.get()).isEqualTo(1);
    int callsAfterFirst = parentCalls.get();
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    reopen();
    assertThat(evaluate(tester, root, 2).get(root)).isEqualTo(new StringValue("oneone"));
    assertThat(leafCalls.get()).isEqualTo(1);
    assertThat(parentCalls.get()).isEqualTo(callsAfterFirst);

    dirtyDiamond(leaf, left, right, root);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(evaluate(tester, root, 3).get(root)).isEqualTo(new StringValue("oneone"));
    assertThat(leafCalls.get()).isEqualTo(2);
    assertThat(parentCalls.get()).isEqualTo(callsAfterFirst);
    assertThat(graph.get(null, Reason.OTHER, root).getVersion()).isEqualTo(IntVersion.of(1));

    reopen();
    leafValue.set("two");
    dirtyDiamond(leaf, left, right, root);
    assertThat(evaluate(tester, root, 4).get(root)).isEqualTo(new StringValue("twotwo"));
    assertThat(leafCalls.get()).isEqualTo(3);
    assertThat(graph.get(null, Reason.OTHER, root).getVersion()).isEqualTo(IntVersion.of(4));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  private void dirtyDiamond(SkyKey leaf, SkyKey left, SkyKey right, SkyKey root) throws Exception {
    graph.get(null, Reason.OTHER, leaf).markDirty(DirtyType.CHANGE);
    for (SkyKey parent : List.of(left, right, root)) {
      graph.get(null, Reason.OTHER, parent).markDirty(DirtyType.DIRTY);
    }
  }

  private EvaluationResult<SkyValue> evaluate(GraphTester tester, SkyKey key, long version)
      throws InterruptedException {
    EvaluationResult<SkyValue> result = evaluator(tester, version).eval(ImmutableList.of(key));
    assertThat(result.hasError()).isFalse();
    return result;
  }

  private ParallelEvaluator evaluator(GraphTester tester, long version) {
    return new ParallelEvaluator(
        graph,
        IntVersion.of(version),
        Version.minimal(),
        tester.getSkyFunctionMap(),
        new StoredEventHandler(),
        new EmittedEventState(),
        EventFilter.FULL_STORAGE,
        ErrorInfoManager.UseChildErrorInfoIfNecessary.INSTANCE,
        new DirtyAndInflightTrackingProgressReceiver(EvaluationProgressReceiver.NULL),
        GraphInconsistencyReceiver.THROWING,
        AbstractQueueVisitor.create(
            "disk-graph-test", 4, ParallelEvaluatorErrorClassifier.instance()),
        new SimpleCycleDetector(true),
        UnnecessaryTemporaryStateDropperReceiver.NULL,
        unused -> false);
  }

  @Test
  public void unfinishedGenerationCannotReopenAsAValidCompletedGraph() throws Exception {
    SkyKey key = key("unfinished");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    entry.addReverseDepAndCheckIfDone(null);
    disk.close();
    assertThrows(
        IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
  }

  @Test
  public void dirtySnapshotCapacityRejectionLeavesCompletedStateUnchanged() throws Exception {
    SkyKey child = key("snapshot-admission");
    SkyKey parent = key("snapshot-parent");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(child)).get(child);
    assertThat(entry.addReverseDepAndCheckIfDone(parent))
        .isEqualTo(DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    entry.setValue(new StringValue("completed"), IntVersion.of(1), null);
    disk.close();
    // Fits one wrapper and the ordinary metadata operation, but not the escaping parent snapshot.
    disk = new DiskBackedProcessableGraph(path, new TestCodec(), new Limits(1500, 256, 128));
    graph = disk;
    NodeEntry restored = graph.get(null, Reason.OTHER, child);
    assertThat(restored.isDone()).isTrue();
    long before = disk.snapshot().reservedBytes();
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> restored.markDirty(DirtyType.CHANGE));
    assertThat(restored.isDone()).isTrue();
    assertThat(restored.isDirty()).isFalse();
    assertThat(disk.snapshot().reservedBytes()).isEqualTo(before);
    assertThat(disk.snapshot().liveAdjacencyViews()).isEqualTo(0);
    reopen();
    assertThat(graph.get(null, Reason.OTHER, child).isDone()).isTrue();
    assertThat(graph.get(null, Reason.OTHER, child).getReverseDepsForDoneEntry())
        .containsExactly(parent);
  }

  @Test
  public void lateDirtySnapshotCapacityFailureCannotCertifyCleanReopen(
      @TestParameter boolean failPage) throws Exception {
    SkyKey child = key("late-snapshot-child");
    SkyKey spare = key("late-snapshot-spare");
    SkyKey parent = key("p".repeat(80));
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(child)).get(child);
    entry.addReverseDepAndCheckIfDone(parent);
    entry.markRebuilding();
    entry.setValue(new StringValue("child"), IntVersion.of(1), null);
    complete(
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(spare)).get(spare),
        new StringValue("spare"),
        1);
    disk.close();
    disk =
        new DiskBackedProcessableGraph(
            path, new TestCodec(), new Limits(failPage ? 2000 : 1800, 256, 128));
    graph = disk;
    NodeEntry restored = graph.get(null, Reason.OTHER, child);
    Collection<SkyKey> parents = restored.markDirty(DirtyType.CHANGE).getReverseDepsUnsafe();
    Iterator<SkyKey> iterator = failPage ? parents.iterator() : null;
    // Another live wrapper consumes the remaining credit after dirty state and its snapshot have
    // been committed. Failure can now occur while acquiring the iterator or its first encoded page.
    InMemoryNodeEntry held = (InMemoryNodeEntry) graph.get(null, Reason.OTHER, spare);
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> {
          if (failPage) {
            assertThat(iterator.hasNext()).isTrue();
          } else {
            Iterator<SkyKey> unused = parents.iterator();
          }
        });
    assertThat(held.getKey()).isEqualTo(spare);
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, disk::snapshot);
    disk.close();
    IOException failure =
        assertThrows(
            IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("Unclean");
  }

  @Test
  public void oversizedCompletedRecordFailsClosedInsteadOfRecomputing() throws Exception {
    SkyKey key = key("oversized");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    assertThrows(
        DiskBackedProcessableGraph.GraphStorageException.class,
        () ->
            entry.setValue(
                new StringValue("x".repeat(LIMITS.maxRecordBytes())), IntVersion.of(1), null));
    assertThrows(
        DiskBackedProcessableGraph.GraphStorageException.class,
        () -> graph.get(null, Reason.OTHER, key));
  }

  @Test
  public void uncleanMarkerRejectsReopenEvenWhenAllRowsAreDone() throws Exception {
    publishCollectible();
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    disk.close();
    editDatabase("UPDATE graph_metadata SET clean_shutdown=0");
    IOException failure =
        assertThrows(
            IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("Unclean");
  }

  @Test
  public void evaluationVersionsBurnUnusedReservationsAndSurviveReopenWithoutPayloadReads()
      throws Exception {
    assertThat(disk.nextEvaluationVersion(null)).isEqualTo(IntVersion.of(0));
    assertThat(disk.nextEvaluationVersion(null)).isEqualTo(IntVersion.of(1));
    assertThat(disk.nextEvaluationVersion(IntVersion.of(40))).isEqualTo(IntVersion.of(41));
    reopen();
    assertThat(disk.nextEvaluationVersion(null)).isEqualTo(IntVersion.of(42));
    assertThat(disk.snapshot().payloadBytesRead()).isEqualTo(0);
    assertThat(disk.snapshot().nodes()).isEqualTo(0);
  }

  @Test
  public void directPublicationAndPrunedLastEvaluatedVersionAdvancePersistentClock()
      throws Exception {
    SkyKey key = key("version-publication");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    complete(entry, new StringValue("same"), 50);
    assertThat(disk.nextEvaluationVersion(null)).isEqualTo(IntVersion.of(51));
    entry.markDirty(DirtyType.CHANGE);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(new StringValue("same"), IntVersion.of(80), null);
    assertThat(entry.getVersion()).isEqualTo(IntVersion.of(50));
    reopen();
    assertThat(disk.nextEvaluationVersion(null)).isEqualTo(IntVersion.of(81));
    assertThat(disk.snapshot().payloadBytesRead()).isEqualTo(0);
  }

  @Test
  public void freshMemoizingEvaluatorReusesThenInvalidatesReopenedNativeGraphAtNewVersion()
      throws Exception {
    GraphTester tester = new GraphTester();
    SkyKey source = GraphTester.nonHermeticKey("version-source");
    SkyKey root = key("version-root");
    AtomicReference<String> input = new AtomicReference<>("one");
    AtomicInteger computes = new AtomicInteger();
    tester.getOrCreate(source).setBuilder((unused, env) -> new StringValue(input.get()));
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              computes.incrementAndGet();
              StringValue value = (StringValue) env.getValue(source);
              return value == null ? null : new StringValue("root:" + value.getValue());
            });
    var first = memoizing(tester, new SequencedRecordingDifferencer());
    assertThat(first.evaluate(List.of(root), evaluationContext()).get(root))
        .isEqualTo(new StringValue("root:one"));
    // Retire the evaluator before reopening the same persisted graph with a fresh evaluator.
    first.prepareForDiscard();
    first.cleanupInterningPools();
    reopen();
    int previousComputes = computes.get();
    var differencer = new SequencedRecordingDifferencer();
    var second = memoizing(tester, differencer);
    assertThat(second.evaluate(List.of(root), evaluationContext()).get(root))
        .isEqualTo(new StringValue("root:one"));
    assertThat(computes.get()).isEqualTo(previousComputes);
    assertThat(second.getFirstVersionOfLatestEvaluationSequence()).isEqualTo(IntVersion.of(1));
    input.set("two");
    differencer.invalidate(List.of(source));
    assertThat(second.evaluate(List.of(root), evaluationContext()).get(root))
        .isEqualTo(new StringValue("root:two"));
    assertThat(disk.getIfPresent(root).getVersion()).isEqualTo(IntVersion.of(2));
    second.prepareForDiscard();
    second.cleanupInterningPools();
  }

  @Test
  public void damagedVersionMetadataRejectsReopenBeforePayloadDecode() throws Exception {
    disk.nextEvaluationVersion(null);
    disk.close();
    editDatabase("UPDATE graph_metadata SET evaluation_high_water=7");
    IOException failure =
        assertThrows(
            IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("version checksum");
  }

  @Test
  public void exhaustedVersionRangeFailsClosedWithoutWrapping() throws Exception {
    assertThat(disk.nextEvaluationVersion(IntVersion.of(Long.MAX_VALUE - 1)))
        .isEqualTo(IntVersion.of(Long.MAX_VALUE));
    reopen();
    assertThrows(
        DiskBackedProcessableGraph.GraphStorageException.class,
        () -> disk.nextEvaluationVersion(null));
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, disk::snapshot);
    assertThrows(
        ArithmeticException.class,
        () -> InMemoryGraph.create(false).nextEvaluationVersion(IntVersion.of(Long.MAX_VALUE)));
  }

  @Test
  public void failedVersionAdmissionReleasesEvaluatorGateBeforeDiffOrCompute() throws Exception {
    GraphTester tester = new GraphTester();
    SkyKey root = key("version-admission");
    tester.set(root, new StringValue("ready"));
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger diffs = new AtomicInteger();
    var backend =
        new InMemoryGraphImpl(false) {
          @Override
          public IntVersion nextEvaluationVersion(@Nullable IntVersion previous) {
            if (attempts.getAndIncrement() == 0) {
              throw new IllegalStateException("injected version reservation failure");
            }
            return super.nextEvaluationVersion(previous);
          }
        };
    var differencer = new SequencedRecordingDifferencer();
    var evaluator =
        memoizing(
            tester,
            (walkable, before, after) -> {
              diffs.incrementAndGet();
              return differencer.getDiff(walkable, before, after);
            });
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph unused) {
            return backend;
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph unused) {
            return backend;
          }
        });
    assertThrows(
        IllegalStateException.class, () -> evaluator.evaluate(List.of(root), evaluationContext()));
    assertThat(diffs.get()).isEqualTo(0);
    assertThat(backend.valuesSize()).isEqualTo(0);
    assertThat(evaluator.getFirstVersionOfLatestEvaluationSequence()).isNull();
    assertThat(evaluator.evaluate(List.of(root), evaluationContext()).get(root))
        .isEqualTo(new StringValue("ready"));
    assertThat(diffs.get()).isEqualTo(1);
    assertThat(evaluator.getFirstVersionOfLatestEvaluationSequence()).isEqualTo(IntVersion.of(0));
    evaluator.cleanupInterningPools();
  }

  @Test
  public void secondLiveOwnerIsRejectedWithoutDisturbingFirstOwner() throws Exception {
    assertThrows(
        IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
    publishCollectible();
    assertThat(disk.snapshot().doneNodes()).isEqualTo(1);
    reopen();
    assertThat(graph.get(null, Reason.OTHER, key("collectible")).getValue())
        .isEqualTo(new StringValue("durable"));
  }

  @Test
  public void schemaMismatchRejectsReopen() throws Exception {
    disk.close();
    editDatabase("UPDATE graph_metadata SET schema_version=schema_version+1");
    IOException failure =
        assertThrows(
            IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("schema or codec");
  }

  @Test
  public void codecMismatchCannotClaimAnExistingCleanGraph() throws Exception {
    publishCollectible();
    disk.close();
    TestCodec wrongCodec =
        new TestCodec() {
          @Override
          public String formatId() {
            return "different-codec";
          }
        };
    assertThrows(IOException.class, () -> new DiskBackedProcessableGraph(path, wrongCodec, LIMITS));
    reopen();
    assertThat(graph.get(null, Reason.OTHER, key("collectible")).getValue())
        .isEqualTo(new StringValue("durable"));
  }

  @Test
  public void corruptedCompletedRecordFailsBeforeDecodeAndCannotBeMarkedClean() throws Exception {
    publishCollectible();
    disk.close();
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        Statement select = connection.createStatement();
        ResultSet rows = select.executeQuery("SELECT id,data FROM nodes WHERE state=1")) {
      assertThat(rows.next()).isTrue();
      long id = rows.getLong(1);
      byte[] bytes = rows.getBytes(2);
      bytes[bytes.length - 1] ^= 1;
      try (PreparedStatement update =
          connection.prepareStatement("UPDATE nodes SET data=? WHERE id=?")) {
        update.setBytes(1, bytes);
        update.setLong(2, id);
        update.executeUpdate();
      }
    }
    AtomicInteger decodes = new AtomicInteger();
    disk =
        new DiskBackedProcessableGraph(
            path,
            new TestCodec() {
              @Override
              public SkyValue decodeValue(byte[] bytes) throws IOException {
                decodes.incrementAndGet();
                return super.decodeValue(bytes);
              }
            },
            LIMITS);
    graph = disk;
    DiskBackedProcessableGraph.GraphStorageException failure =
        assertThrows(
            DiskBackedProcessableGraph.GraphStorageException.class,
            () -> graph.get(null, Reason.OTHER, key("collectible")).getValue());
    assertThat(failure).hasCauseThat().hasMessageThat().contains("checksum");
    assertThat(decodes.get()).isEqualTo(0);
    disk.close();
    assertThrows(
        IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
  }

  @Test
  public void emptyMetadataWrapperFormSurvivesDurableRoundTrip() throws Exception {
    SkyKey key = key("wrapped");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    complete(entry, ValueWithMetadata.wrapWithMetadata(new StringValue("inside")), 1);
    reopen();
    SkyValue value = graph.get(null, Reason.OTHER, key).getValueMaybeWithMetadataNonBlocking();
    assertThat(value).isInstanceOf(ValueWithMetadata.ValueWithEvents.class);
    assertThat(ValueWithMetadata.getMaybeErrorInfo(value)).isNull();
    assertThat(ValueWithMetadata.getEvents(value).isEmpty()).isTrue();
    assertThat(ValueWithMetadata.justValue(value)).isEqualTo(new StringValue("inside"));
  }

  @Test
  public void nativePostMutationFailureCannotCertifyCleanReopen() throws Exception {
    publishCollectible();
    NodeEntry entry = graph.get(null, Reason.OTHER, key("collectible"));
    // Native removal queues an operation; consolidating it detects that this rdep never existed.
    assertThrows(IllegalStateException.class, () -> entry.removeReverseDep(key("absent-rdep")));
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, disk::snapshot);
    disk.close();
    IOException failure =
        assertThrows(
            IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("Unclean");
  }

  @Test
  public void nonemptyErrorOrEventMetadataIsRejectedInsteadOfStripped(@TestParameter boolean error)
      throws Exception {
    SkyKey key = key("unsupported-metadata");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    SkyValue value =
        error
            ? ValueWithMetadata.error(
                ErrorInfo.fromException(
                    new ReifiedSkyFunctionException(
                        new GenericFunctionException(new SomeErrorException("expected"))),
                    false),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER))
            : ValueWithMetadata.normal(
                new StringValue("with event"),
                null,
                NestedSetBuilder.create(Order.STABLE_ORDER, Event.warn("stored event")));
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    DiskBackedProcessableGraph.GraphStorageException failure =
        assertThrows(
            DiskBackedProcessableGraph.GraphStorageException.class,
            () -> entry.setValue(value, IntVersion.of(1), null));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("Nonempty errors/events");
    disk.close();
    assertThrows(
        IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
  }

  @Test
  public void nativeEvaluationDoesNotDecodeAnUnrelatedColdCompletedNode() throws Exception {
    SkyKey unrelated = key("unrelated");
    NodeEntry entry =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(unrelated)).get(unrelated);
    complete(entry, new StringValue("do not decode"), 1);
    disk.close();
    AtomicInteger unrelatedDecodes = new AtomicInteger();
    disk =
        new DiskBackedProcessableGraph(
            path,
            new TestCodec() {
              @Override
              public SkyValue decodeValue(byte[] bytes) throws IOException {
                SkyValue value = super.decodeValue(bytes);
                if (ValueWithMetadata.justValue(value) instanceof StringValue text
                    && text.getValue().equals("do not decode")) {
                  unrelatedDecodes.incrementAndGet();
                }
                return value;
              }
            },
            LIMITS);
    graph = disk;
    GraphTester tester = new GraphTester();
    tester.set("demanded", new StringValue("computed"));
    assertThat(evaluate(tester, key("demanded"), 2).get(key("demanded")))
        .isEqualTo(new StringValue("computed"));
    assertThat(unrelatedDecodes.get()).isEqualTo(0);
    assertThat(graph.get(null, Reason.OTHER, unrelated).getValue())
        .isEqualTo(new StringValue("do not decode"));
    assertThat(unrelatedDecodes.get()).isEqualTo(1);
  }

  private void editDatabase(String sql) throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate(sql);
    }
  }

  @Test
  public void keyCodecPreservesHermeticityAndDistinctFunctionIdentity() throws Exception {
    SkyKey hermetic = key("same-argument");
    SkyKey nonHermetic = GraphTester.nonHermeticKey("same-argument");
    complete(
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(hermetic)).get(hermetic),
        new StringValue("hermetic"),
        1);
    complete(
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(nonHermetic)).get(nonHermetic),
        new StringValue("nonhermetic"),
        1);
    reopen();
    assertThat(disk.getValues().keySet()).containsExactly(hermetic, nonHermetic);
    assertThat(disk.getIfPresent(hermetic).getKey().functionName())
        .isEqualTo(hermetic.functionName());
    assertThat(disk.getIfPresent(nonHermetic).getKey().functionName())
        .isEqualTo(nonHermetic.functionName());
    assertThat(disk.getValues().get(hermetic)).isEqualTo(new StringValue("hermetic"));
    assertThat(disk.getValues().get(nonHermetic)).isEqualTo(new StringValue("nonhermetic"));
  }

  @Test
  public void canonicalIdentityPreservesFirstRepresentativeAndEachEdgeAcrossInvalidation()
      throws Exception {
    useIdentityCodec(new CosmeticCodec());
    CosmeticKey leaf = new CosmeticKey("leaf", "first-node-owner");
    CosmeticKey requestedLeaf = new CosmeticKey("leaf", "second-request-owner");
    InMemoryNodeEntry leafEntry =
        (InMemoryNodeEntry) graph.createIfAbsentBatch(null, Reason.OTHER, List.of(leaf)).get(leaf);
    assertThat(
            graph
                .createIfAbsentBatch(null, Reason.OTHER, List.of(requestedLeaf))
                .get(requestedLeaf))
        .isSameInstanceAs(leafEntry);
    assertThat(((CosmeticKey) leafEntry.getKey()).owner()).isEqualTo("first-node-owner");

    List<CosmeticKey> parents =
        List.of(new CosmeticKey("left", "left-node"), new CosmeticKey("right", "right-node"));
    for (CosmeticKey parent : parents) {
      leafEntry.addReverseDepAndCheckIfDone(
          new CosmeticKey(parent.name(), parent.name() + "-reverse-edge"));
    }
    leafEntry.markRebuilding();
    leafEntry.setValue(new StringValue("leaf-value"), IntVersion.of(1), null);
    for (CosmeticKey parent : parents) {
      NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(parent)).get(parent);
      entry.addReverseDepAndCheckIfDone(null);
      entry.markRebuilding();
      SkyKey dependency = new CosmeticKey("leaf", parent.name() + "-direct-edge");
      entry.addSingletonTemporaryDirectDep(dependency);
      entry.signalDep(IntVersion.of(1), dependency);
      entry.setValue(new StringValue(parent.name()), IntVersion.of(1), null);
    }
    assertThat(disk.snapshot().nodes()).isEqualTo(3);
    assertThat(disk.getDoneValues().containsKey(requestedLeaf)).isTrue();
    reopenWithCodec(new CosmeticCodec());

    InMemoryNodeEntry restored = disk.getIfPresent(requestedLeaf);
    assertThat(((CosmeticKey) restored.getKey()).owner()).isEqualTo("first-node-owner");
    assertThat(restored.getValue()).isEqualTo(new StringValue("leaf-value"));
    assertThat(
            java.util.stream.StreamSupport.stream(
                    restored.getReverseDepsForDoneEntry().spliterator(), false)
                .map(key -> ((CosmeticKey) key).owner())
                .toList())
        .containsExactly("left-reverse-edge", "right-reverse-edge");
    for (CosmeticKey parent : parents) {
      assertThat(
              ((CosmeticKey) disk.getIfPresent(parent).getDirectDeps().iterator().next()).owner())
          .isEqualTo(parent.name() + "-direct-edge");
    }
    assertThat(disk.getValues().keySet().stream().map(key -> ((CosmeticKey) key).owner()).toList())
        .containsExactly("first-node-owner", "left-node", "right-node");

    EagerInvalidator.invalidate(
        disk,
        List.of(requestedLeaf),
        new DirtyAndInflightTrackingProgressReceiver(EvaluationProgressReceiver.NULL),
        new InvalidatingNodeVisitor.DirtyingInvalidationState());
    assertThat(disk.getIfPresent(leaf).isChanged()).isTrue();
    for (CosmeticKey parent : parents) {
      assertThat(disk.getIfPresent(parent).isDirty()).isTrue();
    }
    reopenWithCodec(new CosmeticCodec());
    complete(disk.getIfPresent(requestedLeaf), new StringValue("leaf-value"), 2);
    for (CosmeticKey parent : parents) {
      InMemoryNodeEntry entry = disk.getIfPresent(new CosmeticKey(parent.name(), "lookup-owner"));
      assertThat(entry.addReverseDepAndCheckIfDone(null))
          .isEqualTo(DependencyState.NEEDS_SCHEDULING);
      List<SkyKey> dirtyGroup = entry.getNextDirtyDirectDeps();
      assertThat(dirtyGroup).hasSize(1);
      assertThat(((CosmeticKey) dirtyGroup.get(0)).owner())
          .isEqualTo(parent.name() + "-direct-edge");
      entry.addTemporaryDirectDepGroup(dirtyGroup);
      entry.signalDep(IntVersion.of(1), requestedLeaf);
      entry.markClean();
      assertThat(((CosmeticKey) entry.getKey()).owner()).isEqualTo(parent.owner());
      disk.remove(new CosmeticKey(parent.name(), "remove-owner"));
      assertThrows(DiskBackedProcessableGraph.StaleEntryException.class, entry::isDone);
    }
    NodeEntry oldLeaf = disk.getIfPresent(leaf);
    disk.removeIfDone(requestedLeaf);
    assertThat(disk.getValues().containsKey(leaf)).isFalse();
    assertThat(disk.snapshot().nodes()).isEqualTo(0);
    InMemoryNodeEntry replacement =
        (InMemoryNodeEntry)
            graph.createIfAbsentBatch(null, Reason.OTHER, List.of(requestedLeaf)).get(leaf);
    assertThat(((CosmeticKey) replacement.getKey()).owner()).isEqualTo("second-request-owner");
    complete(replacement, new StringValue("replacement"), 3);
    assertThrows(DiskBackedProcessableGraph.StaleEntryException.class, oldLeaf::isDone);
    reopenWithCodec(new CosmeticCodec());
    assertThat(((CosmeticKey) disk.getIfPresent(leaf).getKey()).owner())
        .isEqualTo("second-request-owner");
  }

  @Test
  public void malformedIdentityIsRejectedBeforeDatabaseMutation(
      @TestParameter({"empty", "null-bytes", "oversized"}) String malformed,
      @TestParameter boolean lookup)
      throws Exception {
    useIdentityCodec(
        new TestCodec() {
          @Override
          public byte[] encodeKeyIdentity(SkyKey key, int limit) {
            return switch (malformed) {
              case "empty" -> new byte[0];
              case "null-bytes" -> null;
              case "oversized" -> new byte[limit + 1];
              default -> throw new AssertionError(malformed);
            };
          }
        });
    var failure =
        assertThrows(
            DiskBackedProcessableGraph.GraphStorageException.class,
            () -> {
              if (lookup) {
                var unusedEntry = graph.get(null, Reason.OTHER, key("malformed"));
              } else {
                var unusedBatch =
                    graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("malformed")));
              }
            });
    assertThat(failure)
        .hasCauseThat()
        .hasMessageThat()
        .contains(malformed.equals("oversized") ? "exceeds limit" : "nonempty");
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("SELECT count(*) FROM nodes")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getInt(1)).isEqualTo(0);
    }
  }

  @Test
  public void storedIdentityMustBeBoundedAndMatchFullRepresentative(
      @TestParameter boolean oversized) throws Exception {
    useIdentityCodec(new CosmeticCodec());
    CosmeticKey key = new CosmeticKey("leaf", "recorded-owner");
    complete(
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key),
        new StringValue("value"),
        1);
    disk.close();
    editDatabase(
        "UPDATE nodes SET identity=zeroblob(" + (oversized ? LIMITS.maxKeyBytes() + 1 : 1) + ")");
    AtomicInteger keyDecodes = new AtomicInteger();
    AtomicInteger valueDecodes = new AtomicInteger();
    reopenWithCodec(
        new CosmeticCodec() {
          @Override
          public SkyKey decodeKey(byte[] bytes) throws IOException {
            keyDecodes.incrementAndGet();
            return super.decodeKey(bytes);
          }

          @Override
          public SkyValue decodeValue(byte[] bytes) throws IOException {
            valueDecodes.incrementAndGet();
            return super.decodeValue(bytes);
          }
        });
    var failure =
        assertThrows(
            DiskBackedProcessableGraph.GraphStorageException.class,
            () -> disk.getAllNodeEntries().iterator().next());
    assertThat(failure)
        .hasCauseThat()
        .hasMessageThat()
        .contains(oversized ? "exceeds configured limit" : "does not match");
    assertThat(keyDecodes.get()).isEqualTo(oversized ? 0 : 1);
    assertThat(valueDecodes.get()).isEqualTo(0);
  }

  private void useIdentityCodec(TestCodec codec) throws IOException {
    disk.close();
    path = temporaryFolder.getRoot().toPath().resolve("identity.sqlite");
    disk = new DiskBackedProcessableGraph(path, codec, LIMITS);
    graph = disk;
  }

  private record CosmeticKey(String name, String owner) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.createNonHermetic("COSMETIC_KEY");
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CosmeticKey key && name.equals(key.name);
    }

    @Override
    public int hashCode() {
      return name.hashCode();
    }
  }

  private static class CosmeticCodec extends TestCodec {
    @Override
    public byte[] encodeKeyIdentity(SkyKey key, int limit) throws IOException {
      if (key instanceof CosmeticKey cosmetic) {
        byte[] name = cosmetic.name().getBytes(UTF_8);
        return TestCodec.bounded(
            ByteBuffer.allocate(1 + name.length).put((byte) 5).put(name).array(), limit);
      }
      return super.encodeKeyIdentity(key, limit);
    }

    @Override
    public byte[] encodeKey(SkyKey key, int limit) throws IOException {
      if (key instanceof CosmeticKey cosmetic) {
        byte[] name = cosmetic.name().getBytes(UTF_8);
        byte[] owner = cosmetic.owner().getBytes(UTF_8);
        return TestCodec.bounded(
            ByteBuffer.allocate(1 + Integer.BYTES + name.length + owner.length)
                .put((byte) 5)
                .putInt(name.length)
                .put(name)
                .put(owner)
                .array(),
            limit);
      }
      return super.encodeKey(key, limit);
    }

    @Override
    public SkyKey decodeKey(byte[] bytes) throws IOException {
      if (bytes.length == 0 || bytes[0] != 5) {
        return super.decodeKey(bytes);
      }
      if (bytes.length < 1 + Integer.BYTES) {
        throw new IOException("Truncated cosmetic key");
      }
      ByteBuffer buffer = ByteBuffer.wrap(bytes);
      buffer.get();
      int length = buffer.getInt();
      if (length < 0 || length > buffer.remaining()) {
        throw new IOException("Invalid cosmetic key name length");
      }
      String name = new String(bytes, buffer.position(), length, UTF_8);
      String owner =
          new String(bytes, buffer.position() + length, buffer.remaining() - length, UTF_8);
      return new CosmeticKey(name, owner);
    }
  }

  @Test
  public void nativeMemoizingDifferencerInvalidatesDiskEdgesAndPrunesThenRebuilds()
      throws Exception {
    GraphTester tester = new GraphTester();
    SkyKey leaf = GraphTester.nonHermeticKey("memo-leaf");
    SkyKey parent = key("memo-parent");
    AtomicReference<String> input = new AtomicReference<>("one");
    AtomicInteger leafCalls = new AtomicInteger();
    AtomicInteger parentCalls = new AtomicInteger();
    tester
        .getOrCreate(leaf)
        .setBuilder(
            (unused, env) -> {
              leafCalls.incrementAndGet();
              return new StringValue(input.get());
            });
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              parentCalls.incrementAndGet();
              SkyValue value = env.getValue(leaf);
              return value == null
                  ? null
                  : new StringValue("parent:" + ((StringValue) value).getValue());
            });
    SequencedRecordingDifferencer differencer = new SequencedRecordingDifferencer();
    InMemoryMemoizingEvaluator evaluator = memoizing(tester, differencer);
    assertThat(evaluator.evaluate(List.of(parent), evaluationContext()).get(parent))
        .isEqualTo(new StringValue("parent:one"));
    int callsAfterFirst = parentCalls.get();
    Version firstVersion = disk.getIfPresent(parent).getVersion();
    differencer.invalidate(List.of(leaf));
    assertThat(evaluator.evaluate(List.of(parent), evaluationContext()).get(parent))
        .isEqualTo(new StringValue("parent:one"));
    assertThat(leafCalls.get()).isEqualTo(2);
    assertThat(parentCalls.get()).isEqualTo(callsAfterFirst);
    assertThat(disk.getIfPresent(parent).getVersion()).isEqualTo(firstVersion);
    input.set("two");
    differencer.invalidate(List.of(leaf));
    assertThat(evaluator.evaluate(List.of(parent), evaluationContext()).get(parent))
        .isEqualTo(new StringValue("parent:two"));
    assertThat(leafCalls.get()).isEqualTo(3);
    assertThat(parentCalls.get()).isGreaterThan(callsAfterFirst);
    assertThat(firstVersion.lowerThan(disk.getIfPresent(parent).getVersion())).isTrue();
    assertThat(disk.getIfPresent(leaf).getReverseDepsForDoneEntry()).containsExactly(parent);
    assertThat(disk.getIfPresent(parent).getDirectDeps()).containsExactly(leaf);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void nativeInvalidatorLeavesUndemandedDirtyPayloadCold() throws Exception {
    AtomicInteger coldDecodes = new AtomicInteger();
    reopenWithCodec(countingCodec("cold:", coldDecodes));
    GraphTester tester = new GraphTester();
    SkyKey leaf = GraphTester.nonHermeticKey("shared-input");
    SkyKey demanded = key("demanded-parent");
    SkyKey cold = key("undemanded-parent");
    AtomicReference<String> input = new AtomicReference<>("one");
    AtomicInteger coldComputes = new AtomicInteger();
    tester.getOrCreate(leaf).setBuilder((unused, env) -> new StringValue(input.get()));
    for (SkyKey parent : List.of(demanded, cold)) {
      tester
          .getOrCreate(parent)
          .setBuilder(
              (unused, env) -> {
                if (parent.equals(cold)) {
                  coldComputes.incrementAndGet();
                }
                SkyValue value = env.getValue(leaf);
                return value == null
                    ? null
                    : new StringValue(
                        (parent.equals(cold) ? "cold:" : "warm:")
                            + ((StringValue) value).getValue());
              });
    }
    SequencedRecordingDifferencer differencer = new SequencedRecordingDifferencer();
    InMemoryMemoizingEvaluator evaluator = memoizing(tester, differencer);
    evaluator.evaluate(List.of(demanded, cold), evaluationContext());
    int originalComputes = coldComputes.get();
    coldDecodes.set(0);
    input.set("two");
    differencer.invalidate(List.of(leaf));
    assertThat(evaluator.evaluate(List.of(demanded), evaluationContext()).get(demanded))
        .isEqualTo(new StringValue("warm:two"));
    assertThat(disk.getIfPresent(cold).isDirty()).isTrue();
    assertThat(coldDecodes.get()).isEqualTo(0);
    assertThat(coldComputes.get()).isEqualTo(originalComputes);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(disk.getValues().get(cold)).isEqualTo(new StringValue("cold:one"));
    assertThat(coldDecodes.get()).isEqualTo(1);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(evaluator.evaluate(List.of(cold), evaluationContext()).get(cold))
        .isEqualTo(new StringValue("cold:two"));
    assertThat(coldComputes.get()).isGreaterThan(originalComputes);
  }

  @Test
  public void nativeKeyOnlyDeletionUsesDiskReverseClosureWithoutDecodingUnrelatedPayload()
      throws Exception {
    AtomicInteger unrelatedDecodes = new AtomicInteger();
    reopenWithCodec(countingCodec("unrelated", unrelatedDecodes));
    GraphTester tester = new GraphTester();
    SkyKey leaf = key("delete-leaf");
    SkyKey parent = key("delete-parent");
    SkyKey unrelated = key("delete-unrelated");
    tester.set(leaf, new StringValue("leaf"));
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              return env.getValue(leaf) == null ? null : new StringValue("parent");
            });
    tester.set(unrelated, new StringValue("unrelated"));
    InMemoryMemoizingEvaluator evaluator = memoizing(tester, new SequencedRecordingDifferencer());
    evaluator.evaluate(List.of(parent, unrelated), evaluationContext());
    unrelatedDecodes.set(0);
    evaluator.delete(candidate -> candidate.equals(leaf));
    evaluator.evaluate(List.of(), evaluationContext());
    assertThat(disk.getIfPresent(leaf)).isNull();
    assertThat(disk.getIfPresent(parent)).isNull();
    assertThat(disk.getIfPresent(unrelated).isDone()).isTrue();
    assertThat(unrelatedDecodes.get()).isEqualTo(0);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void nativeDirtyGcUsesDiskMetadataToKeepOnlyChangePrunableDiamond(
      @TestParameter boolean changedInput) throws Exception {
    AtomicInteger derivedDecodes = new AtomicInteger();
    reopenWithCodec(countingCodec("derived:", derivedDecodes));
    GraphTester tester = new GraphTester();
    SkyKey leaf = GraphTester.nonHermeticKey("gc-input");
    SkyKey left = key("gc-left");
    SkyKey right = key("gc-right");
    SkyKey top = key("gc-top");
    AtomicReference<String> input = new AtomicReference<>("one");
    AtomicInteger derivedComputes = new AtomicInteger();
    tester.getOrCreate(leaf).setBuilder((unused, env) -> new StringValue(input.get()));
    for (SkyKey child : List.of(left, right)) {
      tester
          .getOrCreate(child)
          .setBuilder(
              (unused, env) -> {
                derivedComputes.incrementAndGet();
                SkyValue value = env.getValue(leaf);
                return value == null
                    ? null
                    : new StringValue("derived:" + ((StringValue) value).getValue());
              });
    }
    tester
        .getOrCreate(top)
        .setBuilder(
            (unused, env) -> {
              derivedComputes.incrementAndGet();
              SkyframeLookupResult deps = env.getValuesAndExceptions(List.of(left, right));
              StringValue leftValue = (StringValue) deps.get(left);
              StringValue rightValue = (StringValue) deps.get(right);
              return env.valuesMissing()
                  ? null
                  : new StringValue(leftValue.getValue() + "+" + rightValue.getValue());
            });
    SequencedRecordingDifferencer differencer = new SequencedRecordingDifferencer();
    InMemoryMemoizingEvaluator evaluator = memoizing(tester, differencer);
    assertThat(evaluator.evaluate(List.of(top), evaluationContext()).get(top))
        .isEqualTo(new StringValue("derived:one+derived:one"));
    int initialComputes = derivedComputes.get();
    if (changedInput) {
      input.set("two");
    }
    differencer.invalidate(List.of(leaf));
    // Rebuild only the external observation, leaving all three derived nodes idle and dirty.
    evaluator.evaluate(List.of(leaf), evaluationContext());
    derivedDecodes.set(0);
    InMemoryNodeEntry.ChangePruningMetadata metadata =
        disk.getIfPresent(top).getChangePruningMetadata();
    assertThat(metadata.lastBuildDeps()).containsExactly(left, right).inOrder();
    assertThat(metadata.lastEvaluatedVersion()).isEqualTo(IntVersion.of(0));
    assertThat(disk.getIfPresent(leaf).getChangePruningMetadata()).isNull();
    evaluator.deleteDirty(0, /* keepChangePrunableNodes= */ true);
    assertThat(derivedDecodes.get()).isEqualTo(0);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    evaluator.evaluate(List.of(), evaluationContext());
    for (SkyKey node : List.of(left, right, top)) {
      if (changedInput) {
        assertThat(disk.getIfPresent(node)).isNull();
      } else {
        assertThat(disk.getIfPresent(node).isDirty()).isTrue();
      }
    }
    assertThat(derivedDecodes.get()).isEqualTo(0);
    String expected = changedInput ? "derived:two+derived:two" : "derived:one+derived:one";
    assertThat(evaluator.evaluate(List.of(top), evaluationContext()).get(top))
        .isEqualTo(new StringValue(expected));
    if (changedInput) {
      assertThat(derivedComputes.get()).isGreaterThan(initialComputes);
    } else {
      assertThat(derivedComputes.get()).isEqualTo(initialComputes);
    }
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void liveViewsAndFencedKeysetIterationDoNotDecodePayloadsForMetadata() throws Exception {
    AtomicInteger decodes = new AtomicInteger();
    reopenWithCodec(countingCodec("view:", decodes));
    SkyKey done = key("view-done");
    SkyKey dirty = key("view-dirty");
    SkyKey pending = key("view-pending");
    complete(
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(done)).get(done),
        new StringValue("view:done"),
        1);
    complete(
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(dirty)).get(dirty),
        new StringValue("view:dirty"),
        1);
    graph.createIfAbsentBatch(null, Reason.OTHER, List.of(pending));
    graph.get(null, Reason.OTHER, dirty).markDirty(DirtyType.CHANGE);
    decodes.set(0);
    Map<SkyKey, SkyValue> all = disk.getValues();
    Map<SkyKey, SkyValue> completed = disk.getDoneValues();
    Collection<InMemoryNodeEntry> nodes = disk.getAllNodeEntries();
    assertThat(all.size()).isEqualTo(3);
    assertThat(all.keySet()).containsExactly(done, dirty, pending);
    assertThat(completed.keySet()).containsExactly(done);
    assertThat(nodes.size()).isEqualTo(3);
    disk.parallelForEach(
        entry -> {
          entry.getKey();
          entry.isDone();
          entry.isDirty();
          entry.getVersion();
        });
    assertThat(decodes.get()).isEqualTo(0);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(all.get(dirty)).isEqualTo(new StringValue("view:dirty"));
    assertThat(completed.get(dirty)).isNull();
    assertThat(decodes.get()).isEqualTo(1);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThrows(UnsupportedOperationException.class, () -> all.remove(done));
    Iterator<InMemoryNodeEntry> beforeAppend = nodes.iterator();
    SkyKey later = key("view-later");
    complete(
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(later)).get(later),
        new StringValue("view:later"),
        1);
    List<SkyKey> fenced = new ArrayList<>();
    beforeAppend.forEachRemaining(entry -> fenced.add(entry.getKey()));
    assertThat(fenced).containsExactly(done, dirty, pending);
    assertThat(all.keySet()).containsExactly(done, dirty, pending, later);
    disk.removeIfDone(dirty);
    assertThat(all.containsKey(dirty)).isTrue();
    disk.removeIfDone(done);
    assertThat(all.containsKey(done)).isFalse();
  }

  private InMemoryMemoizingEvaluator memoizing(GraphTester tester, Differencer differencer) {
    InMemoryMemoizingEvaluator evaluator =
        new InMemoryMemoizingEvaluator(
            tester.getSkyFunctionMap(),
            differencer,
            EvaluationProgressReceiver.NULL,
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            /* keepEdges= */ true,
            /* usePooledInterning= */ false);
    evaluator.injectGraphTransformerForTesting(
        new MemoizingEvaluator.GraphTransformerForTesting() {
          @Override
          public InMemoryGraph transform(InMemoryGraph original) {
            return disk;
          }

          @Override
          public ProcessableGraph transform(ProcessableGraph original) {
            return disk;
          }
        });
    assertThat(evaluator.getInMemoryGraph()).isSameInstanceAs(disk);
    return evaluator;
  }

  @Test
  public void liveValueViewsDoNotMaterializeGraphKeysOrPayloads() throws Exception {
    for (int i = 0; i < 32; i++) {
      SkyKey key = key("lazy-view-" + i);
      complete(
          graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key),
          new StringValue("lazy:value"),
          1);
    }
    disk.close();
    AtomicInteger decodes = new AtomicInteger();
    disk =
        new DiskBackedProcessableGraph(
            path, countingCodec("lazy:", decodes), new Limits(1200, 256, 128));
    graph = disk;
    Map<SkyKey, SkyValue> values = disk.getValues();
    Map<SkyKey, SkyValue> doneValues = disk.getDoneValues();
    Iterator<SkyKey> keys = values.keySet().iterator();
    Iterator<Map.Entry<SkyKey, SkyValue>> entries = doneValues.entrySet().iterator();
    assertThat(values.size()).isEqualTo(32);
    assertThat(doneValues.size()).isEqualTo(32);
    assertThat(doneValues.containsKey(key("lazy-view-31"))).isTrue();
    assertThat(disk.snapshot().liveWrappers()).isEqualTo(0);
    assertThat(disk.snapshot().reservedBytes()).isEqualTo(0);
    assertThat(decodes.get()).isEqualTo(0);

    assertThat(keys.hasNext()).isTrue();
    assertThat(entries.hasNext()).isTrue();
    // Both iterators buffer the same first native node, not two graph-sized key/value lists.
    assertThat(disk.snapshot().liveWrappers()).isEqualTo(1);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(decodes.get()).isEqualTo(0);
    assertThat(keys.next()).isEqualTo(key("lazy-view-0"));
  }

  @Test
  public void keysetIteratorCapacityRejectionDoesNotSkipTheUnreturnedRow() throws Exception {
    for (String name : List.of("first", "second", "third")) {
      SkyKey key = key(name);
      complete(
          graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key),
          new StringValue(name),
          1);
    }
    disk.close();
    disk = new DiskBackedProcessableGraph(path, new TestCodec(), new Limits(1200, 256, 128));
    graph = disk;
    Iterator<InMemoryNodeEntry> entries = disk.getAllNodeEntries().iterator();
    List<InMemoryNodeEntry> held = new ArrayList<>();
    held.add(entries.next());
    held.add(entries.next());
    assertThat(held.get(0).getKey()).isEqualTo(key("first"));
    assertThat(held.get(1).getKey()).isEqualTo(key("second"));
    assertThrows(DiskBackedProcessableGraph.CapacityException.class, entries::hasNext);
    assertThat(disk.snapshot().liveWrappers()).isEqualTo(2);
    WeakReference<InMemoryNodeEntry> released = new WeakReference<>(held.remove(0));
    GcFinalization.awaitClear(released);
    // Clearing and ReferenceQueue enqueueing are distinct GC steps. Retry after the backend has
    // observed reclamation, rather than assuming the first externally cleared weak ref is queued.
    GcFinalization.awaitDone(() -> disk.snapshot().liveWrappers() == 1);

    assertThat(entries.hasNext()).isTrue();
    assertThat(entries.next().getKey()).isEqualTo(key("third"));
    assertThat(entries.hasNext()).isFalse();
    assertThat(held.get(0).getKey()).isEqualTo(key("second"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(disk.snapshot().reservedBytes()).isAtMost(1200L);
  }

  private static EvaluationContext evaluationContext() {
    return EvaluationContext.newBuilder()
        .setParallelism(4)
        .setEventHandler(new StoredEventHandler())
        .build();
  }

  private static TestCodec countingCodec(String prefix, AtomicInteger counter) {
    return new TestCodec() {
      @Override
      public SkyValue decodeValue(byte[] bytes) throws IOException {
        SkyValue value = super.decodeValue(bytes);
        if (ValueWithMetadata.justValue(value) instanceof StringValue text
            && text.getValue().startsWith(prefix)) {
          counter.incrementAndGet();
        }
        return value;
      }
    };
  }

  private void reopenWithCodec(TestCodec codec) throws IOException {
    disk.close();
    disk = new DiskBackedProcessableGraph(path, codec, LIMITS);
    graph = disk;
  }

  @Test
  public void liveEscapedWrapperReservationsCannotBeReclaimedBeforeCollection() throws Exception {
    disk.close();
    disk =
        new DiskBackedProcessableGraph(
            temporaryFolder.getRoot().toPath().resolve("small.sqlite"),
            new TestCodec(),
            new Limits(1800, 256, 128));
    graph = disk;
    NodeEntry first =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("a"))).get(key("a"));
    NodeEntry second =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("b"))).get(key("b"));
    NodeEntry third =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("c"))).get(key("c"));
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("d"))));
    assertThat(disk.snapshot().liveWrappers()).isEqualTo(3);
    assertThat(disk.snapshot().reservedBytes()).isAtMost(1800L);
    // Keep references observably alive through the failed reservation.
    assertThat(graph.get(null, Reason.OTHER, key("a"))).isSameInstanceAs(first);
    assertThat(graph.get(null, Reason.OTHER, key("b"))).isSameInstanceAs(second);
    assertThat(graph.get(null, Reason.OTHER, key("c"))).isSameInstanceAs(third);
  }

  @Test
  public void activeLimitRejectsBeforeSchedulingAndReleasesCompletedIndexEntry() throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(1, 2, 2, 2, 2, 128));
    NodeEntry first =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("first"))).get(key("first"));
    NodeEntry second =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("second"))).get(key("second"));
    assertThat(first.addReverseDepAndCheckIfDone(null)).isEqualTo(DependencyState.NEEDS_SCHEDULING);
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> second.addReverseDepAndCheckIfDone(null));
    assertThat(second.getLifecycleState()).isEqualTo(NodeEntry.LifecycleState.NOT_YET_EVALUATING);
    first.markRebuilding();
    first.setValue(new StringValue("first"), IntVersion.of(1), null);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    complete(second, new StringValue("second"), 1);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(disk.snapshot().peakActiveDelegates()).isEqualTo(1);
    assertThat(disk.snapshot().capacityRejections()).isEqualTo(1);
  }

  @Test
  public void directGrowthRejectionLeavesNativeGroupsAndAdmissionUnchanged() throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(2, 1, 1, 2, 2, 128));
    NodeEntry entry = startNode("direct-limit");
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> entry.addTemporaryDirectDepGroup(List.of(key("a"), key("b"))));
    assertThat(entry.getTemporaryDirectDeps().numElements()).isEqualTo(0);
    assertThat(entry.getTemporaryDirectDeps().numGroups()).isEqualTo(0);
    entry.addSingletonTemporaryDirectDep(key("a"));
    assertThat(entry.getTemporaryDirectDeps().getAllElementsAsIterable()).containsExactly(key("a"));
    GroupedDeps escaped = entry.getTemporaryDirectDeps();
    escaped.appendGroup(List.of(key("outside"), key("mutation")));
    assertThat(entry.getTemporaryDirectDeps().getAllElementsAsIterable()).containsExactly(key("a"));
    graph.remove(key("direct-limit"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void edgeKeyByteRejectionDoesNotPartiallyAdmitAGroup() throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(2, 4, 4, 4, 4, 8));
    NodeEntry entry = startNode("key-limit");
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> entry.addTemporaryDirectDepGroup(List.of(key("four"), key("five"))));
    assertThat(entry.getTemporaryDirectDeps().numElements()).isEqualTo(0);
    entry.addSingletonTemporaryDirectDep(key("a"));
    assertThat(entry.getTemporaryDirectDeps().getAllElementsAsIterable()).containsExactly(key("a"));
    graph.remove(key("key-limit"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void reverseGrowthRejectionPreservesOriginalParentAndSignalSet() throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(2, 2, 2, 1, 2, 128));
    NodeEntry entry =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("child"))).get(key("child"));
    assertThat(entry.addReverseDepAndCheckIfDone(key("parent")))
        .isEqualTo(DependencyState.NEEDS_SCHEDULING);
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> entry.addReverseDepAndCheckIfDone(key("other")));
    entry.markRebuilding();
    assertThat(entry.setValue(new StringValue("done"), IntVersion.of(1), null))
        .containsExactly(key("parent"));
    assertThat(entry.getReverseDepsForDoneEntry()).containsExactly(key("parent"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void pendingReverseOperationLimitRejectsBeforeAppendingCheck() throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(2, 2, 2, 4, 1, 128));
    NodeEntry entry =
        graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key("child"))).get(key("child"));
    entry.addReverseDepAndCheckIfDone(key("parent"));
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> entry.checkIfDoneForDirtyReverseDep(key("parent")));
    assertThat(entry.getInProgressReverseDeps()).containsExactly(key("parent"));
    graph.remove(key("child"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void nativeCapacityAbortCanBeDeletedWithoutLeakingActiveReservations(
      @TestParameter boolean excessiveDepth) throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(2, 2, 2, 4, 4, 256));
    GraphTester tester = new GraphTester();
    SkyKey root = key("abort-root");
    SkyKey middle = key("abort-middle");
    SkyKey leaf = key("abort-leaf");
    SkyKey third = key("abort-third");
    tester.set(leaf, new StringValue("leaf"));
    tester.set(third, new StringValue("third"));
    tester.getOrCreate(middle).setBuilder((unused, env) -> env.getValue(leaf));
    tester
        .getOrCreate(root)
        .setBuilder(
            (unused, env) -> {
              if (excessiveDepth) {
                return env.getValue(middle);
              }
              env.getValuesAndExceptions(List.of(middle, leaf, third));
              return env.valuesMissing() ? null : new StringValue("unexpected");
            });
    InMemoryMemoizingEvaluator evaluator = memoizing(tester, new SequencedRecordingDifferencer());
    RuntimeException failure =
        assertThrows(
            RuntimeException.class, () -> evaluator.evaluate(List.of(root), evaluationContext()));
    assertThat(hasCapacityCause(failure)).isTrue();
    assertThat(disk.snapshot().activeDelegates()).isAtMost(2);
    assertThat(disk.snapshot().capacityRejections()).isGreaterThan(0);
    evaluator.delete(unused -> true);
    evaluator.evaluate(List.of(), evaluationContext());
    for (SkyKey removed : List.of(root, middle, leaf, third)) {
      assertThat(disk.getIfPresent(removed)).isNull();
    }
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    tester.set("after-abort", new StringValue("recovered"));
    assertThat(
            evaluator
                .evaluate(List.of(key("after-abort")), evaluationContext())
                .get(key("after-abort")))
        .isEqualTo(new StringValue("recovered"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void nativeWindowedDiamondsBoundActiveRegistryAsCompletedRowsGrow(
      @TestParameter({"4", "32"}) int diamonds) throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(8, 128, 128, 4, 8, 8192));
    GraphTester tester = new GraphTester();
    AtomicInteger completions = new AtomicInteger();
    List<SkyKey> roots = new ArrayList<>();
    for (int i = 0; i < diamonds; i++) {
      SkyKey leaf = key("window-" + i + "-leaf");
      SkyKey left = key("window-" + i + "-left");
      SkyKey right = key("window-" + i + "-right");
      SkyKey top = key("window-" + i + "-top");
      roots.add(top);
      tester
          .getOrCreate(leaf)
          .setBuilder(
              (unused, env) -> {
                completions.incrementAndGet();
                return new StringValue("value");
              });
      for (SkyKey child : List.of(left, right)) {
        tester
            .getOrCreate(child)
            .setBuilder(
                (unused, env) -> {
                  SkyValue value = env.getValue(leaf);
                  if (value != null) {
                    completions.incrementAndGet();
                  }
                  return value;
                });
      }
      tester
          .getOrCreate(top)
          .setBuilder(
              (unused, env) -> {
                SkyframeLookupResult deps = env.getValuesAndExceptions(List.of(left, right));
                SkyValue value = deps.get(left);
                deps.get(right);
                if (env.valuesMissing()) {
                  return null;
                }
                completions.incrementAndGet();
                return value;
              });
    }
    SkyKey controller = GraphTester.skipBatchPrefetchKey("window-controller");
    tester
        .getOrCreate(controller)
        .setBuilder(
            (unused, env) -> {
              WindowState state = env.getState(WindowState::new);
              while (state.next < roots.size()) {
                if (env.getValue(roots.get(state.next)) == null) {
                  return null;
                }
                state.next++;
              }
              return new StringValue("all done");
            });
    InMemoryMemoizingEvaluator evaluator = memoizing(tester, new SequencedRecordingDifferencer());
    assertThat(evaluator.evaluate(List.of(controller), evaluationContext()).get(controller))
        .isEqualTo(new StringValue("all done"));
    assertThat(completions.get()).isEqualTo(4 * diamonds);
    assertThat(disk.snapshot().peakActiveDelegates()).isAtMost(8);
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(disk.snapshot().nodes()).isAtLeast(4L * diamonds + 1);
    GcFinalization.awaitDone(() -> disk.snapshot().liveWrappers() == 0);
    assertThat(disk.snapshot().reservedBytes()).isEqualTo(0);
    evaluator.evaluate(List.of(roots.getFirst(), roots.getLast()), evaluationContext());
    assertThat(completions.get()).isEqualTo(4 * diamonds);
    assertThat(disk.snapshot().capacityRejections()).isEqualTo(0);
  }

  private static final class WindowState implements SkyKeyComputeState {
    int next;
  }

  @Test
  public void invocationWindowReturnsCompactedCreditsWhileSiblingRemainsBlocked(
      @TestParameter boolean cachedFirstFastChild) throws Exception {
    try (InvocationLedger ledger = new InvocationLedger(temporaryFolder.newFile().toPath())) {
      DiskController controller = new DiskController(ledger.id, ledger, 2);
      openInvocationGraph(controller, new GrowthLimits(3, 2, 2, 2, 2, 64));
      GraphTester tester = new GraphTester();
      SettableFuture<Void> releaseSlow = SettableFuture.create();
      SkyKey slow = key("receipt-slow");
      tester
          .getOrCreate(slow)
          .setBuilder(
              (unused, env) -> {
                if (!releaseSlow.isDone()) {
                  env.dependOnFuture(releaseSlow);
                  return null;
                }
                return new StringValue("slow");
              });
      List<SkyKey> children = new ArrayList<>();
      children.add(slow);
      AtomicInteger fastComputations = new AtomicInteger();
      for (int i = 0; i < 256; i++) {
        boolean last = i == 255;
        SkyKey child = key("receipt-fast-" + i);
        children.add(child);
        tester
            .getOrCreate(child)
            .setBuilder(
                (unused, env) -> {
                  fastComputations.incrementAndGet();
                  assertThat(releaseSlow.isDone()).isFalse();
                  if (last) {
                    assertThat(ledger.records.get()).isEqualTo(255);
                    releaseSlow.set(null);
                  }
                  return new StringValue("fast");
                });
      }
      if (cachedFirstFastChild) {
        evaluate(tester, children.get(1), 1);
      }
      ParallelEvaluator evaluator = evaluator(tester, 2);
      AtomicBoolean droppedCursor = new AtomicBoolean();
      AtomicInteger peakEdges = new AtomicInteger();
      installInvocationController(
          tester,
          controller,
          children,
          () -> {
            if (ledger.records.get() >= 128
                && evaluator
                        .evaluatorContext
                        .invocationController(controller)
                        .pendingCountForTesting()
                    == 2
                && droppedCursor.compareAndSet(false, true)) {
              evaluator.stateCache.invalidateAll();
            }
          },
          peakEdges);

      EvaluationResult<SkyValue> result = evaluateInvocation(controller, evaluator);

      assertThat(result.hasError()).isFalse();
      assertThat(result.get(controller)).isEqualTo(new StringValue("receipts complete"));
      assertThat(droppedCursor.get()).isTrue();
      assertThat(fastComputations.get()).isEqualTo(256);
      assertThat(ledger.records.get()).isEqualTo(257);
      assertThat(peakEdges.get()).isAtMost(2);
      assertThat(disk.get(null, Reason.OTHER, controller).getDirectDeps()).isEmpty();
      assertThat(evaluator.evaluatorContext.invocationController(controller).retiredForTesting())
          .isEqualTo(257);
      assertThat(disk.snapshot().peakActiveDelegates()).isAtMost(3);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
      assertThat(disk.snapshot().capacityRejections()).isEqualTo(0);
      for (SkyKey child : children) {
        assertThat(disk.get(null, Reason.OTHER, child).getReverseDepsForDoneEntry()).isEmpty();
      }
      disk.remove(controller);
      assertThat(disk.getIfPresent(controller)).isNull();
      // Every native evaluation injects this sentinel independently of the controller's children.
      assertThat(disk.getIfPresent(ErrorTransienceValue.KEY).isDone()).isTrue();
      assertThat(disk.snapshot().doneNodes()).isEqualTo(children.size() + 1);
      evaluate(tester, children.get(1), 3);
      evaluate(tester, children.getLast(), 4);
      assertThat(fastComputations.get()).isEqualTo(256);
      GcFinalization.awaitDone(() -> disk.snapshot().liveWrappers() == 0);
      assertThat(disk.snapshot().reservedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void ordinaryDependencyRemovalDoesNotReturnBackingCapacityCredit() throws Exception {
    reopenWithGrowthLimits(new GrowthLimits(1, 1, 1, 1, 1, 16));
    NodeEntry ordinary = startNode("ordinary-removal");
    ordinary.addSingletonTemporaryDirectDep(key("first"));
    ordinary.removeUnfinishedDeps(Set.of(key("first")));
    assertThat(ordinary.getTemporaryDirectDeps().numElements()).isEqualTo(0);
    assertThrows(
        DiskBackedProcessableGraph.CapacityException.class,
        () -> ordinary.addSingletonTemporaryDirectDep(key("second")));
    assertThat(ordinary.getTemporaryDirectDeps().numElements()).isEqualTo(0);
    disk.remove(key("ordinary-removal"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  @Test
  public void invocationRetirementRefundsOriginalRepresentativeBytes(
      @TestParameter boolean longerRetirementAlias) throws Exception {
    try (InvocationLedger ledger = new InvocationLedger(temporaryFolder.newFile().toPath())) {
      DiskController controller = new DiskController(ledger.id, ledger, 2);
      InvocationCodec invocationCodec = new InvocationCodec(controller);
      CosmeticCodec codec =
          new CosmeticCodec() {
            @Override
            public String formatId() {
              return "invocation-cosmetic-v1:" + controller.invocationId();
            }

            @Override
            public byte[] encodeKey(SkyKey key, int limit) throws IOException {
              return key.equals(controller)
                  ? invocationCodec.encodeKey(key, limit)
                  : super.encodeKey(key, limit);
            }

            @Override
            public SkyKey decodeKey(byte[] bytes) throws IOException {
              return bytes.length > 0 && bytes[0] == 4
                  ? invocationCodec.decodeKey(bytes)
                  : super.decodeKey(bytes);
            }
          };
      int admittedOwnerLength = longerRetirementAlias ? 1 : 1024;
      CosmeticKey admitted = new CosmeticKey("a", "x".repeat(admittedOwnerLength));
      CosmeticKey retired = new CosmeticKey("a", "y".repeat(longerRetirementAlias ? 1024 : 1));
      CosmeticKey blocked = new CosmeticKey("b", "z");
      long byteLimit =
          codec.encodeKey(admitted, 4096).length + codec.encodeKey(blocked, 4096).length;
      disk.close();
      path = temporaryFolder.getRoot().toPath().resolve("retirement-identity.sqlite");
      disk =
          new DiskBackedProcessableGraph(
              path, codec, LIMITS, new GrowthLimits(1, 2, 2, 0, 0, byteLimit));
      graph = disk;
      NodeEntry entry =
          disk.createIfAbsentBatch(null, Reason.OTHER, List.of(controller)).get(controller);
      entry.addReverseDepAndCheckIfDone(null);
      entry.markRebuilding();
      entry.addTemporaryDirectDepGroup(List.of(admitted, blocked));
      entry.signalDep(IntVersion.of(1), admitted);
      entry.retireInvocationDependencies(Set.of(retired));
      assertThat(entry.getTemporaryDirectDeps().getAllElementsAsIterable())
          .containsExactly(blocked);

      CosmeticKey oversized = new CosmeticKey("c", "x".repeat(admittedOwnerLength + 16));
      assertThat(
              assertThrows(
                  DiskBackedProcessableGraph.CapacityException.class,
                  () -> entry.addSingletonTemporaryDirectDep(oversized)))
          .hasMessageThat()
          .contains("edge key bytes");
      CosmeticKey fitsOriginalCredit = new CosmeticKey("d", "x".repeat(admittedOwnerLength));
      entry.addSingletonTemporaryDirectDep(fitsOriginalCredit);
      assertThat(entry.getTemporaryDirectDeps().getAllElementsAsIterable())
          .containsExactly(blocked, fitsOriginalCredit)
          .inOrder();
      disk.remove(controller);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    }
  }

  @Test
  public void growingSemanticPrefixDoesNotMultiplyRetirementWork(
      @TestParameter({"128", "512", "2048"}) int count, @TestParameter boolean diskBackend)
      throws Exception {
    try (InvocationLedger ledger = new InvocationLedger(temporaryFolder.newFile().toPath())) {
      DiskController controller = new DiskController(ledger.id, ledger, 2);
      AtomicInteger hashes = new AtomicInteger();
      AtomicInteger encodes = new AtomicInteger();
      if (diskBackend) {
        disk.close();
        path = temporaryFolder.getRoot().toPath().resolve("growing-invocation.sqlite");
        disk =
            new DiskBackedProcessableGraph(
                path,
                new InvocationCodec(controller, hashes, encodes),
                LIMITS,
                new GrowthLimits(3, count + 2, count + 2, 2, 2, 32L * count + 128));
        graph = disk;
      } else {
        graph = InMemoryGraph.create(/* usePooledInterning= */ false);
      }
      GraphTester tester = new GraphTester();
      SettableFuture<Void> blocked = SettableFuture.create();
      SkyKey slow = key("growing-blocked");
      tester
          .getOrCreate(slow)
          .setBuilder(
              (unused, env) -> {
                if (!blocked.isDone()) {
                  env.dependOnFuture(Futures.nonCancellationPropagating(blocked));
                  return null;
                }
                return new StringValue("released");
              });
      List<SkyKey> semantic = new ArrayList<>();
      List<SkyKey> completion = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        SkyKey dependency = new CountingSemanticKey("s" + i, hashes);
        semantic.add(dependency);
        tester.set(dependency, new StringValue("semantic"));
        SkyKey fast = key("growing-fast-" + i);
        completion.add(fast);
        boolean last = i == count - 1;
        tester
            .getOrCreate(fast)
            .setBuilder(
                (unused, env) -> {
                  assertThat(blocked.isDone()).isFalse();
                  if (last) {
                    assertThat(ledger.records.get()).isEqualTo(count - 1);
                    blocked.set(null);
                  }
                  return new StringValue("fast");
                });
      }
      AtomicReference<GroupedDeps> escaped = new AtomicReference<>();
      tester
          .getOrCreate(controller)
          .setBuilder(
              (unused, env) -> {
                var states = env.getState(ClassToInstanceMapSkyKeyComputeState::new);
                PartialReevaluationMailbox.from(states).getMail();
                GrowingCursor cursor = states.getInstance(GrowingCursor.class, GrowingCursor::new);
                if (diskBackend && escaped.compareAndSet(null, env.getTemporaryDirectDeps())) {
                  assertThrows(
                      UnsupportedOperationException.class,
                      () -> escaped.get().appendSingleton(key("bypass")));
                  assertThrows(
                      UnsupportedOperationException.class,
                      () -> escaped.get().remove(Set.of(slow)));
                }
                if (!cursor.slowDone) {
                  cursor.slowDone = env.requestInvocationCompletion(slow);
                }
                while (cursor.next < count) {
                  if (!cursor.admitted) {
                    if (env.getValue(semantic.get(cursor.next)) == null) {
                      return null;
                    }
                    cursor.admitted = true;
                  }
                  if (!env.requestInvocationCompletion(completion.get(cursor.next))) {
                    return null;
                  }
                  cursor.admitted = false;
                  cursor.next++;
                }
                return cursor.slowDone ? new StringValue("growing complete") : null;
              });
      hashes.set(0);
      encodes.set(0);
      EvaluationResult<SkyValue> result = evaluateInvocation(controller, evaluator(tester, 1));
      // Count actual key/index work through the evaluator, including dependency-view acquisition.
      // The old per-receipt copies/rehashes exceed this linear budget at 512 and 2048 children.
      assertThat(hashes.get()).isAtMost(300 * count);
      assertThat(encodes.get()).isAtMost(50 * count);
      assertThat(result.hasError()).isFalse();
      assertThat(result.get(controller)).isEqualTo(new StringValue("growing complete"));
      assertThat(ledger.records.get()).isEqualTo(count + 1);
      assertThat(graph.get(null, Reason.OTHER, controller).getDirectDeps())
          .containsExactlyElementsIn(semantic)
          .inOrder();
      for (SkyKey child : completion) {
        assertThat(graph.get(null, Reason.OTHER, child).getReverseDepsForDoneEntry()).isEmpty();
      }
      for (SkyKey child : semantic) {
        assertThat(graph.get(null, Reason.OTHER, child).getReverseDepsForDoneEntry())
            .containsExactly(controller);
      }
      assertThat(
              graph
                  .get(null, Reason.OTHER, semantic.getFirst())
                  .markDirty(DirtyType.CHANGE)
                  .getReverseDepsUnsafe())
          .containsExactly(controller);
      if (diskBackend) {
        assertThrows(
            DiskBackedProcessableGraph.StaleEntryException.class,
            () -> escaped.get().numElements());
        assertThat(disk.snapshot().capacityRejections()).isEqualTo(0);
        assertThat(disk.snapshot().peakActiveDelegates()).isAtMost(3);
      }
    }
  }

  private static final class GrowingCursor implements SkyKeyComputeState {
    int next;
    boolean admitted;
    boolean slowDone;
  }

  private static final class CountingSemanticKey implements SkyKey {
    final String name;
    final AtomicInteger hashes;

    CountingSemanticKey(String name, AtomicInteger hashes) {
      this.name = name;
      this.hashes = hashes;
    }

    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }

    @Override
    public int hashCode() {
      hashes.incrementAndGet();
      return name.hashCode();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CountingSemanticKey key && name.equals(key.name);
    }
  }

  @Test
  public void failedInvocationRetirementCannotCertifyReusableGraph() throws Exception {
    try (InvocationLedger ledger = new InvocationLedger(temporaryFolder.newFile().toPath())) {
      DiskController controller = new DiskController(ledger.id, ledger, 1);
      openInvocationGraph(controller, new GrowthLimits(1, 1, 1, 1, 1, 64));
      NodeEntry entry =
          disk.createIfAbsentBatch(null, Reason.OTHER, List.of(controller)).get(controller);
      entry.addReverseDepAndCheckIfDone(null);
      entry.markRebuilding();
      entry.addSingletonTemporaryDirectDep(key("declared"));
      assertThrows(
          IllegalStateException.class,
          () -> entry.retireInvocationDependencies(Set.of(key("undeclared"))));
      assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, disk::snapshot);
      disk.close();
      assertThrows(
          IOException.class,
          () -> new DiskBackedProcessableGraph(path, new InvocationCodec(controller), LIMITS));
    }
  }

  @Test
  public void invocationLedgerFailureAbortsDiskGraphWithoutWaitingForBlockedSibling()
      throws Exception {
    try (InvocationLedger ledger = new InvocationLedger(temporaryFolder.newFile().toPath())) {
      DiskController controller = new DiskController(ledger.id, ledger, 2);
      openInvocationGraph(controller, new GrowthLimits(3, 2, 2, 2, 2, 64));
      GraphTester tester = new GraphTester();
      SkyKey slow = key("blocked-receipt");
      SkyKey failure = key("failed-receipt");
      SettableFuture<Void> blocked = SettableFuture.create();
      tester
          .getOrCreate(slow)
          .setBuilder(
              (unused, env) -> {
                // Evaluator abort may cancel its wait, but must never release this external gate.
                env.dependOnFuture(Futures.nonCancellationPropagating(blocked));
                return null;
              });
      tester.set(failure, new StringValue("completed child"));
      ledger.failRecord = failure;
      installInvocationController(
          tester, controller, List.of(slow, failure), () -> {}, new AtomicInteger());
      try {
        EvaluationResult<SkyValue> result = evaluateInvocation(controller, evaluator(tester, 1));
        assertThat(result.hasError()).isTrue();
        assertThat(result.getError(controller).getException())
            .hasMessageThat()
            .contains("ledger failed");
        assertThat(blocked.isDone()).isFalse();
        assertThat(blocked.isCancelled()).isFalse();
        assertThat(ledger.records.get()).isEqualTo(0);
        assertThat(ledger.contains(failure).get()).isFalse();
        assertThat(disk.getIfPresent(controller).isDone()).isFalse();
        // ParallelEvaluator leaves interrupted in-flight generations for its caller's cleanup.
        // Retire the abandoned root and child only after eval has quiesced; the successful child
        // stays on disk and remains reusable without a completion receipt.
        NodeEntry completed = disk.get(null, Reason.OTHER, failure);
        if (completed.getReverseDepsForDoneEntry().contains(controller)) {
          completed.removeReverseDep(controller);
        }
        disk.remove(controller);
        disk.remove(slow);
        assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
        assertThat(disk.getIfPresent(controller)).isNull();
        assertThat(disk.get(null, Reason.OTHER, failure).getReverseDepsForDoneEntry()).isEmpty();
        assertThat(evaluate(tester, failure, 2).get(failure))
            .isEqualTo(new StringValue("completed child"));
      } finally {
        blocked.cancel(true);
      }
    }
  }

  private void openInvocationGraph(DiskController controller, GrowthLimits growthLimits)
      throws IOException {
    disk.close();
    path = temporaryFolder.getRoot().toPath().resolve("invocation-graph.sqlite");
    disk =
        new DiskBackedProcessableGraph(path, new InvocationCodec(controller), LIMITS, growthLimits);
    graph = disk;
  }

  private static void installInvocationController(
      GraphTester tester,
      DiskController controller,
      List<SkyKey> children,
      Runnable observer,
      AtomicInteger peakEdges) {
    tester
        .getOrCreate(controller)
        .setBuilder(
            (unused, env) -> {
              peakEdges.accumulateAndGet(env.getTemporaryDirectDeps().numElements(), Math::max);
              observer.run();
              ClassToInstanceMapSkyKeyComputeState states =
                  env.getState(ClassToInstanceMapSkyKeyComputeState::new);
              PartialReevaluationMailbox.from(states).getMail();
              InvocationCursor cursor =
                  states.getInstance(InvocationCursor.class, InvocationCursor::new);
              for (Iterator<SkyKey> iterator = cursor.pending.iterator(); iterator.hasNext(); ) {
                if (env.requestInvocationCompletion(iterator.next())) {
                  iterator.remove();
                  cursor.completed++;
                }
              }
              while (cursor.pending.size() < controller.maxPendingCompletions()
                  && cursor.next < children.size()) {
                SkyKey child = children.get(cursor.next++);
                if (env.requestInvocationCompletion(child)) {
                  cursor.completed++;
                } else {
                  cursor.pending.add(child);
                }
              }
              return cursor.completed == children.size()
                  ? new StringValue("receipts complete")
                  : null;
            });
  }

  private static EvaluationResult<SkyValue> evaluateInvocation(
      DiskController controller, ParallelEvaluator evaluator) throws Exception {
    AtomicReference<EvaluationResult<SkyValue>> result = new AtomicReference<>();
    TestThread thread = new TestThread(() -> result.set(evaluator.eval(List.of(controller))));
    thread.start();
    try {
      thread.joinAndAssertState(60_000);
    } finally {
      if (thread.isAlive()) {
        thread.interrupt();
        thread.join(10_000);
      }
    }
    return result.get();
  }

  private static final class InvocationCursor implements SkyKeyComputeState {
    int next;
    int completed;
    final LinkedHashSet<SkyKey> pending = new LinkedHashSet<>();
  }

  private record DiskController(
      UUID invocationId, InvocationDependencyLedger completionLedger, int maxPendingCompletions)
      implements InvocationControllerKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.FOR_TESTING;
    }

    @Override
    public boolean isCompletionOnlyDependency(SkyKey key) {
      return !(key instanceof CountingSemanticKey);
    }
  }

  /** One live invocation identity only: deliberately no production key codec or restart claim. */
  private static final class InvocationCodec extends TestCodec {
    private final DiskController controller;
    private final AtomicInteger semanticHashes;
    private final AtomicInteger semanticEncodes;

    InvocationCodec(DiskController controller) {
      this(controller, new AtomicInteger(), new AtomicInteger());
    }

    InvocationCodec(DiskController controller, AtomicInteger hashes, AtomicInteger encodes) {
      this.controller = controller;
      this.semanticHashes = hashes;
      this.semanticEncodes = encodes;
    }

    @Override
    public String formatId() {
      return "disk-graph-test-invocation-v1:" + controller.invocationId();
    }

    @Override
    public byte[] encodeKey(SkyKey key, int limit) throws IOException {
      if (key instanceof CountingSemanticKey semantic) {
        semanticEncodes.incrementAndGet();
        byte[] bytes = semantic.name.getBytes(UTF_8);
        return TestCodec.bounded(
            ByteBuffer.allocate(bytes.length + 1).put((byte) 5).put(bytes).array(), limit);
      }
      if (key.equals(controller)) {
        if (limit < 17) {
          throw new IOException("Invocation key exceeds limit");
        }
        UUID id = controller.invocationId();
        return ByteBuffer.allocate(17)
            .put((byte) 4)
            .putLong(id.getMostSignificantBits())
            .putLong(id.getLeastSignificantBits())
            .array();
      }
      return super.encodeKey(key, limit);
    }

    @Override
    public SkyKey decodeKey(byte[] bytes) throws IOException {
      if (bytes.length > 1 && bytes[0] == 5) {
        return new CountingSemanticKey(
            new String(bytes, 1, bytes.length - 1, UTF_8), semanticHashes);
      }
      if (bytes.length != 0 && bytes[0] == 4) {
        if (!Arrays.equals(bytes, encodeKey(controller, 17))) {
          throw new IOException("Foreign invocation identity");
        }
        return controller;
      }
      return super.decodeKey(bytes);
    }
  }

  /** Asynchronous durable test ledger with exact rows and no resident completed-key index. */
  private static final class InvocationLedger implements InvocationDependencyLedger, AutoCloseable {
    final UUID id = UUID.randomUUID();
    final AtomicInteger records = new AtomicInteger();
    private final Path path;
    private final AtomicBoolean claimed = new AtomicBoolean();
    private final ListeningExecutorService io =
        MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
    @Nullable private volatile SkyKey failRecord;

    InvocationLedger(Path path) {
      this.path = path;
    }

    @Override
    public void claim(UUID invocationId) {
      if (!id.equals(invocationId) || !claimed.compareAndSet(false, true)) {
        throw new IllegalStateException("Invocation ledger session cannot be reused");
      }
    }

    private byte[] encode(SkyKey key) throws IOException {
      return new TestCodec().encodeKey(key, 4096);
    }

    @Override
    public ListenableFuture<Boolean> contains(SkyKey key) {
      return io.submit(() -> containsBytes(encode(key)));
    }

    private boolean containsBytes(byte[] expected) throws IOException {
      try (DataInputStream input = new DataInputStream(Files.newInputStream(path))) {
        while (input.available() != 0) {
          int size = input.readInt();
          if (size <= 0 || size > 4096) {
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
      return io.submit(
          () -> {
            if (key.equals(failRecord)) {
              throw new IOException("Injected receipt write failure");
            }
            byte[] bytes = encode(key);
            if (!containsBytes(bytes)) {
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
      io.shutdownNow();
      assertThat(io.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static boolean hasCapacityCause(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof DiskBackedProcessableGraph.CapacityException) {
        return true;
      }
    }
    return false;
  }

  @Test
  public void freshSqlDescriptorsReuseOnePendingConsumerScopeAndKeepOtherConsumersIndependent()
      throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("repeated-descriptor");
    var prepared =
        disk.prepareExternalValue(key("repeated-descriptor"), new FakeReference("persisted"))
            .get(10, TimeUnit.SECONDS);
    assertThat(prepared.readScopeIdentity()).isNull();
    node.setValue(prepared, IntVersion.of(1), null);
    var retirement = new ParallelEvaluatorContext.ValueLeaseRetirement();
    var first = new ParallelEvaluatorContext.ValueLeaseOwner(retirement);
    var second = new ParallelEvaluatorContext.ValueLeaseOwner(retirement);
    values.restoreGate = SettableFuture.create();
    var initial = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    var scope = first.readScope(initial);
    var ready = scope.requestResident();
    try {
      for (int i = 0; i < 80; i++) {
        var fresh = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
        assertThat(fresh).isNotSameInstanceAs(initial);
        assertThat(fresh.readScopeIdentity()).isEqualTo(initial.readScopeIdentity());
        assertThat(initial.readScopeIdentity()).isEqualTo(fresh.readScopeIdentity());
        assertThat(first.get(fresh)).isNull();
        assertThat(first.readScope(fresh)).isSameInstanceAs(scope);
      }
      assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(1);
      values.restoreGate.set(new FakeReference("persisted"));
      ready.get(10, TimeUnit.SECONDS);
      first.put(initial, scope.acquireResident());
      for (int i = 0; i < 80; i++) {
        var fresh = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
        assertThat(first.get(fresh)).isSameInstanceAs(first.get(initial));
        assertThat(first.readScope(fresh)).isSameInstanceAs(scope);
      }
      assertThat(values.restores.get()).isEqualTo(1);
      assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(1);
      // Each independent consumer still acquires its own backend pin.
      values.restoreGate = null;
      var other = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
      var independent = second.readScope(other);
      independent.requestResident().get(10, TimeUnit.SECONDS);
      second.put(other, independent.acquireResident());
      assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(2);
      first.release(first.get(initial).value());
      disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
      assertThat(values.restoredReleases.get()).isEqualTo(1);
      assertThat(second.get(other).value()).isEqualTo(new StringValue("persisted"));
      assertThat(first.get(other)).isNull();
      var reopened = first.readScope(other);
      assertThat(reopened).isNotSameInstanceAs(scope);
      reopened.requestResident().get(10, TimeUnit.SECONDS);
      assertThat(values.restores.get()).isEqualTo(3);
    } finally {
      first.close();
      second.close();
      disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    }
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(0);
    assertThat(values.restoredReleases.get()).isEqualTo(3);
  }

  @Test
  public void nativeMissingDependencyRestartsReuseSqlScopeWithoutProducerReplay() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values, new GrowthLimits(64, 128, 128, 128, 128, 65536));
    var leaf = key("stored-leaf");
    var node = startNode("stored-leaf");
    node.setValue(
        disk.prepareExternalValue(leaf, new FakeReference("native payload"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    var tester = new GraphTester();
    tester
        .getOrCreate(leaf)
        .setBuilder(
            (unused, env) -> {
              throw new AssertionError("Stored producer must not rerun");
            });
    var dependencies = new ArrayList<SkyKey>();
    for (int i = 0; i < 40; i++) {
      var child = key("restart-" + i);
      dependencies.add(child);
      tester.set(child, new StringValue("ready"));
    }
    var calls = new AtomicInteger();
    var retained = new AtomicReference<SkyValue>();
    var parent = key("restarting-consumer");
    tester
        .getOrCreate(parent)
        .setBuilder(
            (unused, env) -> {
              calls.incrementAndGet();
              var payload = env.getValue(leaf);
              if (payload == null) {
                return null;
              }
              retained.compareAndSet(null, payload);
              assertThat(payload).isSameInstanceAs(retained.get());
              for (var dependency : dependencies) {
                if (env.getValue(dependency) == null) {
                  return null;
                }
              }
              return new StringValue("completed");
            });
    assertThat(evaluate(tester, parent, 1).get(parent)).isEqualTo(new StringValue("completed"));
    disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    assertThat(calls.get()).isGreaterThan(40);
    assertThat(values.restores.get()).isEqualTo(1);
    assertThat(values.restoredReleases.get()).isEqualTo(1);
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(0);
    assertThat(disk.snapshot().capacityRejections()).isEqualTo(0);
  }

  @Test
  public void sqlReadIdentityIsPureAndSeparatesAuthorityAndDeletedIncarnations() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("identity");
    node.setValue(
        disk.prepareExternalValue(key("identity"), new FakeReference("same"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    var old = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    var again = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    var before = disk.snapshot();
    assertThat(old.readScopeIdentity()).isEqualTo(again.readScopeIdentity());
    assertThat(old.readScopeIdentity().hashCode()).isEqualTo(again.readScopeIdentity().hashCode());
    assertThat(disk.snapshot()).isEqualTo(before);
    assertThat(values.restores.get()).isEqualTo(0);
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(0);
    node.markDirty(DirtyType.CHANGE);
    node.addReverseDepAndCheckIfDone(null);
    node.markRebuilding();
    node.setValue(
        disk.prepareExternalValue(key("identity"), new FakeReference("same"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(2),
        null);
    var nextGeneration = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    assertThat(nextGeneration.readScopeIdentity()).isNotEqualTo(old.readScopeIdentity());
    assertThrows(SkyValueReference.UnavailableException.class, old::openReadScope);
    old = nextGeneration;
    disk.close();
    disk =
        new DiskBackedProcessableGraph(
            path, new TestCodec(), LIMITS, new GrowthLimits(64, 16, 16, 16, 16, 4096), values);
    graph = disk;
    node = disk.getIfPresent(key("identity"));
    var reopened = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    // Same database, runtime and descriptor bytes; a different authority cannot borrow old scopes.
    assertThat(reopened.readScopeIdentity()).isNotEqualTo(old.readScopeIdentity());
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, old::openReadScope);
    disk.remove(key("identity"));
    var replacement = startNode("identity");
    replacement.setValue(
        disk.prepareExternalValue(key("identity"), new FakeReference("same"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(2),
        null);
    var fresh = (SkyValueReference) replacement.getValueMaybeWithMetadataNonBlocking();
    assertThat(fresh.readScopeIdentity()).isNotEqualTo(reopened.readScopeIdentity());
    assertThrows(SkyValueReference.UnavailableException.class, reopened::openReadScope);
  }

  @Test
  public void descriptorMutationCannotChangeAnIssuedCertificateOrAdmitMalformedSql()
      throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("immutable-certificate");
    node.setValue(
        disk.prepareExternalValue(key("immutable-certificate"), new FakeReference("persisted"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    var original = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    var certificate = original.readScopeIdentity();
    int hash = certificate.hashCode();
    values.mutateRestoreDescriptor = true;
    var scope = original.openReadScope();
    scope.requestResident().get(10, TimeUnit.SECONDS);
    var fresh = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    assertThat(certificate.hashCode()).isEqualTo(hash);
    assertThat(certificate).isEqualTo(fresh.readScopeIdentity());
    scope.closeAsync().get(10, TimeUnit.SECONDS);
    // A changed descriptor in SQL must fail its original checksum before a new certificate can
    // reach the evaluator index. Restore the fixture row only to permit ordinary resource cleanup.
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      long id;
      long generation;
      byte[] descriptor;
      try (Statement select = connection.createStatement();
          ResultSet rows =
              select.executeQuery(
                  "SELECT node_id,generation,descriptor FROM external_values WHERE state=1")) {
        assertThat(rows.next()).isTrue();
        id = rows.getLong(1);
        generation = rows.getLong(2);
        descriptor = rows.getBytes(3);
      }
      byte[] changed = descriptor.clone();
      changed[0] ^= 1;
      try (PreparedStatement update =
          connection.prepareStatement(
              "UPDATE external_values SET descriptor=? WHERE node_id=? AND generation=?")) {
        update.setLong(2, id);
        update.setLong(3, generation);
        try {
          update.setBytes(1, changed);
          update.executeUpdate();
          var failure =
              assertThrows(
                  DiskBackedProcessableGraph.GraphStorageException.class,
                  node::getValueMaybeWithMetadataNonBlocking);
          assertThat(failure).hasCauseThat().hasMessageThat().contains("checksum");
        } finally {
          update.setBytes(1, descriptor);
          update.executeUpdate();
        }
      }
    }
    assertThat(values.restores.get()).isEqualTo(1);
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(0);
  }

  @Test
  public void externalDescriptorReadPinPrecedesDeletionAndMetadataDoesNotRestore()
      throws Exception {
    FakeExternalValues values = new FakeExternalValues();
    openExternalGraph(values);
    SkyKey key = key("external-payload");
    NodeEntry node = startNode("external-payload");
    FakeReference original = new FakeReference("persisted");
    var prepared = disk.prepareExternalValue(key, original).get(10, TimeUnit.SECONDS);
    assertThat(original.published).isFalse();
    node.setValue(prepared, IntVersion.of(1), null);
    assertThat(original.published).isTrue();
    assertThat(values.publications.get()).isEqualTo(1);
    node.getVersion();
    node.getDirectDeps();
    node.getReverseDepsForDoneEntry();
    node.getErrorInfo();
    assertThat(disk.getDoneValues().containsKey(key)).isTrue();
    assertThat(values.restores.get()).isEqualTo(0);

    values.restoreGate = SettableFuture.create();
    SkyValueReference restored = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    assertThat(restored.acquireResident()).isNull();
    disk.remove(key);
    assertThat(values.releases.get()).isEqualTo(0);
    assertThat(disk.whenExternalOperationsComplete().isDone()).isFalse();
    values.restoreGate.set(new FakeReference("persisted"));
    disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    assertThat(values.releases.get()).isEqualTo(1);
    assertThat(values.owners).isEmpty();
    try (SkyValueReference.Lease lease = restored.acquireResident()) {
      ((AutoCloseable) restored).close();
      assertThat(lease.value()).isEqualTo(new StringValue("persisted"));
    }
    assertThrows(DiskBackedProcessableGraph.StaleEntryException.class, node::getVersion);
  }

  @Test
  public void discardedPreparationFencesNewOriginalScopesAndPreservesAnIssuedScope()
      throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    startNode("scoped-preparation");
    var original = new FakeReference("persisted");
    original.scoped = true;
    var prepared =
        disk.prepareExternalValue(key("scoped-preparation"), original).get(10, TimeUnit.SECONDS);
    assertThat(prepared.usesReadScopes()).isTrue();
    var reader = prepared.openReadScope();
    prepared.close();
    assertThrows(SkyValueReference.UnavailableException.class, prepared::openReadScope);
    try (var lease = reader.acquireResident()) {
      assertThat(lease.value()).isEqualTo(new StringValue("persisted"));
    }
    reader.closeAsync().get(10, TimeUnit.SECONDS);
    disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    assertThat(values.owners).isEmpty();
  }

  @Test
  public void scopedFailedDecodedCloseRemainsOwnedAfterAllCallerWrappersAreCollected()
      throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("failed-scoped-reader");
    node.setValue(
        disk.prepareExternalValue(key("failed-scoped-reader"), new FakeReference("persisted"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    values.failRestoredLease.set(true);
    var weak = failScopedReadAndForget(node);
    GcFinalization.awaitClear(weak.get(0));
    GcFinalization.awaitClear(weak.get(1));
    assertThat(weak.get(2).get()).isNotNull();
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(1);
    assertThat(values.restoredReleases.get()).isEqualTo(0);
    assertThrows(
        java.util.concurrent.ExecutionException.class,
        () -> disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS));
    values.failRestoredLease.set(false);
    disk.retryExternalCleanup().get(10, TimeUnit.SECONDS);
    GcFinalization.awaitClear(weak.get(2));
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(0);
    assertThat(values.restoredReleases.get()).isEqualTo(1);
  }

  private static List<WeakReference<?>> failScopedReadAndForget(NodeEntry node) throws Exception {
    var descriptor = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    var scope = descriptor.openReadScope();
    scope.requestResident().get(10, TimeUnit.SECONDS);
    var lease = scope.acquireResident();
    assertThrows(IllegalStateException.class, lease::close);
    var retiring = scope.closeAsync();
    assertThat(retiring.isDone()).isTrue();
    return List.of(
        new WeakReference<>(descriptor), new WeakReference<>(scope), new WeakReference<>(lease));
  }

  @Test
  public void successfulScopeCleanupRetryCannotEraseUnreportedAsynchronousFailure()
      throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("unreported-scoped-reader");
    node.setValue(
        disk.prepareExternalValue(key("unreported-scoped-reader"), new FakeReference("persisted"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    var descriptor = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    var scope = descriptor.openReadScope();
    scope.requestResident().get(10, TimeUnit.SECONDS);
    var release = SettableFuture.<Void>create();
    values.restoredRelease = release;
    var failedClose = scope.closeAsync();
    GcFinalization.awaitDone(() -> values.restoredReleases.get() == 1);
    release.setException(new IOException("unreported scoped cleanup"));
    GcFinalization.awaitDone(failedClose::isDone);
    values.restoredRelease = Futures.immediateVoidFuture();
    scope.closeAsync().get(10, TimeUnit.SECONDS);
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(0);
    assertThrows(
        java.util.concurrent.ExecutionException.class,
        () -> disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS));
    disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
  }

  @Test
  public void refusedScopeAcquisitionRetiresItsPartialOwnerWithoutGc() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("scope-capacity-reader");
    node.setValue(
        disk.prepareExternalValue(key("scope-capacity-reader"), new FakeReference("persisted"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    var descriptor = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    values.retainGate = SettableFuture.create();
    var pending = new ArrayList<ListenableFuture<DiskBackedProcessableGraph.PreparedValue>>();
    for (int i = 0; i < 32; i++) {
      String name = "blocked-prepare-" + i;
      startNode(name);
      pending.add(disk.prepareExternalValue(key(name), new FakeReference("blocked")));
    }
    var scope = descriptor.openReadScope();
    assertThrows(
        java.util.concurrent.ExecutionException.class,
        () -> scope.requestResident().get(10, TimeUnit.SECONDS));
    scope.closeAsync().get(10, TimeUnit.SECONDS);
    assertThat(disk.restorationOwnerCountForTesting()).isEqualTo(0);
    assertThat(values.restores.get()).isEqualTo(0);
    values.retainGate.set("blocked".getBytes(UTF_8));
    for (var prepared : pending) {
      prepared.get(10, TimeUnit.SECONDS).close();
    }
    disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
  }

  @Test
  public void fullUnpublishedCleanupQueueFailsFenceAndRetainsRequiredRetryOwnership()
      throws Exception {
    FakeExternalValues values = new FakeExternalValues();
    values.failRetainAfterCommit = true;
    values.failDiscard = true;
    openExternalGraph(values);
    for (int i = 0; i < 32; i++) {
      String name = "unpublished-" + i;
      startNode(name);
      var pending = disk.prepareExternalValue(key(name), new FakeReference(name));
      assertThrows(
          java.util.concurrent.ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
    }
    assertThat(values.owners).hasSize(32);
    startNode("capacity-refusal");
    var refused = disk.prepareExternalValue(key("capacity-refusal"), new FakeReference("later"));
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> refused.get(10, TimeUnit.SECONDS));
    assertThat(values.retains.get()).isEqualTo(32);
    assertThrows(
        java.util.concurrent.ExecutionException.class,
        () -> disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS));
    assertThrows(IOException.class, disk::close);
    values.failDiscard = false;
    disk.retryExternalCleanup().get(10, TimeUnit.SECONDS);
    assertThat(values.owners).isEmpty();
    assertThat(values.discards.get()).isEqualTo(64);
    disk.close();
  }

  @Test
  public void failedOpenRetainsExactConnectionThroughRepeatedCloseFailureWithoutCertifyingClean()
      throws Exception {
    Path failedPath = temporaryFolder.getRoot().toPath().resolve("failed-open.sqlite");
    try (var connection = new FailedOpenConnection(2, true, false)) {
      var owner =
          assertThrows(
              DiskBackedProcessableGraph.OpenFailure.class,
              () -> openWithConnection(failedPath, new TestCodec(), connection));
      assertThat(owner.getCause()).isSameInstanceAs(connection.initializationFailure);
      assertThat(owner.getSuppressed()).asList().containsExactly(connection.firstCloseFailure);
      assertThat(connection.closeAttempts).isEqualTo(1);
      assertThat(connection.opened.isClosed()).isFalse();

      IOException retry = assertThrows(IOException.class, owner::close);
      assertThat(retry).hasCauseThat().isSameInstanceAs(connection.laterCloseFailure);
      assertThat(owner.getCause()).isSameInstanceAs(connection.initializationFailure);
      assertThat(owner.getSuppressed()).asList().containsExactly(connection.firstCloseFailure);
      assertThat(connection.closeAttempts).isEqualTo(2);
      assertThat(connection.opened.isClosed()).isFalse();

      owner.close();
      assertThat(connection.closeAttempts).isEqualTo(3);
      assertThat(connection.opened.isClosed()).isTrue();
      owner.close();
      assertThat(connection.closeAttempts).isEqualTo(3);
      assertThat(connection.operationsAfterCleanup).isEqualTo(0);
      // Initialization committed its dirty ownership marker before the injected failure. A retry
      // must not certify this database or rerun initialization merely to make it reopenable.
      IOException reopen =
          assertThrows(
              IOException.class,
              () -> new DiskBackedProcessableGraph(failedPath, new TestCodec(), LIMITS));
      assertThat(reopen).hasCauseThat().hasMessageThat().contains("Unclean");
    }
  }

  @Test
  public void schemaOpenFailurePreservesOriginalIOExceptionUntilFailedConnectionRetires()
      throws Exception {
    disk.close();
    var wrongCodec =
        new TestCodec() {
          @Override
          public String formatId() {
            return "wrong-initialization-codec";
          }
        };
    try (var connection = new FailedOpenConnection(1, false, false)) {
      var owner =
          assertThrows(
              DiskBackedProcessableGraph.OpenFailure.class,
              () -> openWithConnection(path, wrongCodec, connection));
      assertThat(owner).hasCauseThat().isInstanceOf(IOException.class);
      assertThat(owner).hasCauseThat().hasMessageThat().contains("schema or codec identity");
      assertThat(owner.getSuppressed()).asList().containsExactly(connection.firstCloseFailure);
      assertThat(connection.opened.isClosed()).isFalse();
      owner.close();
      owner.close();
      assertThat(connection.closeAttempts).isEqualTo(2);
      assertThat(connection.operationsAfterCleanup).isEqualTo(0);
      assertThat(connection.opened.isClosed()).isTrue();
    }
    // Rejection occurred before changing the original clean snapshot. Cleanup may release that
    // transaction, but must not change its schema/identity or invalidate its existing clean state.
    reopen();
    assertThat(disk.snapshot().recordsRead()).isEqualTo(0);
  }

  @Test
  public void successfullyClosedOpenFailureKeepsOrdinaryIOExceptionWithoutRetryOwner()
      throws Exception {
    Path failedPath = temporaryFolder.getRoot().toPath().resolve("closed-open-failure.sqlite");
    try (var connection = new FailedOpenConnection(0, true, false)) {
      IOException failure =
          assertThrows(
              IOException.class, () -> openWithConnection(failedPath, new TestCodec(), connection));
      assertThat(failure).isNotInstanceOf(DiskBackedProcessableGraph.OpenFailure.class);
      assertThat(failure.getCause()).isSameInstanceAs(connection.initializationFailure);
      assertThat(failure.getSuppressed()).isEmpty();
      assertThat(connection.closeAttempts).isEqualTo(1);
      assertThat(connection.opened.isClosed()).isTrue();
    }
  }

  @Test
  public void ambiguousCloseFailureRetainsOwnerUntilExactConnectionCloseReturnsSuccessfully()
      throws Exception {
    Path failedPath = temporaryFolder.getRoot().toPath().resolve("ambiguous-open-close.sqlite");
    try (var connection = new FailedOpenConnection(1, true, true)) {
      var owner =
          assertThrows(
              DiskBackedProcessableGraph.OpenFailure.class,
              () -> openWithConnection(failedPath, new TestCodec(), connection));
      // A driver can throw after releasing its physical resource. Do not infer successful cleanup
      // from that ambiguity or issue an isClosed probe: the same owner must retry close explicitly.
      assertThat(connection.opened.isClosed()).isTrue();
      assertThat(connection.closeAttempts).isEqualTo(1);
      owner.close();
      owner.close();
      assertThat(connection.closeAttempts).isEqualTo(2);
      assertThat(connection.operationsAfterCleanup).isEqualTo(0);
      assertThat(owner.getCause()).isSameInstanceAs(connection.initializationFailure);
    }
  }

  private static DiskBackedProcessableGraph openWithConnection(
      Path path, TestCodec codec, FailedOpenConnection connection) throws IOException {
    return new DiskBackedProcessableGraph(
        path, codec, LIMITS, new GrowthLimits(64, 16, 16, 16, 16, 4096), null, connection::open);
  }

  /** Real SQLite initialization, with faults confined to one connection's ownership boundary. */
  private static final class FailedOpenConnection implements AutoCloseable {
    final SQLException initializationFailure = new SQLException("injected after dirty open commit");
    final SQLException firstCloseFailure = new SQLException("injected initial close failure");
    final SQLException laterCloseFailure = new SQLException("injected retry close failure");
    final int failedCloses;
    final boolean failAfterCommit;
    final boolean closeBeforeThrowing;
    Connection opened;
    int closeAttempts;
    int operationsAfterCleanup;

    FailedOpenConnection(int failedCloses, boolean failAfterCommit, boolean closeBeforeThrowing) {
      this.failedCloses = failedCloses;
      this.failAfterCommit = failAfterCommit;
      this.closeBeforeThrowing = closeBeforeThrowing;
    }

    Connection open(Path path) throws SQLException {
      opened = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, arguments) -> {
                if (method.getName().equals("close")) {
                  closeAttempts++;
                  if (closeAttempts <= failedCloses) {
                    if (closeBeforeThrowing) {
                      opened.close();
                    }
                    throw closeAttempts == 1 ? firstCloseFailure : laterCloseFailure;
                  }
                  opened.close();
                  return null;
                }
                if (closeAttempts != 0) {
                  operationsAfterCleanup++;
                  throw new AssertionError(
                      "Failed-open cleanup must only close: " + method.getName());
                }
                if (failAfterCommit
                    && method.getName().equals("setAutoCommit")
                    && Boolean.TRUE.equals(arguments[0])) {
                  throw initializationFailure;
                }
                try {
                  return method.invoke(opened, arguments);
                } catch (InvocationTargetException failure) {
                  throw failure.getCause();
                }
              });
    }

    @Override
    public void close() throws SQLException {
      if (opened != null) {
        opened.close();
      }
    }
  }

  @Test
  public void terminalDiscardClosesOrdinaryGraphWithoutCertifyingReopen() throws Exception {
    publishCollectible();
    disk.discardAndClose();
    assertThat(disk.isResourceClosedForTesting()).isTrue();
    assertThat(disk.retainedBytesForTesting()).isEqualTo(0);
    disk.discardAndClose();
    disk.close();
    IOException failure =
        assertThrows(
            IOException.class, () -> new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("Unclean");
  }

  @Test
  public void cleanClosePreservesExternalOwnerAndCannotBeUpgradedAfterReopen() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("clean-owner");
    node.setValue(
        disk.prepareExternalValue(key("clean-owner"), new FakeReference("retained"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    var oldGraph = disk;
    oldGraph.close();
    assertThat(values.owners).hasSize(1);
    assertThat(values.releases.get()).isEqualTo(0);
    disk =
        new DiskBackedProcessableGraph(
            path, new TestCodec(), LIMITS, new GrowthLimits(64, 16, 16, 16, 16, 4096), values);
    graph = disk;
    assertThrows(IOException.class, oldGraph::discardAndClose);
    assertThat(values.owners).hasSize(1);
    assertThat(values.releases.get()).isEqualTo(0);
    assertThat(disk.getIfPresent(key("clean-owner")).isDone()).isTrue();
    disk.discardAndClose();
    assertThat(values.owners).isEmpty();
    assertThat(values.releases.get()).isEqualTo(1);
  }

  @Test
  public void terminalDiscardWaitsForIssuedDecodedLeaseAndRetiresInstalledOwner() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("discard-reader");
    node.setValue(
        disk.prepareExternalValue(key("discard-reader"), new FakeReference("still-readable"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    var descriptor = (SkyValueReference) node.getValueMaybeWithMetadataNonBlocking();
    var scope = descriptor.openReadScope();
    scope.requestResident().get(10, TimeUnit.SECONDS);
    var lease = scope.acquireResident();
    assertThrows(IOException.class, disk::discardAndClose);
    assertThat(disk.isResourceClosedForTesting()).isFalse();
    assertThat(disk.retainedBytesForTesting()).isGreaterThan(0);
    assertThat(values.owners).isEmpty();
    assertThat(values.releases.get()).isEqualTo(1);
    assertThat(values.restoredReleases.get()).isEqualTo(0);
    assertThat(lease.value()).isEqualTo(new StringValue("still-readable"));
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, node::getVersion);
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, descriptor::openReadScope);
    assertThat(disk.whenExternalOperationsComplete().isDone()).isFalse();
    lease.close();
    scope.closeAsync().get(10, TimeUnit.SECONDS);
    disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    disk.discardAndClose();
    assertThat(values.restoredReleases.get()).isEqualTo(1);
    assertThat(disk.isResourceClosedForTesting()).isTrue();
    assertThat(disk.retainedBytesForTesting()).isEqualTo(0);
  }

  @Test
  public void terminalDiscardOwnsLatePreparationUntilItsUnpublishedOwnerRetires() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("discard-pending-publication");
    var original = new FakeReference("private");
    values.retainGate = SettableFuture.create();
    var pending = disk.prepareExternalValue(key("discard-pending-publication"), original);
    assertThat(pending.isDone()).isFalse();
    assertThat(values.owners).hasSize(1);
    assertThrows(IOException.class, disk::discardAndClose);
    assertThat(disk.isResourceClosedForTesting()).isFalse();
    assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, node::getVersion);
    values.retainGate.set("private".getBytes(UTF_8));
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
    disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS);
    assertThat(values.owners).isEmpty();
    assertThat(values.discards.get()).isEqualTo(1);
    assertThat(original.published).isFalse();
    assertThat(values.publications.get()).isEqualTo(0);
    disk.discardAndClose();
    assertThat(disk.isResourceClosedForTesting()).isTrue();
  }

  @Test
  public void terminalDiscardFenceSpansChainedAsynchronousOwnerReleases() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var gates = new ArrayList<SettableFuture<Void>>();
    for (int i = 0; i < 3; i++) {
      String name = "chained-release-" + i;
      startNode(name)
          .setValue(
              disk.prepareExternalValue(key(name), new FakeReference(name))
                  .get(10, TimeUnit.SECONDS),
              IntVersion.of(1),
              null);
      var gate = SettableFuture.<Void>create();
      gates.add(gate);
      values.releaseGates.add(gate);
    }
    var previousIdle = disk.whenExternalOperationsComplete();
    assertThat(previousIdle.isDone()).isTrue();
    assertThrows(IOException.class, disk::discardAndClose);
    var fence = disk.whenExternalOperationsComplete();
    var cancelledView = disk.whenExternalOperationsComplete();
    cancelledView.cancel(false);
    assertThat(fence.isDone()).isFalse();
    assertThat(values.releases.get()).isEqualTo(1);
    assertThat(values.owners).hasSize(3);
    for (int i = 0; i < gates.size(); i++) {
      assertThat(gates.get(i).isCancelled()).isFalse();
      gates.get(i).set(null);
      assertThat(values.owners).hasSize(2 - i);
      if (i < 2) {
        assertThat(values.releases.get()).isEqualTo(i + 2);
        assertThat(fence.isDone()).isFalse();
        assertThat(disk.isResourceClosedForTesting()).isFalse();
      }
    }
    // The fence captured before the first release must settle after the final owner retires.
    assertThat(fence.isDone()).isTrue();
    fence.get(10, TimeUnit.SECONDS);
    assertThat(values.releases.get()).isEqualTo(3);
    disk.discardAndClose();
    assertThat(disk.isResourceClosedForTesting()).isTrue();
    assertThat(disk.retainedBytesForTesting()).isEqualTo(0);
  }

  @Test
  public void chainedReleaseFailureSettlesOriginalFenceAndRetryStartsNewEpoch() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    for (int i = 0; i < 2; i++) {
      String name = "chained-failure-" + i;
      startNode(name)
          .setValue(
              disk.prepareExternalValue(key(name), new FakeReference(name))
                  .get(10, TimeUnit.SECONDS),
              IntVersion.of(1),
              null);
    }
    var first = SettableFuture.<Void>create();
    var second = SettableFuture.<Void>create();
    values.releaseGates.add(first);
    values.releaseGates.add(second);
    assertThrows(IOException.class, disk::discardAndClose);
    var fence = disk.whenExternalOperationsComplete();
    first.set(null);
    assertThat(values.releases.get()).isEqualTo(2);
    assertThat(fence.isDone()).isFalse();
    second.setException(new IOException("injected chained owner failure"));
    assertThat(fence.isDone()).isTrue();
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> fence.get(10, TimeUnit.SECONDS));
    assertThat(values.owners).hasSize(1);
    assertThat(disk.isResourceClosedForTesting()).isFalse();
    var retryGate = SettableFuture.<Void>create();
    values.releaseGates.add(retryGate);
    var retry = disk.retryExternalCleanup();
    assertThat(retry.isDone()).isFalse();
    assertThat(values.releases.get()).isEqualTo(3);
    retryGate.set(null);
    assertThat(retry.isDone()).isTrue();
    retry.get(10, TimeUnit.SECONDS);
    assertThrows(
        java.util.concurrent.ExecutionException.class, () -> fence.get(10, TimeUnit.SECONDS));
    assertThat(values.owners).isEmpty();
    disk.discardAndClose();
    assertThat(disk.retainedBytesForTesting()).isEqualTo(0);
  }

  @Test
  public void independentReleaseWaveGetsFreshPendingFence() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    for (int i = 0; i < 2; i++) {
      String name = "independent-release-" + i;
      startNode(name)
          .setValue(
              disk.prepareExternalValue(key(name), new FakeReference(name))
                  .get(10, TimeUnit.SECONDS),
              IntVersion.of(1),
              null);
    }
    var first = SettableFuture.<Void>create();
    values.releaseGates.add(first);
    disk.remove(key("independent-release-0"));
    var completedFence = disk.whenExternalOperationsComplete();
    assertThat(completedFence.isDone()).isFalse();
    first.set(null);
    completedFence.get(10, TimeUnit.SECONDS);
    var second = SettableFuture.<Void>create();
    values.releaseGates.add(second);
    disk.remove(key("independent-release-1"));
    var newFence = disk.whenExternalOperationsComplete();
    assertThat(newFence.isDone()).isFalse();
    assertThat(completedFence.isDone()).isTrue();
    second.set(null);
    newFence.get(10, TimeUnit.SECONDS);
    assertThat(values.owners).isEmpty();
    assertThat(values.releases.get()).isEqualTo(2);
    disk.discardAndClose();
    assertThat(disk.retainedBytesForTesting()).isEqualTo(0);
  }

  @Test
  public void terminalDiscardFailureKeepsInstalledOwnerAndSameGraphForRetry() throws Exception {
    var values = new FakeExternalValues();
    openExternalGraph(values);
    var node = startNode("discard-release-failure");
    node.setValue(
        disk.prepareExternalValue(key("discard-release-failure"), new FakeReference("retained"))
            .get(10, TimeUnit.SECONDS),
        IntVersion.of(1),
        null);
    values.failRelease = true;
    assertThrows(IOException.class, disk::discardAndClose);
    assertThat(values.owners).hasSize(1);
    assertThat(values.releases.get()).isEqualTo(1);
    assertThat(disk.isResourceClosedForTesting()).isFalse();
    assertThat(disk.retainedBytesForTesting()).isGreaterThan(0);
    assertThrows(
        java.util.concurrent.ExecutionException.class,
        () -> disk.whenExternalOperationsComplete().get(10, TimeUnit.SECONDS));
    values.failRelease = false;
    disk.retryExternalCleanup().get(10, TimeUnit.SECONDS);
    assertThat(values.owners).isEmpty();
    assertThat(values.releases.get()).isEqualTo(2);
    // close() cannot switch a pending terminal discard back to clean/reopen semantics.
    disk.close();
    assertThat(disk.isResourceClosedForTesting()).isTrue();
    IOException failure =
        assertThrows(
            IOException.class,
            () ->
                new DiskBackedProcessableGraph(
                    path,
                    new TestCodec(),
                    LIMITS,
                    new GrowthLimits(64, 16, 16, 16, 16, 4096),
                    values));
    assertThat(failure).hasCauseThat().hasMessageThat().contains("Unclean");
  }

  @Test
  public void terminalDiscardConnectionCloseRetryDoesNotRepeatMetadataOrRefundEarly()
      throws Exception {
    publishCollectible();
    var metadataAttempts = new AtomicInteger();
    var connectionAttempts = new AtomicInteger();
    disk.setCloseHookForTesting(
        point -> {
          switch (point) {
            case BEFORE_ADJACENCY_CLEANUP -> metadataAttempts.incrementAndGet();
            case BEFORE_CLEAN_MARKER -> throw new AssertionError("Discard must not certify reuse");
            case BEFORE_CONNECTION_CLOSE -> {
              if (connectionAttempts.incrementAndGet() == 1) {
                throw new IllegalStateException("injected connection close failure");
              }
            }
          }
        });
    assertThrows(IOException.class, disk::discardAndClose);
    assertThat(disk.isResourceClosedForTesting()).isFalse();
    assertThat(disk.retainedBytesForTesting()).isGreaterThan(0);
    assertThat(metadataAttempts.get()).isEqualTo(1);
    disk.discardAndClose();
    assertThat(connectionAttempts.get()).isEqualTo(2);
    assertThat(metadataAttempts.get()).isEqualTo(1);
    assertThat(disk.isResourceClosedForTesting()).isTrue();
    assertThat(disk.retainedBytesForTesting()).isEqualTo(0);
  }

  private void openExternalGraph(FakeExternalValues values) throws IOException {
    openExternalGraph(values, new GrowthLimits(64, 16, 16, 16, 16, 4096));
  }

  private void openExternalGraph(FakeExternalValues values, GrowthLimits growth)
      throws IOException {
    disk.close();
    path = temporaryFolder.getRoot().toPath().resolve("external-graph.sqlite");
    disk = new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS, growth, values);
    graph = disk;
  }

  private static final class FakeReference implements SkyValueReference, AutoCloseable {
    final StringValue value;
    boolean published;
    boolean closed;
    boolean scoped;
    final AtomicBoolean failLease;

    FakeReference(String value) {
      this(value, new AtomicBoolean());
    }

    FakeReference(String value, AtomicBoolean failLease) {
      this.value = new StringValue(value);
      this.failLease = failLease;
    }

    @Override
    public boolean usesReadScopes() {
      return scoped;
    }

    @Override
    public ReadScope openReadScope() {
      if (!scoped) {
        return null;
      }
      return new ReadScope() {
        @Override
        public Lease acquireResident() {
          return FakeReference.this.acquireResident();
        }

        @Override
        public ListenableFuture<Void> requestResident() {
          return FakeReference.this.requestResident();
        }

        @Override
        public ListenableFuture<Void> closeAsync() {
          return Futures.immediateVoidFuture();
        }
      };
    }

    @Override
    public Lease acquireResident() {
      if (closed) {
        throw new UnavailableException("closed test reference", null);
      }
      StringValue pinned = value;
      return new Lease() {
        @Override
        public SkyValue value() {
          return pinned;
        }

        @Override
        public void close() {
          if (failLease.get()) {
            throw new IllegalStateException("injected scoped decoded lease cleanup");
          }
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return Futures.immediateVoidFuture();
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      published = true;
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  private static final class FakeExternalValues
      implements DiskBackedProcessableGraph.ExternalValues {
    final UUID epoch = UUID.randomUUID();
    UUID graphDatabase;
    final Map<DiskBackedProcessableGraph.ExternalValueOwner, StringValue> owners =
        new java.util.concurrent.ConcurrentHashMap<>();
    final AtomicInteger retains = new AtomicInteger();
    final AtomicInteger restores = new AtomicInteger();
    final AtomicInteger releases = new AtomicInteger();
    final AtomicInteger discards = new AtomicInteger();
    final AtomicInteger publications = new AtomicInteger();
    final AtomicInteger restoredReleases = new AtomicInteger();
    final AtomicBoolean failRestoredLease = new AtomicBoolean();
    volatile ListenableFuture<Void> restoredRelease = Futures.immediateVoidFuture();
    final ConcurrentLinkedQueue<ListenableFuture<Void>> releaseGates =
        new ConcurrentLinkedQueue<>();
    boolean failRetainAfterCommit;
    boolean failDiscard;
    boolean failRelease;
    boolean mutateRestoreDescriptor;
    SettableFuture<SkyValueReference> restoreGate;
    SettableFuture<byte[]> retainGate;

    @Override
    public UUID runtimeEpoch() {
      return epoch;
    }

    @Override
    public void bindGraphDatabase(UUID id) {
      if (graphDatabase != null && !graphDatabase.equals(id)) {
        throw new IllegalArgumentException("Test bridge already belongs to another graph database");
      }
      graphDatabase = id;
    }

    @Override
    public String formatId() {
      return "test-external-values-v1";
    }

    @Override
    public boolean supports(SkyKey key, SkyValueReference reference) {
      return reference instanceof FakeReference;
    }

    @Override
    public ListenableFuture<byte[]> retain(
        SkyKey key,
        DiskBackedProcessableGraph.ExternalValueOwner owner,
        SkyValueReference reference) {
      retains.incrementAndGet();
      StringValue value = ((FakeReference) reference).value;
      owners.put(owner, value);
      if (retainGate != null) {
        return retainGate;
      }
      return failRetainAfterCommit
          ? Futures.immediateFailedFuture(new IOException("injected failure after retain commit"))
          : Futures.immediateFuture(value.getValue().getBytes(UTF_8));
    }

    @Override
    public ListenableFuture<SkyValueReference> restore(
        SkyKey key, DiskBackedProcessableGraph.ExternalValueOwner owner, byte[] descriptor) {
      restores.incrementAndGet();
      assertThat(owners.get(owner).getValue()).isEqualTo(new String(descriptor, UTF_8));
      String payload = new String(descriptor, UTF_8);
      if (mutateRestoreDescriptor) {
        descriptor[0] ^= 1;
      }
      return restoreGate != null
          ? restoreGate
          : Futures.immediateFuture(new FakeReference(payload, failRestoredLease));
    }

    @Override
    public ListenableFuture<Void> releaseRestored(SkyValueReference reference) {
      restoredReleases.incrementAndGet();
      return Futures.transform(
          restoredRelease,
          unused -> {
            ((FakeReference) reference).close();
            return null;
          },
          MoreExecutors.directExecutor());
    }

    @Override
    public ListenableFuture<Void> release(
        DiskBackedProcessableGraph.ExternalValueOwner owner, byte[] descriptor) {
      releases.incrementAndGet();
      if (failRelease) {
        return Futures.immediateFailedFuture(
            new IOException("injected graph owner release failure"));
      }
      var gate = releaseGates.poll();
      return Futures.transform(
          gate == null ? Futures.immediateVoidFuture() : gate,
          unused -> {
            owners.remove(owner);
            return null;
          },
          MoreExecutors.directExecutor());
    }

    @Override
    public ListenableFuture<Void> discard(
        SkyKey key,
        DiskBackedProcessableGraph.ExternalValueOwner owner,
        SkyValueReference reference) {
      discards.incrementAndGet();
      if (failDiscard) {
        return Futures.immediateFailedFuture(new IOException("injected discard failure"));
      }
      owners.remove(owner);
      return Futures.immediateVoidFuture();
    }

    @Override
    public void published(
        SkyKey key,
        DiskBackedProcessableGraph.ExternalValueOwner owner,
        SkyValueReference reference) {
      publications.incrementAndGet();
    }
  }

  private NodeEntry startNode(String name) throws Exception {
    SkyKey key = key(name);
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    assertThat(entry.addReverseDepAndCheckIfDone(null)).isEqualTo(DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    return entry;
  }

  private void reopenWithGrowthLimits(GrowthLimits growthLimits) throws IOException {
    disk.close();
    disk = new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS, growthLimits);
    graph = disk;
  }

  @Test
  public void restoredReverseDepsPreserveNativeRepresentationForDoneAppend(
      @TestParameter({"0", "1", "2", "3", "4", "5"}) int existingParents) throws Exception {
    SkyKey child = key("restored-reverse-child");
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(child)).get(child);
    assertThat(entry.addReverseDepAndCheckIfDone(null)).isEqualTo(DependencyState.NEEDS_SCHEDULING);
    List<SkyKey> parents = new ArrayList<>();
    for (int i = 0; i < existingParents; i++) {
      SkyKey parent = key("restored-parent-" + i);
      parents.add(parent);
      assertThat(entry.addReverseDepAndCheckIfDone(parent))
          .isEqualTo(DependencyState.ALREADY_EVALUATING);
    }
    entry.markRebuilding();
    assertThat(entry.setValue(new StringValue("child"), IntVersion.of(1), null))
        .containsExactlyElementsIn(parents);
    reopen();
    NodeEntry restored = graph.get(null, Reason.OTHER, child);
    SkyKey lateParent = key("late-parent");
    assertThat(restored.addReverseDepAndCheckIfDone(lateParent)).isEqualTo(DependencyState.DONE);
    parents.add(lateParent);
    assertThat(restored.getReverseDepsForDoneEntry()).containsExactlyElementsIn(parents);
    assertThat(restored.getVersion()).isEqualTo(IntVersion.of(1));
    assertThat(restored.getValue()).isEqualTo(new StringValue("child"));
    assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
  }

  private static void complete(NodeEntry entry, SkyValue value, long version) throws Exception {
    assertThat(entry.addReverseDepAndCheckIfDone(null)).isEqualTo(DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    entry.setValue(value, IntVersion.of(version), null);
  }

  private void reopen() throws IOException {
    disk.close();
    disk = new DiskBackedProcessableGraph(path, new TestCodec(), LIMITS);
    graph = disk;
  }

  /** No native object fallback, external graph lookup, or original-value retention. */
  private static class TestCodec implements DiskBackedProcessableGraph.Codec {
    @Override
    public String formatId() {
      return "skywalker-graph-tester-string-metadata-v3";
    }

    @Override
    public byte[] encodeKey(SkyKey key, int limit) throws IOException {
      if (key == ErrorTransienceValue.KEY) {
        return new byte[] {1};
      }
      byte tag;
      String argument;
      if (key instanceof GraphTester.Key typed) {
        tag = 0;
        argument = typed.argument();
      } else if (key instanceof GraphTester.NonHermeticKey typed) {
        tag = 2;
        argument = typed.argument();
      } else if (key instanceof GraphTester.SkipBatchPrefetchKey typed) {
        tag = 3;
        argument = typed.argument();
      } else {
        throw new IOException("Unsupported test key: " + key.getClass());
      }
      byte[] text = argument.getBytes(UTF_8);
      return bounded(ByteBuffer.allocate(1 + text.length).put(tag).put(text).array(), limit);
    }

    @Override
    public SkyKey decodeKey(byte[] bytes) throws IOException {
      if (bytes.length == 1 && bytes[0] == 1) {
        return ErrorTransienceValue.KEY;
      }
      if (bytes.length == 0 || (bytes[0] != 0 && bytes[0] != 2 && bytes[0] != 3)) {
        throw new IOException("Invalid test key tag");
      }
      String argument = new String(bytes, 1, bytes.length - 1, UTF_8);
      return switch (bytes[0]) {
        case 0 -> key(argument);
        case 2 -> GraphTester.nonHermeticKey(argument);
        case 3 -> GraphTester.skipBatchPrefetchKey(argument);
        default -> throw new AssertionError();
      };
    }

    @Override
    public byte[] encodeValue(SkyValue value, int limit) throws IOException {
      boolean wrapped = value instanceof ValueWithMetadata;
      if (wrapped
          && (ValueWithMetadata.getMaybeErrorInfo(value) != null
              || !ValueWithMetadata.getEvents(value).isEmpty())) {
        throw new IOException("Nonempty errors/events are outside the test codec");
      }
      SkyValue plain = ValueWithMetadata.justValue(value);
      if (plain == ErrorTransienceValue.INSTANCE) {
        return new byte[] {(byte) (wrapped ? 1 : 0), 1};
      }
      if (plain == null || plain.getClass() != StringValue.class) {
        throw new IOException("Unsupported test value/metadata: " + value);
      }
      byte[] text = ((StringValue) plain).getValue().getBytes(UTF_8);
      return bounded(
          ByteBuffer.allocate(2 + text.length)
              .put((byte) (wrapped ? 1 : 0))
              .put((byte) 0)
              .put(text)
              .array(),
          limit);
    }

    @Override
    public SkyValue decodeValue(byte[] bytes) throws IOException {
      if (bytes.length < 2 || (bytes[0] != 0 && bytes[0] != 1)) {
        throw new IOException("Invalid value wrapper tag");
      }
      SkyValue value;
      if (bytes[1] == 0) {
        value = new StringValue(new String(bytes, 2, bytes.length - 2, UTF_8));
      } else if (bytes[1] == 1 && bytes.length == 2) {
        value = ErrorTransienceValue.INSTANCE;
      } else {
        throw new IOException("Invalid value tag");
      }
      return bytes[0] == 0 ? value : ValueWithMetadata.wrapWithMetadata(value);
    }

    @Override
    public byte[] encodeVersion(Version version, int limit) throws IOException {
      if (version == Version.minimal()) {
        return new byte[] {0};
      }
      if (version == Version.constant()) {
        return new byte[] {2};
      }
      if (!(version instanceof IntVersion typed)) {
        throw new IOException("Unsupported version: " + version);
      }
      return bounded(
          ByteBuffer.allocate(1 + Long.BYTES).put((byte) 1).putLong(typed.getVal()).array(), limit);
    }

    @Override
    public Version decodeVersion(byte[] bytes) throws IOException {
      if (bytes.length == 1 && bytes[0] == 0) {
        return Version.minimal();
      }
      if (bytes.length == 1 && bytes[0] == 2) {
        return Version.constant();
      }
      if (bytes.length != 1 + Long.BYTES || bytes[0] != 1) {
        throw new IOException("Invalid version field");
      }
      return IntVersion.of(ByteBuffer.wrap(bytes, 1, Long.BYTES).getLong());
    }

    private static byte[] bounded(byte[] bytes, int limit) throws IOException {
      if (bytes.length > limit) {
        throw new IOException("Test codec value exceeds limit");
      }
      return bytes;
    }
  }
}
