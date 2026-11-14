// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.testing.GcFinalization;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.GrowthLimits;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.Limits;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.Snapshot;
import com.google.devtools.build.skyframe.NodeEntry.DependencyState;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

/** Native graph semantics and structural scaling oracles for normalized disk adjacency. */
@RunWith(TestParameterInjector.class)
public final class DiskGraphAdjacencyTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private static final Limits LIMITS = new Limits(8L << 20, 512, 256);
  private static final GrowthLimits GROWTH = new GrowthLimits(4, 4096, 2048, 4096, 8192, 1 << 20);

  @Test
  public void doneReverseMutationsHaveLinearCodecWorkAndNeverTouchValue(
      @TestParameter({"64", "256", "1024", "4096"}) int fanout) throws Exception {
    CountingCodec codec = new CountingCodec();
    try (var graph = open(codec)) {
      NodeEntry child = finished(graph, key("child"), List.of());
      Snapshot beforeAdd = graph.snapshot();
      assertThat(beforeAdd.payloadBytesWritten()).isGreaterThan(0);
      codec.reset();
      for (int i = 0; i < fanout; i++) {
        assertThat(child.addReverseDepAndCheckIfDone(key("parent-" + i)))
            .isEqualTo(DependencyState.DONE);
      }
      assertThat(codec.valueEncodes.get()).isEqualTo(0);
      assertThat(codec.valueDecodes.get()).isEqualTo(0);
      // A fixed per-operation ceiling, not a timing or Java heap estimate. Encoding all previous
      // parents for every insertion violates this at every registered fanout.
      assertThat(codec.keyEncodes.get()).isAtMost(12 * fanout);
      assertThat(codec.keyDecodes.get()).isAtMost(12 * fanout);
      assertPointMutationsNeverTransferPayload(beforeAdd, graph.snapshot(), fanout);

      Snapshot beforeRemove = graph.snapshot();
      codec.reset();
      for (int i = 0; i < fanout; i++) {
        child.removeReverseDep(key("parent-" + i));
      }
      assertThat(codec.valueEncodes.get()).isEqualTo(0);
      assertThat(codec.valueDecodes.get()).isEqualTo(0);
      assertThat(codec.keyEncodes.get()).isAtMost(12 * fanout);
      assertThat(codec.keyDecodes.get()).isAtMost(12 * fanout);
      assertPointMutationsNeverTransferPayload(beforeRemove, graph.snapshot(), fanout);
      assertThat(child.getReverseDepsForDoneEntry()).isEmpty();
      assertThat(child.getValue()).isEqualTo(new Payload("value"));
      assertThat(graph.snapshot().payloadBytesRead())
          .isGreaterThan(beforeRemove.payloadBytesRead());
      assertThat(graph.snapshot().activeDelegates()).isEqualTo(0);
    }
  }

  private static void assertPointMutationsNeverTransferPayload(
      Snapshot before, Snapshot after, int operations) {
    // Codec counters alone miss a JDBC SELECT that unnecessarily fetches an opaque payload BLOB.
    assertThat(after.payloadBytesRead() - before.payloadBytesRead()).isEqualTo(0);
    assertThat(after.payloadBytesWritten() - before.payloadBytesWritten()).isEqualTo(0);
    assertThat(after.adjacencyRowsRead() - before.adjacencyRowsRead()).isAtMost(16L * operations);
    assertThat(after.adjacencyRowsWritten() - before.adjacencyRowsWritten()).isAtLeast(operations);
    assertThat(after.adjacencyRowsWritten() - before.adjacencyRowsWritten())
        .isAtMost(16L * operations);
  }

  @Test
  public void maximumKeyFitsOnePageEvenWhenItsRowExceedsValueRecordLimit() throws Exception {
    CountingCodec codec = new CountingCodec();
    try (var graph = open(codec)) {
      NodeEntry child = finished(graph, key("maximum-key-child"), List.of());
      Key maximum = new Key("x".repeat(249), "own");
      assertThat(codec.encodeKey(maximum, LIMITS.maxKeyBytes())).hasLength(256);
      child.addReverseDepAndCheckIfDone(maximum);
      assertThat(child.getReverseDepsForDoneEntry()).containsExactly(maximum);
      assertThat(graph.snapshot().peakAdjacencyPageBytes()).isGreaterThan(LIMITS.maxRecordBytes());
      assertPageBounds(graph.snapshot());
    }
  }

  @Test
  public void directAdjacencyLargerThanRecordPublishesAndHasLazyStableView() throws Exception {
    CountingCodec codec = new CountingCodec();
    try (var graph = open(codec)) {
      List<List<SkyKey>> groups = new ArrayList<>();
      List<SkyKey> expected = new ArrayList<>();
      for (int i = 0; i < 128; i++) {
        List<SkyKey> group = List.of(key("left-" + i), key("right-" + i));
        groups.add(group);
        expected.addAll(group);
      }
      // Every edge fits 256 bytes, while their aggregate is deliberately much larger than the
      // 512-byte record ceiling. There must be no giant combined node/edge blob.
      Key root = key("root");
      NodeEntry entry = finished(graph, root, groups);
      Snapshot beforeView = graph.snapshot();
      codec.reset();
      Iterable<SkyKey> snapshot = entry.getDirectDeps();
      assertThat(codec.keyDecodes.get()).isEqualTo(0);
      assertThat(codec.valueDecodes.get()).isEqualTo(0);
      assertThat(graph.snapshot().payloadBytesRead()).isEqualTo(beforeView.payloadBytesRead());
      graph.remove(root);
      assertThat(snapshot).containsExactlyElementsIn(expected).inOrder();
      assertThat(snapshot).containsExactlyElementsIn(expected).inOrder();
      assertThat(codec.valueDecodes.get()).isEqualTo(0);
      assertPageBounds(graph.snapshot());
    }
  }

  @Test(timeout = 60000)
  public void iteratorKeepsDeletedHistoryAliveAndReleasesItsViewAfterCollection() throws Exception {
    CountingCodec codec = new CountingCodec();
    try (var graph = open(codec)) {
      WeakReference<?> iterator = consumeIteratorAfterDeletion(graph);
      GcFinalization.awaitClear(iterator);
      GcFinalization.awaitDone(() -> graph.snapshot().liveAdjacencyViews() == 0);
      assertThat(graph.snapshot().liveAdjacencyViews()).isEqualTo(0);
    }
  }

  private static WeakReference<?> consumeIteratorAfterDeletion(DiskBackedProcessableGraph graph)
      throws Exception {
    Key childKey = key("iterator-child");
    NodeEntry child = finished(graph, childKey, List.of());
    List<SkyKey> expected = new ArrayList<>();
    for (int i = 0; i < 128; i++) {
      Key parent = key("iterator-parent-" + i);
      expected.add(parent);
      child.addReverseDepAndCheckIfDone(parent);
    }
    // Only the iterator escapes this expression. It must retain the snapshot token independently
    // of a caller's reference to the collection, including while no SQL cursor is open.
    Iterator<SkyKey> iterator = child.getReverseDepsForDoneEntry().iterator();
    graph.remove(childKey);
    assertThat(graph.snapshot().liveAdjacencyViews()).isGreaterThan(0);
    List<SkyKey> actual = new ArrayList<>();
    iterator.forEachRemaining(actual::add);
    assertThat(actual).containsExactlyElementsIn(expected);
    assertPageBounds(graph.snapshot());
    return new WeakReference<>(iterator);
  }

  private static void assertPageBounds(Snapshot snapshot) {
    assertThat(snapshot.peakAdjacencyPageRows()).isGreaterThan(0);
    assertThat(snapshot.peakAdjacencyPageRows()).isAtMost(32);
    assertThat(snapshot.peakAdjacencyPageBytes()).isGreaterThan(0);
    // Includes canonical identity, full diagnostic key, checksums and row framing. The floor
    // admits one maximum-sized key even when the ordinary value-record ceiling is smaller.
    assertThat(snapshot.peakAdjacencyPageBytes())
        .isAtMost(
            Math.max(2 * LIMITS.maxKeyBytes() + 128, Math.min(65536, LIMITS.maxRecordBytes())));
  }

  @Test
  public void cleanReopenAndNativeInvalidationPreserveDirectGroupsAndDiagnosticKeys()
      throws Exception {
    CountingCodec codec = new CountingCodec();
    Key root = key("group-root");
    Key first = new Key("first", "first-edge-owner");
    Key second = new Key("second", "second-edge-owner");
    Key third = new Key("third", "third-edge-owner");
    List<List<SkyKey>> groups = List.of(List.of(first, second), List.of(third));
    try (var graph = open(codec)) {
      for (SkyKey dependency : List.of(first, second, third)) {
        NodeEntry leaf =
            finished(graph, new Key(((Key) dependency).name(), "node-owner"), List.of());
        leaf.addReverseDepAndCheckIfDone(root);
      }
      finished(graph, root, groups);
    }
    try (var graph = open(codec)) {
      assertThat(graph.getIfPresent(root).getDirectDeps())
          .containsExactly(first, second, third)
          .inOrder();
      EagerInvalidator.invalidate(
          graph,
          List.of(new Key(first.name(), "invalidating-alias")),
          new DirtyAndInflightTrackingProgressReceiver(EvaluationProgressReceiver.NULL),
          new InvalidatingNodeVisitor.DirtyingInvalidationState());
      assertThat(graph.getIfPresent(first).isChanged()).isTrue();
      assertThat(graph.getIfPresent(root).isDirty()).isTrue();
      assertThat(graph.getIfPresent(second).isDone()).isTrue();
      assertThat(graph.getIfPresent(third).isDone()).isTrue();
    }
    try (var graph = open(codec)) {
      NodeEntry leaf = graph.getIfPresent(first);
      assertThat(leaf.addReverseDepAndCheckIfDone(null))
          .isEqualTo(DependencyState.NEEDS_SCHEDULING);
      leaf.markRebuilding();
      leaf.setValue(new Payload("value"), IntVersion.of(2), null);
      // Identical recomputation retains the old semantic version, permitting native change pruning.
      assertThat(leaf.getVersion()).isEqualTo(IntVersion.of(1));
      NodeEntry parent = graph.getIfPresent(root);
      assertThat(parent.addReverseDepAndCheckIfDone(null))
          .isEqualTo(DependencyState.NEEDS_SCHEDULING);
      for (List<SkyKey> expected : groups) {
        List<SkyKey> dirtyGroup = parent.getNextDirtyDirectDeps();
        assertThat(dirtyGroup).containsExactlyElementsIn(expected).inOrder();
        for (int i = 0; i < expected.size(); i++) {
          assertThat(((Key) dirtyGroup.get(i)).diagnostic())
              .isEqualTo(((Key) expected.get(i)).diagnostic());
        }
        parent.addTemporaryDirectDepGroup(dirtyGroup);
        for (SkyKey dependency : dirtyGroup) {
          parent.signalDep(IntVersion.of(1), dependency);
        }
      }
      parent.markClean();
      assertThat(parent.getVersion()).isEqualTo(IntVersion.of(1));
      assertThat(parent.getValue()).isEqualTo(new Payload("value"));
      assertThat(graph.snapshot().activeDelegates()).isEqualTo(0);
    }
  }

  @Test
  public void reverseCopySurvivesLaterMutationAndNodeReplacement() throws Exception {
    CountingCodec codec = new CountingCodec();
    try (var graph = open(codec)) {
      Key childKey = key("child");
      NodeEntry child = finished(graph, childKey, List.of());
      Key first = key("first");
      Key second = key("second");
      child.addReverseDepAndCheckIfDone(first);
      child.addReverseDepAndCheckIfDone(second);
      codec.reset();
      Collection<SkyKey> copy = child.getReverseDepsForDoneEntry();
      assertThat(codec.keyDecodes.get()).isEqualTo(0);
      assertThat(copy.size()).isEqualTo(2);
      child.removeReverseDep(first);
      child.addReverseDepAndCheckIfDone(key("later"));
      graph.remove(childKey);
      NodeEntry replacement = finished(graph, childKey, List.of());
      replacement.addReverseDepAndCheckIfDone(key("replacement-parent"));
      assertThat(copy).containsExactly(first, second);
      assertThat(copy).containsExactly(first, second);
      assertThat(replacement.getReverseDepsForDoneEntry())
          .containsExactly(key("replacement-parent"));
    }
  }

  @Test
  public void reverseIdentityLookupPreservesAdmittedDiagnosticRepresentative() throws Exception {
    CountingCodec codec = new CountingCodec();
    try (var graph = open(codec)) {
      NodeEntry child = finished(graph, key("child"), List.of());
      Key admitted = new Key("parent", "original-owner");
      Key equalAlias = new Key("parent", "different-owner-".repeat(8));
      child.addReverseDepAndCheckIfDone(admitted);
      Collection<SkyKey> before = child.getReverseDepsForDoneEntry();
      child.removeReverseDep(equalAlias);
      assertThat(((Key) before.iterator().next()).diagnostic()).isEqualTo("original-owner");
      assertThat(child.getReverseDepsForDoneEntry()).isEmpty();
      // Deletion cleanup deliberately tolerates keys that are not reverse dependencies.
      child.removeReverseDepsFromDoneEntryDueToDeletion(Set.of(equalAlias, key("absent")));
      child.addReverseDepAndCheckIfDone(equalAlias);
      assertThat(((Key) child.getReverseDepsForDoneEntry().iterator().next()).diagnostic())
          .isEqualTo(equalAlias.diagnostic());
    }
  }

  private enum DirectCorruption {
    KEY("UPDATE direct_edges SET key=x'00000001' WHERE group_ordinal=1 AND ordinal=0"),
    IDENTITY("UPDATE direct_edges SET identity=x'01' WHERE group_ordinal=1 AND ordinal=0"),
    CHECKSUM("UPDATE direct_edges SET checksum=zeroblob(32) WHERE group_ordinal=1 AND ordinal=0"),
    WRONG_GROUP("UPDATE direct_edges SET group_ordinal=99 WHERE group_ordinal=1"),
    WRONG_ORDINAL("UPDATE direct_edges SET ordinal=99 WHERE group_ordinal=1 AND ordinal=1"),
    MISSING_MIDDLE("DELETE FROM direct_edges WHERE group_ordinal=1 AND ordinal=0"),
    MISSING_TAIL("DELETE FROM direct_edges WHERE group_ordinal=2 AND ordinal=1"),
    MISSING_GROUP("DELETE FROM dependency_groups WHERE ordinal=1"),
    MISSING_LAST_GROUP("DELETE FROM dependency_groups WHERE ordinal=2"),
    GROUP_SIZE("UPDATE dependency_groups SET size=size+1 WHERE ordinal=1"),
    GROUP_CHECKSUM("UPDATE dependency_groups SET checksum=zeroblob(32) WHERE ordinal=1"),
    EXTRA_EDGE(
        "INSERT INTO direct_edges SELECT node_id,generation,group_ordinal,99,identity,key,checksum"
            + " FROM direct_edges WHERE group_ordinal=2 AND ordinal=0"),
    HEADER("UPDATE nodes SET adjacency=zeroblob(44)");

    final String sql;

    DirectCorruption(String sql) {
      this.sql = sql;
    }
  }

  @Test
  public void corruptDirectRowsGroupsAndTerminalCountsFailClosed(
      @TestParameter DirectCorruption corruption) throws Exception {
    CountingCodec codec = new CountingCodec();
    Key root = key("corrupt-direct-root");
    try (var graph = open(codec)) {
      finished(
          graph,
          root,
          List.of(
              List.of(key("a"), key("b")),
              List.of(key("c"), key("d")),
              List.of(key("e"), key("f"))));
    }
    corrupt(corruption.sql);
    try (var graph = open(codec)) {
      assertThrows(
          DiskBackedProcessableGraph.GraphStorageException.class,
          () -> {
            // Complete consumption is required: row-local integrity does not authenticate parts of
            // an escaped view that the caller never reads, including the terminal count check.
            for (SkyKey unused : graph.getIfPresent(root).getDirectDeps()) {}
          });
      assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, graph::snapshot);
    }
  }

  private enum ReverseCorruption {
    KEY(
        "UPDATE reverse_edges SET key=x'00000001' WHERE born=(SELECT min(born) FROM"
            + " reverse_edges)"),
    IDENTITY(
        "UPDATE reverse_edges SET identity=x'01' WHERE born=(SELECT min(born) FROM reverse_edges)"),
    CHECKSUM(
        "UPDATE reverse_edges SET checksum=zeroblob(32) WHERE born=(SELECT min(born) FROM"
            + " reverse_edges)"),
    HIDDEN_BY_REVISION(
        "UPDATE reverse_edges SET born=born+100 WHERE born=(SELECT max(born) FROM reverse_edges)"),
    HIDDEN_BY_RETIREMENT(
        "UPDATE reverse_edges SET dead=0 WHERE born=(SELECT min(born) FROM reverse_edges)"),
    MISSING_FIRST("DELETE FROM reverse_edges WHERE born=(SELECT min(born) FROM reverse_edges)"),
    MISSING_LAST("DELETE FROM reverse_edges WHERE born=(SELECT max(born) FROM reverse_edges)"),
    EXTRA_EDGE(
        "INSERT INTO reverse_edges SELECT node_id,0,NULL,x'02',key,checksum FROM reverse_edges"
            + " LIMIT 1");

    final String sql;

    ReverseCorruption(String sql) {
      this.sql = sql;
    }
  }

  @Test
  public void corruptReverseRowsVisibilityAndTerminalCountsFailClosed(
      @TestParameter ReverseCorruption corruption) throws Exception {
    CountingCodec codec = new CountingCodec();
    Key root = key("corrupt-reverse-root");
    try (var graph = open(codec)) {
      NodeEntry entry = finished(graph, root, List.of());
      for (int i = 0; i < 3; i++) {
        entry.addReverseDepAndCheckIfDone(key("parent-" + i));
      }
    }
    corrupt(corruption.sql);
    try (var graph = open(codec)) {
      assertThrows(
          DiskBackedProcessableGraph.GraphStorageException.class,
          () -> {
            for (SkyKey unused : graph.getIfPresent(root).getReverseDepsForDoneEntry()) {}
          });
      assertThrows(DiskBackedProcessableGraph.GraphStorageException.class, graph::snapshot);
    }
  }

  private void corrupt(String sql) throws Exception {
    try (var database = DriverManager.getConnection("jdbc:sqlite:" + graphPath());
        var statement = database.createStatement()) {
      assertThat(statement.executeUpdate(sql)).isGreaterThan(0);
    }
  }

  private java.nio.file.Path graphPath() {
    return temporary.getRoot().toPath().resolve("graph.sqlite");
  }

  private DiskBackedProcessableGraph open(CountingCodec codec) throws IOException {
    return new DiskBackedProcessableGraph(graphPath(), codec, LIMITS, GROWTH);
  }

  private static NodeEntry finished(
      DiskBackedProcessableGraph graph, Key key, List<List<SkyKey>> groups) throws Exception {
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    assertThat(entry.addReverseDepAndCheckIfDone(null)).isEqualTo(DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    for (List<SkyKey> group : groups) {
      entry.addTemporaryDirectDepGroup(group);
      for (SkyKey dep : group) {
        entry.signalDep(IntVersion.of(1), dep);
      }
    }
    entry.setValue(new Payload("value"), IntVersion.of(1), null);
    return entry;
  }

  private static Key key(String name) {
    return new Key(name, "owner");
  }

  private record Key(String name, String diagnostic) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return SkyFunctionName.createNonHermetic("DISK_ADJACENCY_TEST");
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Key key && name.equals(key.name);
    }

    @Override
    public int hashCode() {
      return name.hashCode();
    }
  }

  private record Payload(String value) implements SkyValue {}

  private static final class CountingCodec implements DiskBackedProcessableGraph.Codec {
    final AtomicInteger keyEncodes = new AtomicInteger();
    final AtomicInteger keyDecodes = new AtomicInteger();
    final AtomicInteger valueEncodes = new AtomicInteger();
    final AtomicInteger valueDecodes = new AtomicInteger();

    void reset() {
      keyEncodes.set(0);
      keyDecodes.set(0);
      valueEncodes.set(0);
      valueDecodes.set(0);
    }

    @Override
    public String formatId() {
      return "normalized-adjacency-native-api-test-v1";
    }

    @Override
    public byte[] encodeKeyIdentity(SkyKey key, int limit) throws IOException {
      keyEncodes.incrementAndGet();
      return checked(((Key) key).name().getBytes(UTF_8), limit);
    }

    @Override
    public byte[] encodeKey(SkyKey key, int limit) throws IOException {
      keyEncodes.incrementAndGet();
      Key typed = (Key) key;
      byte[] name = typed.name().getBytes(UTF_8);
      byte[] diagnostic = typed.diagnostic().getBytes(UTF_8);
      return checked(
          ByteBuffer.allocate(4 + name.length + diagnostic.length)
              .putInt(name.length)
              .put(name)
              .put(diagnostic)
              .array(),
          limit);
    }

    @Override
    public SkyKey decodeKey(byte[] bytes) throws IOException {
      keyDecodes.incrementAndGet();
      if (bytes.length < 4) {
        throw new IOException("Truncated key");
      }
      ByteBuffer in = ByteBuffer.wrap(bytes);
      int length = in.getInt();
      if (length < 1 || length > in.remaining()) {
        throw new IOException("Invalid key length");
      }
      return new Key(
          new String(bytes, 4, length, UTF_8),
          new String(bytes, 4 + length, bytes.length - 4 - length, UTF_8));
    }

    @Override
    public byte[] encodeValue(SkyValue value, int limit) throws IOException {
      valueEncodes.incrementAndGet();
      if (ValueWithMetadata.getMaybeErrorInfo(value) != null
          || !ValueWithMetadata.getEvents(value).isEmpty()
          || !(ValueWithMetadata.justValue(value) instanceof Payload payload)) {
        throw new IOException("Unsupported test value");
      }
      byte[] text = payload.value().getBytes(UTF_8);
      return checked(
          ByteBuffer.allocate(1 + text.length)
              .put((byte) (value instanceof ValueWithMetadata ? 1 : 0))
              .put(text)
              .array(),
          limit);
    }

    @Override
    public SkyValue decodeValue(byte[] bytes) throws IOException {
      valueDecodes.incrementAndGet();
      if (bytes.length == 0 || (bytes[0] != 0 && bytes[0] != 1)) {
        throw new IOException("Invalid value wrapper");
      }
      Payload value = new Payload(new String(bytes, 1, bytes.length - 1, UTF_8));
      return bytes[0] == 0 ? value : ValueWithMetadata.wrapWithMetadata(value);
    }

    @Override
    public byte[] encodeVersion(Version version, int limit) throws IOException {
      if (version == Version.minimal()) {
        return checked(new byte[] {0}, limit);
      }
      return checked(
          ByteBuffer.allocate(9).put((byte) 1).putLong(((IntVersion) version).getVal()).array(),
          limit);
    }

    @Override
    public Version decodeVersion(byte[] bytes) throws IOException {
      if (bytes.length == 1 && bytes[0] == 0) {
        return Version.minimal();
      }
      if (bytes.length != 9 || bytes[0] != 1) {
        throw new IOException("Invalid version");
      }
      return IntVersion.of(ByteBuffer.wrap(bytes, 1, 8).getLong());
    }

    private static byte[] checked(byte[] bytes, int limit) throws IOException {
      if (bytes.length > limit) {
        throw new IOException("Test record exceeds limit");
      }
      return bytes;
    }
  }
}
