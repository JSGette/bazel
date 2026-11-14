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
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.concurrent.AbstractQueueVisitor;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.Limits;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.NodeEntry.DependencyState;
import com.google.devtools.build.skyframe.NodeEntry.DirtyType;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyFunctionException.ReifiedSkyFunctionException;
import com.google.testing.junit.testparameterinjector.TestParameter;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
      disk.close();
    }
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
    ParallelEvaluator evaluator =
        new ParallelEvaluator(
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
    EvaluationResult<SkyValue> result = evaluator.eval(ImmutableList.of(key));
    assertThat(result.hasError()).isFalse();
    return result;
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
      return "skywalker-graph-tester-string-metadata-v1";
    }

    @Override
    public byte[] encodeKey(SkyKey key, int limit) throws IOException {
      if (key == ErrorTransienceValue.KEY) {
        return new byte[] {1};
      }
      if (!(key instanceof GraphTester.Key typed)) {
        throw new IOException("Unsupported test key: " + key.getClass());
      }
      byte[] text = typed.argument().getBytes(UTF_8);
      return bounded(ByteBuffer.allocate(1 + text.length).put((byte) 0).put(text).array(), limit);
    }

    @Override
    public SkyKey decodeKey(byte[] bytes) throws IOException {
      if (bytes.length == 1 && bytes[0] == 1) {
        return ErrorTransienceValue.KEY;
      }
      if (bytes.length == 0 || bytes[0] != 0) {
        throw new IOException("Invalid test key tag");
      }
      return key(new String(bytes, 1, bytes.length - 1, UTF_8));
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
