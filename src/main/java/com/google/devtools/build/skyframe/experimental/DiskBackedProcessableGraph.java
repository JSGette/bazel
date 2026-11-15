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

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.annotation.Nullable;

/**
 * Experimental disk-authoritative completed-node metadata backend.
 *
 * <p>An explicitly enabled command session can select this backend with bounded opaque native pins;
 * the transitive native heap remains unqualified. An explicitly constructed {@link
 * InMemoryMemoizingEvaluator} can own its {@link InMemoryGraph} facade. It delegates the active
 * node state machine to {@link IncrementalInMemoryNodeEntry}; DONE entries have no strong resident
 * delegate or key index. A bounded weak registry preserves identity of escaped wrappers. SQLite
 * transactions atomically publish a small checked header, separate value payload, immutable
 * dependency groups, and revisioned reverse edges. Completed reverse-edge point mutations never
 * fetch the payload or rewrite direct dependencies. A deleted incarnation can never modify its
 * replacement. Schema, codec identity and an exclusive clean-close marker are validated before
 * reopening; no unclean shutdown recovery is attempted.
 *
 * <p>The reservation ledger bounds encoded records, fixed active slots, and live wrapper slots. It
 * is NOT an exact Java heap bound: native active state, returned collections, codec expansion, and
 * SQLite/native/page-cache allocations require separate qualification. Oversized records and slot
 * exhaustion fail explicitly. No worker waits for another worker to release a slot. Metadata I/O is
 * synchronous and serialized in this first functional slice. Unfinished-generation crash recovery,
 * arbitrary native value codecs, pooled key/label interning, and production enumeration are not
 * supported. These limitations must not be presented as a completed M1 memory gate.
 *
 * <p>Optional {@link GrowthLimits} reject native dependency/reverse-operation growth before
 * mutation and separately cap retained active delegates. They cover calls through this graph's
 * entry boundary, not SkyFunction-created input collections, compute states, scheduler queues or
 * returned result aliases. The active index uses per-entry tree nodes rather than retaining a
 * peak-sized bucket table. No admission path blocks waiting for another active node to finish.
 *
 * <p>Escaped adjacency collections retain bounded weak snapshot tokens; their iterators read
 * bounded pages without retaining JDBC cursors or transactions. A snapshot remains valid after node
 * deletion while this graph is open. Closing the graph invalidates all such I/O-backed views. Row
 * checksums, group continuity and terminal counts are checked on consumption; this is not
 * authentication of arbitrary nonmembership or of unconsumed rows. Native dirty reconstruction and
 * APIs requiring compressed dependency arrays still materialize their admitted adjacency eagerly.
 */
public final class DiskBackedProcessableGraph implements InMemoryGraph, AutoCloseable {
  /**
   * Failed initialization whose JDBC connection also failed to close.
   *
   * <p>The caller must retain this exact owner, together with any codec/resource reservations,
   * until {@link #close} succeeds. The original initialization failure is the cause; the first
   * failed cleanup is suppressed. Retrying cleanup only closes the same connection: it never
   * replays initialization, issues graph SQL, or certifies a clean graph. Successful cleanup is
   * idempotent and drops the connection. Failed retries retain it without accumulating exceptions.
   */
  public static final class OpenFailure extends IOException implements AutoCloseable {
    @Nullable private Connection connection;

    private OpenFailure(Throwable initializationFailure, Connection connection, Throwable cleanup) {
      super(
          "Cannot open experimental disk graph; failed connection cleanup remains owned",
          initializationFailure);
      this.connection = connection;
      addSuppressed(cleanup);
    }

    @Override
    public synchronized void close() throws IOException {
      if (connection == null) {
        return;
      }
      try {
        connection.close();
      } catch (SQLException | RuntimeException failure) {
        throw new IOException("Cannot close failed experimental disk graph connection", failure);
      }
      connection = null;
    }
  }

  @FunctionalInterface
  interface ConnectionFactory {
    Connection open(Path path) throws SQLException;
  }

  /**
   * Exact, deterministic encodings; decoders must preserve the supported slice's identity rules.
   */
  public interface Codec {
    /** Changes whenever encodings or supported identity/metadata semantics change. */
    String formatId();

    /** Full representative, including diagnostic data ignored by {@link SkyKey#equals}. */
    byte[] encodeKey(SkyKey key, int limit) throws IOException;

    /**
     * Nonempty canonical lookup identity: equal keys must encode identically and unequal keys must
     * encode differently. Full node representatives and dependency occurrences use {@link
     * #encodeKey} instead. The default is sufficient when full encodings follow key equality.
     */
    default byte[] encodeKeyIdentity(SkyKey key, int limit) throws IOException {
      return encodeKey(key, limit);
    }

    SkyKey decodeKey(byte[] bytes) throws IOException;

    byte[] encodeValue(SkyValue value, int limit) throws IOException;

    SkyValue decodeValue(byte[] bytes) throws IOException;

    byte[] encodeVersion(Version version, int limit) throws IOException;

    Version decodeVersion(byte[] bytes) throws IOException;

    /**
     * Opt-in runtime ownership of ordinary node_values records; no change to external references.
     */
    default boolean ownsValueRecords() {
      return false;
    }

    /**
     * A bounded speculative encoding. Transfer/discard detach ownership before returning callbacks;
     * callbacks must retain no native value and run outside both the codec and graph monitors.
     */
    interface PreparedValueEncoding {
      byte[] bytes();

      Runnable commit();

      Runnable discard();
    }

    default PreparedValueEncoding prepareValue(SkyValue value, int limit, ValueRecordOwner owner)
        throws IOException {
      throw new IOException("Codec does not own graph value records");
    }

    /**
     * Trusted graph-internal, exactly-once retirement after a checked SQL row is committed removed.
     * Validate before decrementing; after decrement no callback may make the same row retryable.
     */
    default Runnable retireValue(ValueRecordOwner owner, byte[] bytes) throws IOException {
      throw new IOException("Codec does not own graph value records");
    }
  }

  /** Actual graph-runtime authority plus a never-reused node incarnation and payload generation. */
  public record ValueRecordOwner(UUID graphRuntime, long nodeIncarnation, long valueGeneration) {
    public ValueRecordOwner {
      java.util.Objects.requireNonNull(graphRuntime);
      if (nodeIncarnation <= 0 || valueGeneration <= 0) {
        throw new IllegalArgumentException("Value record ownership requires positive identities");
      }
    }
  }

  /** Exact graph database/runtime, never-reused node incarnation and prepared value generation. */
  public record ExternalValueOwner(UUID runtimeEpoch, long nodeIncarnation, long valueGeneration) {
    public ExternalValueOwner {
      java.util.Objects.requireNonNull(runtimeEpoch);
      if (nodeIncarnation <= 0 || valueGeneration <= 0) {
        throw new IllegalArgumentException("External graph ownership requires positive identities");
      }
    }
  }

  /**
   * Optional external-value bridge. Calls must return promptly without blocking for payload I/O. A
   * successful restore owns an independent read pin; discard must also handle retain failures after
   * an ambiguous durable commit. Descriptors are opaque, bounded, exact-identity records.
   */
  public interface ExternalValues {
    UUID runtimeEpoch();

    /** Nonblocking, one-database-per-runtime binding; reopening the same database is permitted. */
    void bindGraphDatabase(UUID graphDatabaseId);

    String formatId();

    boolean supports(SkyKey key, SkyValueReference reference);

    ListenableFuture<byte[]> retain(
        SkyKey key, ExternalValueOwner owner, SkyValueReference reference);

    ListenableFuture<SkyValueReference> restore(
        SkyKey key, ExternalValueOwner owner, byte[] descriptor);

    /**
     * Releases exactly one successful restoration's independent read pin, never its durable graph
     * owner. Called outside graph monitors after all wrapped decoded leases and hydration calls
     * finish. Return promptly; successful future completion must establish actual resource release.
     * Failure is nonterminal: the graph retains the same reference and retries this idempotent
     * operation. A failed restore must clean up its own partial acquisitions before reporting
     * failure.
     */
    ListenableFuture<Void> releaseRestored(SkyValueReference reference);

    ListenableFuture<Void> release(ExternalValueOwner owner, byte[] descriptor);

    ListenableFuture<Void> discard(
        SkyKey key, ExternalValueOwner owner, SkyValueReference reference);

    /** Nonblocking notification after the graph descriptor is committed. */
    void published(SkyKey key, ExternalValueOwner owner, SkyValueReference reference);
  }

  /**
   * Reservations include escaped wrappers until they are collected, not merely until lookup ends.
   */
  public record Limits(long reservationBytes, int maxRecordBytes, int maxKeyBytes) {
    public Limits {
      if (reservationBytes <= 0
          || maxRecordBytes < 256
          || maxKeyBytes <= 0
          || maxKeyBytes > maxRecordBytes) {
        throw new IllegalArgumentException("Invalid disk graph limits");
      }
    }
  }

  /**
   * Hard structural limits, separate from encoded buffer reservations. Edge slots/key bytes are
   * cumulative for a resident incarnation: ordinary removals do not return credit while native
   * backing arrays can still retain their capacity. Successful invocation dependency retirement
   * frees indexed members and empty groups and returns only their direct-edge credits. These limits
   * do not measure Java object sizes.
   */
  public record GrowthLimits(
      int activeDelegates,
      int directDepSlots,
      int dependencyGroups,
      int reverseDepSlots,
      int reverseOperationSlots,
      long edgeKeyBytes) {
    public GrowthLimits {
      if (activeDelegates <= 0
          || directDepSlots < 0
          || dependencyGroups < 0
          || reverseDepSlots < 0
          || reverseOperationSlots < 0
          || edgeKeyBytes < 0) {
        throw new IllegalArgumentException("Invalid native graph growth limits");
      }
    }
  }

  /**
   * Payload bytes count encoded BLOB bytes transferred through JDBC, including attempted writes,
   * not filesystem/device traffic. Adjacency read rows count individually consumed edge/group rows;
   * write rows also include reclaimed history. Page peaks measure encoded edge pages, with fixed
   * header/group/cursor state covered separately by the token reservation.
   */
  public record Snapshot(
      long nodes,
      long doneNodes,
      int activeDelegates,
      int liveWrappers,
      long reservedBytes,
      long peakReservedBytes,
      long recordsWritten,
      long recordsRead,
      int peakActiveDelegates,
      long capacityRejections,
      long payloadBytesRead,
      long payloadBytesWritten,
      long adjacencyRowsRead,
      long adjacencyRowsWritten,
      int peakAdjacencyPageRows,
      int peakAdjacencyPageBytes,
      int liveAdjacencyViews) {}

  /**
   * Fatal for this experimental backend; never silently recompute or discard a completed record.
   */
  public static final class GraphStorageException extends IllegalStateException {
    GraphStorageException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  public static final class CapacityException extends IllegalStateException {
    CapacityException(String message) {
      super(message);
    }
  }

  public static final class StaleEntryException extends IllegalStateException {
    StaleEntryException(long id) {
      super("Deleted disk graph node incarnation: " + id);
    }
  }

  private static final int NEW = 0;
  private static final int DONE = 1;
  private static final int ACTIVE = 2;
  private static final int DIRTY = 3;
  private static final int FORMAT = 3;
  private static final int SCHEMA = 7;
  private static final int HAS_VALUE = 1;
  private static final int HAS_ERROR = 2;
  private static final Object NATIVE_OPERATION = new Object();
  private static final long WRAPPER_BYTES = 512;
  private static final long ADJACENCY_VIEW_BYTES = 256;
  private static final int ADJACENCY_PAGE_ROWS = 32;
  private final Codec codec;
  private final UUID valueOwnerEpoch = UUID.randomUUID();
  @Nullable private final ExternalValues externalValues;
  @Nullable private final ExternalValueRestorationRegistry restorations;
  private ListenableFuture<Void> externalTail = Futures.immediateVoidFuture();
  private SettableFuture<Void> externalIdle = completedIdle();
  private int externalOperations;
  private boolean externalClosing;
  private boolean externalCloseFailureReported;
  private boolean restorationCloseFailureReported;
  private boolean releasingExternal;
  private boolean dispatchingExternalReleases;
  private boolean dispatchExternalAgain;
  private boolean retryingExternal;
  private final ArrayDeque<PendingDiscard> pendingDiscards = new ArrayDeque<>();
  @Nullable private IOException externalFailure;

  public enum ExternalCommitPoint {
    BEFORE_COMMIT,
    AFTER_COMMIT
  }

  private Consumer<ExternalCommitPoint> externalCommitHook = unused -> {};

  public synchronized void setExternalCommitHookForTesting(Consumer<ExternalCommitPoint> hook) {
    externalCommitHook = java.util.Objects.requireNonNull(hook);
  }

  private final Limits limits;
  private final GrowthLimits growthLimits;
  private final Connection database;
  private final ReferenceQueue<NodeEntry> wrapperQueue = new ReferenceQueue<>();
  // TreeMap would also avoid retained HashMap capacity, but this map is bounded and rebuilt on
  // drain.
  private Map<Long, WrapperReference> wrappers = new HashMap<>();
  // Per-entry tree nodes are covered by each active reservation. Unlike HashMap, this index
  // retains no peak-sized bucket array after delegates finish or are removed.
  private final Map<Long, NativeEntry> active = new TreeMap<>();
  private long reservedBytes;
  private long peakReservedBytes;
  private long recordsWritten;
  private long recordsRead;
  private int peakActiveDelegates;
  private long capacityRejections;
  private long payloadBytesRead;
  private long payloadBytesWritten;
  private long adjacencyRowsRead;
  private long adjacencyRowsWritten;
  private int peakAdjacencyPageRows;
  private int peakAdjacencyPageBytes;
  private long nextAdjacencyView;
  private final ReferenceQueue<AdjacencyToken> adjacencyQueue = new ReferenceQueue<>();
  private final Map<Long, AdjacencyReference> adjacencyViews = new TreeMap<>();
  private boolean closed;
  private boolean databaseClosed;
  private boolean discardRequested;
  private Consumer<ClosePoint> closeHook = unused -> {};
  @Nullable private Throwable poisoned;

  enum ClosePoint {
    BEFORE_ADJACENCY_CLEANUP,
    BEFORE_CLEAN_MARKER,
    BEFORE_CONNECTION_CLOSE
  }

  synchronized void setCloseHookForTesting(Consumer<ClosePoint> hook) {
    closeHook = java.util.Objects.requireNonNull(hook);
  }

  synchronized boolean isResourceClosedForTesting() {
    return databaseClosed;
  }

  synchronized long retainedBytesForTesting() {
    return reservedBytes;
  }

  private static final class WrapperReference extends WeakReference<NodeEntry> {
    final long id;
    final long charge;

    WrapperReference(NodeEntry entry, ReferenceQueue<NodeEntry> queue, long id, long charge) {
      super(entry, queue);
      this.id = id;
      this.charge = charge;
    }
  }

  private record Row(
      long id,
      int state,
      @Nullable String dirtyType,
      int flags,
      @Nullable byte[] data,
      Adjacency adjacency) {}

  private record Adjacency(
      long generation,
      int groups,
      int directCount,
      long reverseRevision,
      int reverseCount,
      long directKeyBytes,
      long reverseKeyBytes) {
    static final Adjacency EMPTY = new Adjacency(0, 0, 0, 0, 0, 0, 0);

    byte[] bytes() {
      return ByteBuffer.allocate(4 * Long.BYTES + 3 * Integer.BYTES)
          .putLong(generation)
          .putInt(groups)
          .putInt(directCount)
          .putLong(reverseRevision)
          .putInt(reverseCount)
          .putLong(directKeyBytes)
          .putLong(reverseKeyBytes)
          .array();
    }

    static Adjacency parse(byte[] bytes) throws IOException {
      if (bytes == null) {
        return EMPTY;
      }
      if (bytes.length != 4 * Long.BYTES + 3 * Integer.BYTES) {
        throw new IOException("Invalid graph adjacency header length");
      }
      ByteBuffer input = ByteBuffer.wrap(bytes);
      Adjacency result =
          new Adjacency(
              input.getLong(),
              input.getInt(),
              input.getInt(),
              input.getLong(),
              input.getInt(),
              input.getLong(),
              input.getLong());
      if (result.generation <= 0
          || result.reverseRevision <= 0
          || result.groups < 0
          || result.directCount < result.groups
          || result.reverseCount < 0
          || result.directKeyBytes < 0
          || result.reverseKeyBytes < 0
          || (result.groups == 0 && result.directCount != 0)) {
        throw new IOException("Invalid graph adjacency header");
      }
      return result;
    }
  }

  /** The only imported native state is a complete, consolidated DONE record. */
  private static final class NativeEntry extends IncrementalInMemoryNodeEntry {
    long admittedDirectDeps;
    long admittedGroups;
    long admittedReverseDeps;
    long admittedReverseOperations;
    long admittedEdgeKeyBytes;
    long admittedDirectEdgeKeyBytes;

    NativeEntry(SkyKey key) {
      super(key);
    }

    void restore(
        SkyValue restoredValue,
        Version changed,
        Version evaluated,
        GroupedDeps deps,
        List<SkyKey> reverse) {
      value = restoredValue;
      version = NodeVersionGetter.get(changed, evaluated);
      directDeps = deps.compress();
      // Preserve the native compact representation: subsequent DONE reverse-edge mutations
      // dispatch on cardinality and expect a bare key or small array, not an arbitrary List.
      reverseDeps =
          switch (reverse.size()) {
            case 0 -> List.of();
            case 1 -> reverse.getFirst();
            case 2, 3, 4 -> reverse.toArray(SkyKey[]::new);
            default -> new ArrayList<>(reverse);
          };
      dirtyBuildingState = null;
    }
  }

  public DiskBackedProcessableGraph(Path path, Codec codec, Limits limits) throws IOException {
    this(
        path,
        codec,
        limits,
        new GrowthLimits(
            Integer.MAX_VALUE,
            limits.maxRecordBytes(),
            limits.maxRecordBytes(),
            limits.maxRecordBytes(),
            limits.maxRecordBytes(),
            4L * limits.maxRecordBytes()));
  }

  public DiskBackedProcessableGraph(
      Path path, Codec codec, Limits limits, GrowthLimits growthLimits) throws IOException {
    this(path, codec, limits, growthLimits, null);
  }

  public DiskBackedProcessableGraph(
      Path path,
      Codec codec,
      Limits limits,
      GrowthLimits growthLimits,
      @Nullable ExternalValues externalValues)
      throws IOException {
    this(
        path,
        codec,
        limits,
        growthLimits,
        externalValues,
        databasePath ->
            DriverManager.getConnection("jdbc:sqlite:" + databasePath.toAbsolutePath()));
  }

  // A per-construction fault seam; no global hook or caller-supplied JDBC connection can outlive
  // validation without an owner. Production uses only the public constructors above.
  DiskBackedProcessableGraph(
      Path path,
      Codec codec,
      Limits limits,
      GrowthLimits growthLimits,
      @Nullable ExternalValues externalValues,
      ConnectionFactory connectionFactory)
      throws IOException {
    this.codec = codec;
    this.externalValues = externalValues;
    this.restorations =
        externalValues == null
            ? null
            : new ExternalValueRestorationRegistry(
                this::reserveRestoration, externalValues::releaseRestored);
    this.limits = limits;
    this.growthLimits = growthLimits;
    String codecId = codec.formatId();
    if (codecId == null || codecId.isBlank() || codecId.length() > 256) {
      throw new IOException("Invalid experimental graph codec identity");
    }
    if (externalValues != null) {
      String externalId = externalValues.formatId();
      if (externalId == null || externalId.isBlank() || externalId.length() > 4096) {
        throw new IOException("Invalid external graph codec identity");
      }
      try {
        MessageDigest identity = MessageDigest.getInstance("SHA-256");
        digestField(identity, codecId.getBytes(StandardCharsets.UTF_8));
        digestField(identity, externalId.getBytes(StandardCharsets.UTF_8));
        digestField(
            identity, externalValues.runtimeEpoch().toString().getBytes(StandardCharsets.UTF_8));
        codecId = "external-graph-v1:" + java.util.HexFormat.of().formatHex(identity.digest());
      } catch (NoSuchAlgorithmException e) {
        throw new AssertionError(e);
      }
    }
    Connection opened = null;
    try {
      opened = connectionFactory.open(path);
      database = opened;
      try (Statement statement = database.createStatement()) {
        statement.execute("PRAGMA journal_mode=WAL");
        statement.execute("PRAGMA synchronous=FULL");
        statement.execute("PRAGMA cache_size=-1024");
        statement.execute("PRAGMA mmap_size=0");
        statement.execute("PRAGMA temp_store=FILE");
      }
      // The open claim and validation share a transaction, so two evaluators cannot both admit
      // themselves from an earlier clean snapshot. A competing writer fails closed.
      database.setAutoCommit(false);
      if (tableExists("nodes") && !tableExists("graph_metadata")) {
        throw new IOException("Unversioned experimental graph database");
      }
      try (Statement statement = database.createStatement()) {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS nodes (id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " identity BLOB NOT NULL UNIQUE, key BLOB NOT NULL, state INTEGER NOT NULL,"
                + " dirty_type TEXT, data BLOB,"
                + " checksum BLOB, flags INTEGER NOT NULL DEFAULT 0,"
                + " value_generation INTEGER NOT NULL DEFAULT 0, adjacency BLOB)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS node_values (node_id INTEGER PRIMARY KEY,"
                + " generation INTEGER NOT NULL, data BLOB NOT NULL, checksum BLOB NOT NULL)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS dependency_groups (node_id INTEGER NOT NULL,"
                + " generation INTEGER NOT NULL, ordinal INTEGER NOT NULL, size INTEGER NOT NULL,"
                + " checksum BLOB NOT NULL, PRIMARY KEY(node_id,generation,ordinal))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS direct_edges (node_id INTEGER NOT NULL, generation INTEGER"
                + " NOT NULL, group_ordinal INTEGER NOT NULL, ordinal INTEGER NOT NULL, identity"
                + " BLOB NOT NULL, key BLOB NOT NULL, checksum BLOB NOT NULL, PRIMARY"
                + " KEY(node_id,generation,group_ordinal,ordinal))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS reverse_edges (node_id INTEGER NOT NULL,"
                + " born INTEGER NOT NULL, dead INTEGER, identity BLOB NOT NULL, key BLOB NOT NULL,"
                + " checksum BLOB NOT NULL, PRIMARY KEY(node_id,born,identity))");
        statement.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS live_reverse_edge ON reverse_edges(node_id,identity)"
                + " WHERE dead IS NULL");
        statement.execute(
            "CREATE INDEX IF NOT EXISTS retired_reverse_edge ON reverse_edges(node_id,dead)"
                + " WHERE dead IS NOT NULL");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS external_values (node_id INTEGER NOT NULL,"
                + " generation INTEGER NOT NULL, descriptor BLOB NOT NULL, checksum BLOB NOT NULL,"
                + " state INTEGER NOT NULL, PRIMARY KEY(node_id,generation))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS graph_metadata (singleton INTEGER PRIMARY KEY"
                + " CHECK(singleton=1), schema_version INTEGER NOT NULL, codec_id TEXT NOT NULL,"
                + " clean_shutdown INTEGER NOT NULL, graph_database_id TEXT NOT NULL,"
                + " evaluation_high_water INTEGER NOT NULL CHECK(typeof(evaluation_high_water)="
                + "'integer' AND evaluation_high_water>=-1), evaluation_checksum BLOB NOT NULL)");
      }
      String newDatabaseId = UUID.randomUUID().toString();
      try (PreparedStatement insert =
          database.prepareStatement(
              "INSERT OR IGNORE INTO graph_metadata VALUES(1,?,?,1,?,-1,?)")) {
        insert.setInt(1, SCHEMA);
        insert.setString(2, codecId);
        insert.setString(3, newDatabaseId);
        insert.setBytes(4, evaluationChecksum(newDatabaseId, -1));
        insert.executeUpdate();
      }
      try (Statement statement = database.createStatement();
          ResultSet metadata =
              statement.executeQuery(
                  "SELECT schema_version,codec_id,clean_shutdown,graph_database_id FROM"
                      + " graph_metadata WHERE singleton=1")) {
        if (!metadata.next()
            || metadata.getInt(1) != SCHEMA
            || !codecId.equals(metadata.getString(2))) {
          throw new IOException("Experimental graph schema or codec identity mismatch");
        }
        if (metadata.getInt(3) != 1) {
          throw new IOException(
              "Unclean or concurrently owned experimental graph; recovery is not implemented");
        }
        if (externalValues != null) {
          externalValues.bindGraphDatabase(UUID.fromString(metadata.getString(4)));
        }
      }
      if (count("state=" + ACTIVE) != 0) {
        throw new IOException("Unfinished disk graph generation; recovery is not implemented");
      }
      readEvaluationHighWater();
      setCleanShutdown(false);
      database.commit();
      database.setAutoCommit(true);
    } catch (SQLException | IOException | RuntimeException e) {
      if (opened != null) {
        try {
          opened.close();
        } catch (SQLException | RuntimeException cleanup) {
          throw new OpenFailure(e, opened, cleanup);
        }
      }
      throw new IOException("Cannot open experimental disk graph", e);
    }
  }

  private boolean tableExists(String name) throws SQLException {
    try (PreparedStatement statement =
        database.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      statement.setString(1, name);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  /** Reserves before handing a version to the evaluator; unused reservations are never recycled. */
  @Override
  public synchronized IntVersion nextEvaluationVersion(@Nullable IntVersion previous) {
    checkOpen();
    try {
      database.setAutoCommit(false);
      boolean transactionEnded = false;
      Exception primary = null;
      try {
        long last = readEvaluationHighWater();
        if (previous != null) {
          last = Math.max(last, previous.getVal());
        }
        long next = Math.incrementExact(last);
        writeEvaluationHighWater(next);
        database.commit();
        transactionEnded = true;
        return IntVersion.of(next);
      } catch (SQLException | IOException | RuntimeException e) {
        primary = e;
        try {
          database.rollback();
          transactionEnded = true;
        } catch (SQLException cleanup) {
          e.addSuppressed(cleanup);
        }
        throw e;
      } finally {
        // setAutoCommit(true) may commit an unresolved transaction. After rollback failure leave
        // it owned by this poisoned graph for physical close, preserving the original exception.
        if (transactionEnded) {
          try {
            database.setAutoCommit(true);
          } catch (SQLException cleanup) {
            if (primary != null) {
              primary.addSuppressed(cleanup);
            } else {
              throw cleanup;
            }
          }
        }
      }
    } catch (SQLException | IOException | RuntimeException e) {
      throw failure(e);
    }
  }

  private static byte[] evaluationChecksum(String databaseId, long version) {
    return digest(0, 20, null, SCHEMA, databaseId.getBytes(StandardCharsets.UTF_8), longs(version));
  }

  private long readEvaluationHighWater() throws SQLException, IOException {
    try (Statement query = database.createStatement();
        ResultSet row =
            query.executeQuery(
                "SELECT evaluation_high_water,typeof(evaluation_high_water),"
                    + "length(graph_database_id),graph_database_id,length(evaluation_checksum),"
                    + "evaluation_checksum FROM graph_metadata WHERE singleton=1")) {
      if (!row.next()
          || !"integer".equals(row.getString(2))
          || row.getLong(1) < -1
          || row.getInt(3) != 36
          || row.getInt(5) != 32) {
        throw new IOException("Invalid graph evaluation version metadata");
      }
      String id = row.getString(4);
      try {
        if (!UUID.fromString(id).toString().equals(id)) {
          throw new IllegalArgumentException("Noncanonical graph UUID");
        }
      } catch (IllegalArgumentException e) {
        throw new IOException("Invalid graph evaluation version namespace", e);
      }
      long value = row.getLong(1);
      if (!MessageDigest.isEqual(row.getBytes(6), evaluationChecksum(id, value))) {
        throw new IOException("Graph evaluation version checksum mismatch");
      }
      return value;
    }
  }

  private void writeEvaluationHighWater(long version) throws SQLException, IOException {
    String id;
    try (Statement query = database.createStatement();
        ResultSet row =
            query.executeQuery("SELECT graph_database_id FROM graph_metadata WHERE singleton=1")) {
      if (!row.next()) {
        throw new IOException("Missing graph evaluation version metadata");
      }
      id = row.getString(1);
    }
    try (PreparedStatement update =
        database.prepareStatement(
            "UPDATE graph_metadata SET evaluation_high_water=?,evaluation_checksum=? WHERE"
                + " singleton=1")) {
      update.setLong(1, version);
      update.setBytes(2, evaluationChecksum(id, version));
      if (update.executeUpdate() != 1) {
        throw new IOException("Graph evaluation version metadata disappeared");
      }
    }
  }

  private void observePublishedVersions(NativeEntry entry) throws SQLException, IOException {
    long previous = readEvaluationHighWater();
    long observed = previous;
    if (entry.version.lastChanged() instanceof IntVersion changed) {
      observed = Math.max(observed, changed.getVal());
    }
    if (entry.version.lastEvaluated() instanceof IntVersion evaluated) {
      observed = Math.max(observed, evaluated.getVal());
    }
    if (observed > previous) {
      writeEvaluationHighWater(observed);
    }
  }

  private static SettableFuture<Void> completedIdle() {
    SettableFuture<Void> idle = SettableFuture.create();
    idle.set(null);
    return idle;
  }

  /** Nonblocking coordinator fence; callers may wait on the command thread, never a worker. */
  public synchronized ListenableFuture<Void> whenExternalOperationsComplete() {
    drainExternalReleases();
    if (externalOperations == 0 && externalFailure != null) {
      return Futures.immediateFailedFuture(externalFailure);
    }
    return Futures.nonCancellationPropagating(
        restorations == null
            ? externalIdle
            : Futures.whenAllSucceed(externalIdle, restorations.whenIdle())
                .call(() -> null, MoreExecutors.directExecutor()));
  }

  /** Retries required cleanup after a failed drain. Call only after current I/O has settled. */
  public synchronized ListenableFuture<Void> retryExternalCleanup() {
    if (closed) {
      return Futures.immediateFailedFuture(new IOException("Graph metadata is already retired"));
    }
    if (externalOperations != 0 || releasingExternal) {
      return Futures.immediateFailedFuture(new IOException("External operations are still active"));
    }
    scheduleExternalCleanupRetry();
    return whenExternalOperationsComplete();
  }

  private void scheduleExternalCleanupRetry() {
    if (restorations != null) {
      restorations.retry();
    }
    List<PendingDiscard> retry = List.copyOf(pendingDiscards);
    pendingDiscards.clear();
    externalFailure = null;
    retryingExternal = true;
    for (PendingDiscard discarded : retry) {
      // discardPreparation records required cleanup failures for the coordinator fence.
      var unusedDiscard = externalOperation(() -> discardPreparation(discarded));
    }
    retryingExternal = false;
    drainExternalReleases();
  }

  private synchronized <T> ListenableFuture<T> externalOperation(
      Callable<ListenableFuture<T>> operation) {
    if (externalOperations == 32) {
      return Futures.immediateFailedFuture(
          new IOException("External graph operation capacity exhausted"));
    }
    if (externalOperations++ == 0 && externalIdle.isDone()) {
      // A completed release can enqueue the next retired owner after its operation count reaches
      // zero, but before its release listener completes the coordinator fence. Keep that pending
      // idle epoch across the entire drain; replacing it would abandon already-issued waiters.
      externalIdle = SettableFuture.create();
    }
    ListenableFuture<T> result =
        Futures.whenAllComplete(externalTail)
            .callAsync(operation::call, MoreExecutors.directExecutor());
    externalTail = Futures.whenAllComplete(result).call(() -> null, MoreExecutors.directExecutor());
    result.addListener(
        () -> {
          synchronized (DiskBackedProcessableGraph.this) {
            externalOperations--;
            drainExternalReleases();
            if (externalOperations == 0 && !releasingExternal) {
              if (externalFailure == null) {
                externalIdle.set(null);
              } else {
                externalIdle.setException(externalFailure);
              }
            }
          }
        },
        MoreExecutors.directExecutor());
    return result;
  }

  private ExternalValues externalValues() {
    return java.util.Objects.requireNonNull(externalValues, "External values are not configured");
  }

  private record ExternalRecord(ExternalValueOwner owner, byte[] descriptor) {}

  private record PendingDiscard(
      SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {}

  private ListenableFuture<Void> discardPreparation(PendingDiscard discarded) {
    ListenableFuture<Void> cleanup;
    try {
      cleanup = externalValues().discard(discarded.key(), discarded.owner(), discarded.reference());
    } catch (Exception e) {
      cleanup = Futures.immediateFailedFuture(e);
    }
    return Futures.catchingAsync(
        cleanup,
        Exception.class,
        failure -> {
          synchronized (DiskBackedProcessableGraph.this) {
            pendingDiscards.addLast(discarded);
            externalFailure = new IOException("Unpublished external owner cleanup failed", failure);
          }
          return Futures.immediateFailedFuture(failure);
        },
        MoreExecutors.directExecutor());
  }

  private byte[] externalChecksum(ExternalRecord record) {
    return digest(
        record.owner().nodeIncarnation(),
        0,
        record.owner().runtimeEpoch().toString(),
        0,
        ByteBuffer.allocate(Long.BYTES).putLong(record.owner().valueGeneration()).array(),
        record.descriptor());
  }

  private ExternalRecord externalRecord(ResultSet rows) throws SQLException, IOException {
    if (rows.getLong(3) > limits.maxRecordBytes()) {
      throw new IOException("External descriptor exceeds graph record limit");
    }
    ExternalRecord record =
        new ExternalRecord(
            new ExternalValueOwner(
                externalValues().runtimeEpoch(), rows.getLong(1), rows.getLong(2)),
            rows.getBytes(4));
    if (!java.util.Arrays.equals(externalChecksum(record), rows.getBytes(5))) {
      throw new IOException("External descriptor checksum mismatch");
    }
    return record;
  }

  @Override
  public ListenableFuture<PreparedValue> prepareValueForPublication(
      SkyKey key, SkyValueReference reference) {
    return prepareExternalValue(key, reference);
  }

  /**
   * Allocates an exact generation, then asynchronously acquires persistent payload ownership.
   * Return null from compute and depend on this future until ready; setValue never waits for it.
   * Closing an unused PreparedValue or cancelling this future retires its exact preparation.
   */
  public synchronized ListenableFuture<PreparedValue> prepareExternalValue(
      SkyKey key, SkyValueReference reference) {
    checkOpen();
    if (externalClosing
        || externalValues == null
        || !externalValues.supports(key, reference)
        || externalOperations + pendingDiscards.size() >= 32) {
      return Futures.immediateFailedFuture(new IOException("Unsupported external graph value"));
    }
    final ExternalValueOwner owner;
    try (PreparedStatement query =
        database.prepareStatement("SELECT id,value_generation,state FROM nodes WHERE identity=?")) {
      query.setBytes(1, keyIdentityBytes(key));
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IOException("External value requires an existing graph node");
        }
        if (rows.getInt(3) != ACTIVE) {
          throw new IOException("External value requires an active graph node");
        }
        long id = rows.getLong(1);
        long generation = Math.incrementExact(rows.getLong(2));
        owner = new ExternalValueOwner(externalValues.runtimeEpoch(), id, generation);
        try (PreparedStatement update =
            database.prepareStatement("UPDATE nodes SET value_generation=? WHERE id=?")) {
          update.setLong(1, generation);
          update.setLong(2, id);
          update.executeUpdate();
        }
        try (PreparedStatement retire =
            database.prepareStatement(
                "UPDATE external_values SET state=2 WHERE node_id=? AND state=0")) {
          retire.setLong(1, id);
          retire.executeUpdate();
        }
      }
    } catch (SQLException | IOException | ArithmeticException e) {
      return Futures.immediateFailedFuture(e);
    }
    AtomicBoolean cancelled = new AtomicBoolean();
    ListenableFuture<PreparedValue> internal =
        externalOperation(
            () -> {
              ListenableFuture<byte[]> retaining;
              try {
                retaining = externalValues.retain(key, owner, reference);
              } catch (Exception e) {
                retaining = Futures.immediateFailedFuture(e);
              }
              ListenableFuture<PreparedValue> retained =
                  Futures.transformAsync(
                      retaining,
                      descriptor -> {
                        synchronized (DiskBackedProcessableGraph.this) {
                          checkOpen();
                          if (cancelled.get() || externalClosing || !currentPreparation(owner)) {
                            throw new IOException("External graph preparation was abandoned");
                          }
                          byte[] bounded = checked(descriptor.clone(), limits.maxRecordBytes());
                          ExternalRecord record = new ExternalRecord(owner, bounded);
                          try (PreparedStatement insert =
                              database.prepareStatement(
                                  "INSERT INTO external_values VALUES(?,?,?,?,0)")) {
                            insert.setLong(1, owner.nodeIncarnation());
                            insert.setLong(2, owner.valueGeneration());
                            insert.setBytes(3, bounded);
                            insert.setBytes(4, externalChecksum(record));
                            insert.executeUpdate();
                          }
                          return Futures.immediateFuture(
                              new PreparedValue(key, owner, bounded, reference));
                        }
                      },
                      MoreExecutors.directExecutor());
              return Futures.catchingAsync(
                  retained,
                  Exception.class,
                  failure -> {
                    ListenableFuture<Void> cleanup =
                        discardPreparation(new PendingDiscard(key, owner, reference));
                    return Futures.transformAsync(
                        cleanup,
                        unused -> Futures.immediateFailedFuture(failure),
                        MoreExecutors.directExecutor());
                  },
                  MoreExecutors.directExecutor());
            });
    ListenableFuture<PreparedValue> view = Futures.nonCancellationPropagating(internal);
    view.addListener(
        () -> {
          if (view.isCancelled()) {
            cancelled.set(true);
            internal.addListener(
                () -> {
                  try {
                    Futures.getDone(internal).close();
                  } catch (ExecutionException | RuntimeException ignored) {
                    /* Internal cleanup owns failure. */
                  }
                },
                MoreExecutors.directExecutor());
          }
        },
        MoreExecutors.directExecutor());
    drainExternalReleases();
    return view;
  }

  private boolean currentPreparation(ExternalValueOwner owner) throws SQLException {
    try (PreparedStatement query =
        database.prepareStatement("SELECT value_generation,state FROM nodes WHERE id=?")) {
      query.setLong(1, owner.nodeIncarnation());
      try (ResultSet row = query.executeQuery()) {
        return row.next() && row.getLong(1) == owner.valueGeneration() && row.getInt(2) == ACTIVE;
      }
    }
  }

  /** Prepared reference ownership moves to its graph row only after the row commits. */
  public final class PreparedValue extends StoredReference
      implements ProcessableGraph.ValuePublication {
    private final SkyValueReference original;
    private boolean installed;
    private boolean discarded;

    private PreparedValue(
        SkyKey key, ExternalValueOwner owner, byte[] descriptor, SkyValueReference original) {
      super(key, owner, descriptor, original);
      this.original = original;
    }

    @Override
    public SkyValueReference value() {
      return this;
    }

    @Override
    public void close() {
      synchronized (DiskBackedProcessableGraph.this) {
        if (installed || discarded) {
          return;
        }
        discarded = true;
        super.close();
        if (closed) {
          return;
        }
        try (PreparedStatement retire =
            database.prepareStatement(
                "UPDATE external_values SET state=2 WHERE node_id=? AND generation=? AND"
                    + " state=0")) {
          retire.setLong(1, owner.nodeIncarnation());
          retire.setLong(2, owner.valueGeneration());
          retire.executeUpdate();
          drainExternalReleases();
        } catch (SQLException e) {
          throw failure(e);
        }
      }
    }
  }

  /** No native payload/key equality: this is the authenticated persisted ownership certificate. */
  private static final class StoredReadIdentity implements SkyValueReference.ReadScopeIdentity {
    private final DiskBackedProcessableGraph authority;
    private final ExternalValueOwner owner;
    private final byte[] descriptor;
    private final int hash;

    StoredReadIdentity(
        DiskBackedProcessableGraph authority, ExternalValueOwner owner, byte[] descriptor) {
      this.authority = authority;
      this.owner = owner;
      // Keep the map key immutable even if a bridge incorrectly mutates its restore argument.
      // Full bytes bind native key, candidate and certificate in NativeActionGraphAdapter. The
      // extra encoded copy is covered by the independent scope's restoration reservation.
      this.descriptor = descriptor.clone();
      hash =
          31 * (31 * System.identityHashCode(authority) + owner.hashCode())
              + java.util.Arrays.hashCode(this.descriptor);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof StoredReadIdentity that
          && authority == that.authority
          && owner.equals(that.owner)
          && java.util.Arrays.equals(descriptor, that.descriptor);
    }
  }

  private class StoredReference implements SkyValueReference, AutoCloseable {
    final DiskBackedProcessableGraph graphOwner = DiskBackedProcessableGraph.this;
    final SkyKey key;
    final ExternalValueOwner owner;
    final byte[] descriptor;
    @Nullable final SkyValueReference original;
    @Nullable private final StoredReadIdentity readIdentity;
    @Nullable private StoredReadScope compatibilityScope;
    private boolean referenceClosed;

    StoredReference(
        SkyKey key, ExternalValueOwner owner, byte[] descriptor, SkyValueReference original) {
      this.key = key;
      this.owner = owner;
      this.descriptor = descriptor;
      this.original = original;
      readIdentity = null;
    }

    StoredReference(SkyKey key, ExternalValueOwner owner, byte[] descriptor) {
      this.key = key;
      this.owner = owner;
      this.descriptor = descriptor;
      this.original = null;
      readIdentity = new StoredReadIdentity(graphOwner, owner, descriptor);
    }

    @Override
    public boolean usesReadScopes() {
      return original == null || original.usesReadScopes();
    }

    @Override
    @Nullable
    public ReadScopeIdentity readScopeIdentity() {
      return readIdentity;
    }

    @Override
    @Nullable
    public ReadScope openReadScope() {
      if (original != null) {
        synchronized (DiskBackedProcessableGraph.this) {
          if (referenceClosed) {
            throw new SkyValueReference.UnavailableException(
                "External graph reference is closed", null);
          }
        }
        return original.openReadScope();
      }
      synchronized (DiskBackedProcessableGraph.this) {
        checkOpen();
        if (referenceClosed || externalClosing) {
          throw new SkyValueReference.UnavailableException(
              "External graph reference is closed", null);
        }
        final long reservation;
        try {
          validateExternalDescriptor(owner, descriptor);
          // Original scope control plus a declared certificate/local-index unit and both encoded
          // descriptor copies. This is structural admission, not a decoded/native heap estimate.
          reservation = 512L + 256L + 2L * descriptor.length + keyBytes(key).length;
        } catch (IOException e) {
          throw new SkyValueReference.UnavailableException("External graph descriptor is stale", e);
        }
        var restoration = java.util.Objects.requireNonNull(restorations).admit(reservation);
        var scope = new StoredReadScope(restoration);
        // Admission and graph-chain registration share the graph monitor with delete/replacement.
        // The chain cannot release the durable owner until this independent pin has been acquired.
        ListenableFuture<Void> acquisition =
            externalOperation(
                () -> restoration.start(() -> externalValues().restore(key, owner, descriptor)));
        acquisition.addListener(
            () -> {
              try {
                Futures.getDone(acquisition);
              } catch (ExecutionException | RuntimeException e) {
                restoration.schedulingFailed(e);
              }
            },
            MoreExecutors.directExecutor());
        return scope;
      }
    }

    private StoredReadScope compatibilityScope() {
      synchronized (DiskBackedProcessableGraph.this) {
        if (referenceClosed) {
          throw new SkyValueReference.UnavailableException(
              "External graph reference is closed", null);
        }
        if (compatibilityScope == null) {
          compatibilityScope = (StoredReadScope) java.util.Objects.requireNonNull(openReadScope());
        }
        return compatibilityScope;
      }
    }

    @Override
    public Lease acquireResident() {
      return original == null ? compatibilityScope().acquireResident() : original.acquireResident();
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return original == null ? compatibilityScope().requestResident() : original.requestResident();
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      if (!this.key.equals(key)) {
        throw new IllegalArgumentException("External graph key mismatch");
      }
      // Native acknowledgement is deferred until the graph row commits.
    }

    @Override
    public void close() {
      StoredReadScope scope;
      synchronized (DiskBackedProcessableGraph.this) {
        referenceClosed = true;
        scope = compatibilityScope;
      }
      if (scope != null) {
        var unused = scope.closeAsync();
      }
    }
  }

  /** A single consumer's independent pin; the immutable graph descriptor owns no reader table. */
  private static final class StoredReadScope implements SkyValueReference.ReadScope {
    private final ExternalValueRestorationRegistry.Owner restoration;

    StoredReadScope(ExternalValueRestorationRegistry.Owner restoration) {
      this.restoration = restoration;
      restoration.attach(this);
    }

    @Override
    public SkyValueReference.Lease acquireResident() {
      return restoration.acquireResident();
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return restoration.requestResident();
    }

    @Override
    public ListenableFuture<Void> closeAsync() {
      return restoration.closeAsync();
    }
  }

  public synchronized int restorationOwnerCountForTesting() {
    return restorations == null ? 0 : restorations.ownerCountForTesting();
  }

  private synchronized void drainExternalReleases() {
    if (dispatchingExternalReleases) {
      dispatchExternalAgain = true;
      return;
    }
    dispatchingExternalReleases = true;
    try {
      do {
        dispatchExternalAgain = false;
        startExternalRelease();
      } while (dispatchExternalAgain && !releasingExternal && externalFailure == null);
    } finally {
      dispatchingExternalReleases = false;
    }
  }

  private void startExternalRelease() {
    if (externalValues == null
        || closed
        || releasingExternal
        || retryingExternal
        || externalOperations >= 32
        || externalFailure != null) {
      return;
    }
    final ExternalRecord record;
    try (Statement statement = database.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT node_id,generation,length(descriptor),descriptor,checksum FROM"
                    + " external_values WHERE state=2 ORDER BY node_id,generation LIMIT 1")) {
      if (!rows.next()) {
        return;
      }
      record = externalRecord(rows);
    } catch (SQLException | IOException e) {
      externalFailure = new IOException("Cannot read retired external owner", e);
      externalIdle.setException(externalFailure);
      return;
    }
    releasingExternal = true;
    ListenableFuture<Void> release =
        externalOperation(
            () ->
                Futures.transformAsync(
                    externalValues.release(record.owner(), record.descriptor()),
                    unused -> {
                      synchronized (DiskBackedProcessableGraph.this) {
                        try (PreparedStatement delete =
                            database.prepareStatement(
                                "DELETE FROM external_values WHERE node_id=? AND generation=? AND"
                                    + " state=2")) {
                          delete.setLong(1, record.owner().nodeIncarnation());
                          delete.setLong(2, record.owner().valueGeneration());
                          delete.executeUpdate();
                        }
                      }
                      return Futures.immediateVoidFuture();
                    },
                    MoreExecutors.directExecutor()));
    release.addListener(
        () -> {
          synchronized (DiskBackedProcessableGraph.this) {
            releasingExternal = false;
            try {
              Futures.getDone(release);
            } catch (ExecutionException | RuntimeException e) {
              externalFailure = new IOException("Cannot retire external graph owner", e);
            }
            drainExternalReleases();
            if (externalOperations == 0 && !releasingExternal) {
              if (externalFailure == null) {
                externalIdle.set(null);
              } else {
                externalIdle.setException(externalFailure);
              }
            }
          }
        },
        MoreExecutors.directExecutor());
  }

  private void setCleanShutdown(boolean clean) throws SQLException {
    try (PreparedStatement statement =
        database.prepareStatement("UPDATE graph_metadata SET clean_shutdown=? WHERE singleton=1")) {
      statement.setInt(1, clean ? 1 : 0);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Missing experimental graph ownership marker");
      }
    }
  }

  private long activeCharge() {
    return 512L + 4L * limits.maxRecordBytes();
  }

  private void reserve(long bytes) {
    if (bytes > limits.reservationBytes() - reservedBytes) {
      capacityRejections++;
      throw new CapacityException(
          "Disk graph reservation exhausted: requested="
              + bytes
              + ", reserved="
              + reservedBytes
              + ", limit="
              + limits.reservationBytes());
    }
    reservedBytes += bytes;
    peakReservedBytes = Math.max(peakReservedBytes, reservedBytes);
  }

  private synchronized Runnable reserveRestoration(long bytes) {
    if (closed) {
      throw new CapacityException("Graph restoration storage is retiring");
    }
    reserve(bytes);
    AtomicBoolean returned = new AtomicBoolean();
    return () -> {
      synchronized (DiskBackedProcessableGraph.this) {
        if (returned.compareAndSet(false, true)) {
          reservedBytes -= bytes;
        }
      }
    };
  }

  private void drainWrappers() {
    boolean removed = false;
    WrapperReference ref;
    while ((ref = (WrapperReference) wrapperQueue.poll()) != null) {
      if (wrappers.remove(ref.id, ref)) {
        reservedBytes -= ref.charge;
        removed = true;
      }
    }
    if (removed) {
      wrappers = new HashMap<>(wrappers); // Do not retain a peak-sized weak index table forever.
    }
  }

  private void checkOpen() {
    if (closed || discardRequested || poisoned != null) {
      throw new GraphStorageException("Disk graph is closed or unusable", poisoned);
    }
    if (restorations != null) {
      restorations.collect();
    }
    drainWrappers();
    try {
      drainAdjacencyViews();
    } catch (SQLException e) {
      throw failure(e);
    }
  }

  private GraphStorageException failure(Exception cause) {
    poisoned = cause;
    return new GraphStorageException("Experimental disk graph storage failed", cause);
  }

  private byte[] keyBytes(SkyKey key) throws IOException {
    return checked(codec.encodeKey(key, limits.maxKeyBytes()), limits.maxKeyBytes());
  }

  private byte[] keyIdentityBytes(SkyKey key) throws IOException {
    byte[] identity = codec.encodeKeyIdentity(key, limits.maxKeyBytes());
    if (identity == null || identity.length == 0) {
      throw new IOException("Encoded graph key identity must be nonempty");
    }
    return checked(identity, limits.maxKeyBytes());
  }

  private static byte[] checked(byte[] bytes, int limit) throws IOException {
    if (bytes.length > limit) {
      throw new IOException(
          "Encoded disk graph field exceeds limit: " + bytes.length + " > " + limit);
    }
    return bytes;
  }

  @Override
  public synchronized NodeEntry get(@Nullable SkyKey requestor, Reason reason, SkyKey key) {
    checkOpen();
    try {
      byte[] encoded = keyIdentityBytes(key);
      try (PreparedStatement statement =
          database.prepareStatement(
              "SELECT id,length(key),key,length(identity),identity FROM nodes WHERE identity=?")) {
        statement.setBytes(1, encoded);
        try (ResultSet rows = statement.executeQuery()) {
          if (!rows.next()) {
            return null;
          }
          InMemoryNodeEntry entry = storedWrapper(rows);
          if (!entry.getKey().equals(key)) {
            throw new IOException("Encoded graph key identity aliases unequal keys");
          }
          return entry;
        }
      }
    } catch (SQLException | IOException e) {
      throw failure(e);
    }
  }

  /** Reconstructs the first-admitted representative, never the caller's equal key variant. */
  private InMemoryNodeEntry storedWrapper(ResultSet rows) throws SQLException, IOException {
    long id = rows.getLong(1);
    if (rows.getLong(2) > limits.maxKeyBytes()
        || rows.getLong(4) <= 0
        || rows.getLong(4) > limits.maxKeyBytes()) {
      throw new IOException("Stored graph key or identity exceeds configured limit");
    }
    WrapperReference existing = wrappers.get(id);
    NodeEntry entry = existing == null ? null : existing.get();
    if (entry != null) {
      return (InMemoryNodeEntry) entry;
    }
    byte[] encoded = rows.getBytes(3);
    SkyKey key = codec.decodeKey(encoded);
    if (!java.util.Arrays.equals(rows.getBytes(5), keyIdentityBytes(key))) {
      throw new IOException("Stored graph key identity does not match its representative");
    }
    return (InMemoryNodeEntry) wrapper(id, key, encoded.length);
  }

  private NodeEntry wrapper(long id, SkyKey key, int keyBytes) {
    WrapperReference existing = wrappers.get(id);
    NodeEntry entry = existing == null ? null : existing.get();
    if (entry != null) {
      return entry;
    }
    if (existing != null && wrappers.remove(id, existing)) {
      reservedBytes -= existing.charge;
    }
    long charge = WRAPPER_BYTES + keyBytes;
    reserve(charge);
    NodeEntry created =
        (NodeEntry)
            Proxy.newProxyInstance(
                NodeEntry.class.getClassLoader(),
                new Class<?>[] {InMemoryNodeEntry.class},
                (proxy, method, arguments) -> {
                  if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                      case "equals" -> proxy == arguments[0];
                      case "hashCode" -> System.identityHashCode(proxy);
                      case "toString" -> "DiskNode(" + id + ", " + key + ")";
                      default -> throw new AssertionError(method);
                    };
                  }
                  return switch (method.getName()) {
                    // The weak canonical proxy is this incarnation's token. Never route this
                    // query through invoke(), which can materialize a temporary NativeEntry.
                    case "getNodeIdentity" -> proxy;
                    case "getKey" -> key;
                    case "keepsEdges", "retainsReverseDepsAfterDone" -> true;
                    case "getValue", "getValueMaybeWithMetadata", "toValue" ->
                        compatibilityValue(id, key, method.getName());
                    default -> invoke(id, key, method, arguments);
                  };
                });
    wrappers.put(id, new WrapperReference(created, wrapperQueue, id, charge));
    return created;
  }

  private SkyValue compatibilityValue(long id, SkyKey key, String method) throws Throwable {
    SkyValue observed;
    synchronized (this) {
      checkOpen();
      try {
        if (method.equals("getValue") && row(id).state() != DONE) {
          throw new IllegalStateException("No value until graph node is done");
        }
        String observation =
            method.equals("toValue")
                ? "toValueNonBlocking"
                : "getValueMaybeWithMetadataNonBlocking";
        observed = (SkyValue) invoke(id, key, InMemoryNodeEntry.class.getMethod(observation), null);
      } catch (SQLException | IOException e) {
        throw failure(e);
      }
    }
    // Compatibility inspection may block. Payload waits must never hold the graph monitor.
    SkyValue resolved = ValueWithMetadata.resolveReferences(observed);
    return method.equals("getValue") ? ValueWithMetadata.justValue(resolved) : resolved;
  }

  private synchronized NodeEntry create(SkyKey key) {
    checkOpen();
    try (PreparedStatement statement =
        database.prepareStatement(
            "INSERT OR IGNORE INTO nodes(identity,key,state) VALUES(?,?,?)")) {
      statement.setBytes(1, keyIdentityBytes(key));
      statement.setBytes(2, keyBytes(key));
      statement.setInt(3, NEW);
      statement.executeUpdate();
      return get(null, Reason.OTHER, key);
    } catch (SQLException | IOException e) {
      throw failure(e);
    }
  }

  @Override
  public NodeBatch createIfAbsentBatch(
      @Nullable SkyKey requestor, Reason reason, Iterable<? extends SkyKey> keys) {
    for (SkyKey key : keys) {
      // Creation is eager. The returned batch deliberately resolves the current incarnation.
      create(key);
    }
    return this::create;
  }

  @Override
  public NodeBatch getBatch(
      @Nullable SkyKey requestor, Reason reason, Iterable<? extends SkyKey> keys) {
    return key -> get(requestor, reason, key);
  }

  @Override
  public Map<SkyKey, NodeEntry> getBatchMap(
      @Nullable SkyKey requestor, Reason reason, Iterable<? extends SkyKey> keys) {
    Map<SkyKey, NodeEntry> result = new LinkedHashMap<>();
    for (SkyKey key : keys) {
      NodeEntry entry = get(requestor, reason, key);
      if (entry != null) {
        result.put(key, entry);
      }
    }
    return result;
  }

  @Override
  public LookupHint getLookupHint(SkyKey key) {
    return LookupHint.INDIVIDUAL;
  }

  @Override
  public DepsReport analyzeDepsDoneness(SkyKey parent, List<SkyKey> deps) {
    return DepsReport.NO_INFORMATION;
  }

  @Override
  public InMemoryNodeEntry getIfPresent(SkyKey key) {
    return (InMemoryNodeEntry) get(null, Reason.OTHER, key);
  }

  @Override
  public synchronized int valuesSize() {
    checkOpen();
    try {
      return Math.toIntExact(count("1"));
    } catch (SQLException e) {
      throw failure(e);
    }
  }

  private static String selection(boolean doneOnly) {
    // Match InMemoryGraphImpl: a done node with a non-null value is included even if it also has
    // error metadata. Error-only entries are absent. No decoder is required to inspect this flag.
    return doneOnly ? "state=" + DONE + " AND (flags & " + HAS_VALUE + ") != 0" : "1";
  }

  private synchronized int viewSize(boolean doneOnly) {
    checkOpen();
    try {
      return Math.toIntExact(count(selection(doneOnly)));
    } catch (SQLException e) {
      throw failure(e);
    }
  }

  private synchronized boolean containsKey(Object candidate, boolean doneOnly) {
    if (!(candidate instanceof SkyKey key)) {
      return false;
    }
    checkOpen();
    try (PreparedStatement statement =
        database.prepareStatement(
            "SELECT 1 FROM nodes WHERE identity=? AND " + selection(doneOnly))) {
      statement.setBytes(1, keyIdentityBytes(key));
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException | IOException e) {
      throw failure(e);
    }
  }

  private synchronized Iterator<InMemoryNodeEntry> nodeIterator(boolean doneOnly) {
    checkOpen();
    long fence;
    try (Statement statement = database.createStatement();
        ResultSet rows = statement.executeQuery("SELECT coalesce(max(id),0) FROM nodes")) {
      rows.next();
      fence = rows.getLong(1);
    } catch (SQLException e) {
      throw failure(e);
    }
    return new Iterator<>() {
      private long after;
      @Nullable private InMemoryNodeEntry ready;
      private boolean finished;

      @Override
      public boolean hasNext() {
        synchronized (DiskBackedProcessableGraph.this) {
          checkOpen();
          if (ready != null) {
            return true;
          }
          if (finished) {
            return false;
          }
          // A keyset page of one keeps a single charged wrapper buffered. There is no retained
          // JDBC cursor, all-key list, or per-completed-node descriptor. The ID fence gives a
          // finite weakly consistent traversal even if other threads append new incarnations.
          try (PreparedStatement statement =
              database.prepareStatement(
                  "SELECT id,length(key),key,length(identity),identity FROM nodes"
                      + " WHERE id>? AND id<=? AND "
                      + selection(doneOnly)
                      + " ORDER BY id LIMIT 1")) {
            statement.setLong(1, after);
            statement.setLong(2, fence);
            try (ResultSet rows = statement.executeQuery()) {
              if (!rows.next()) {
                finished = true;
                return false;
              }
              long nextId = rows.getLong(1);
              ready = (InMemoryNodeEntry) storedWrapper(rows);
              // Capacity rejection must not consume this row. A caller may release an earlier
              // escaped wrapper and retry the same iterator without silently skipping a node.
              after = nextId;
              return true;
            }
          } catch (SQLException | IOException e) {
            throw failure(e);
          }
        }
      }

      @Override
      public InMemoryNodeEntry next() {
        synchronized (DiskBackedProcessableGraph.this) {
          if (!hasNext()) {
            throw new NoSuchElementException();
          }
          InMemoryNodeEntry result = ready;
          ready = null;
          return result;
        }
      }
    };
  }

  @Override
  public Map<SkyKey, SkyValue> getValues() {
    return valueView(false);
  }

  @Override
  public Map<SkyKey, SkyValue> getDoneValues() {
    return valueView(true);
  }

  private Map<SkyKey, SkyValue> valueView(boolean doneOnly) {
    return Collections.unmodifiableMap(
        new AbstractMap<>() {
          @Override
          public int size() {
            return viewSize(doneOnly);
          }

          @Override
          public boolean containsKey(Object key) {
            return DiskBackedProcessableGraph.this.containsKey(key, doneOnly);
          }

          @Override
          public SkyValue get(Object key) {
            if (!(key instanceof SkyKey skyKey) || !containsKey(skyKey)) {
              return null;
            }
            InMemoryNodeEntry entry = getIfPresent(skyKey);
            if (entry == null || (doneOnly && !entry.isDone())) {
              return null;
            }
            return entry.toValue();
          }

          @Override
          public Set<SkyKey> keySet() {
            return new AbstractSet<>() {
              @Override
              public Iterator<SkyKey> iterator() {
                Iterator<InMemoryNodeEntry> entries = nodeIterator(doneOnly);
                return new Iterator<>() {
                  @Override
                  public boolean hasNext() {
                    return entries.hasNext();
                  }

                  @Override
                  public SkyKey next() {
                    return entries.next().getKey();
                  }
                };
              }

              @Override
              public int size() {
                return viewSize(doneOnly);
              }

              @Override
              public boolean contains(Object key) {
                return DiskBackedProcessableGraph.this.containsKey(key, doneOnly);
              }
            };
          }

          @Override
          public Set<Map.Entry<SkyKey, SkyValue>> entrySet() {
            return new AbstractSet<>() {
              @Override
              public Iterator<Map.Entry<SkyKey, SkyValue>> iterator() {
                Iterator<InMemoryNodeEntry> entries = nodeIterator(doneOnly);
                return new Iterator<>() {
                  @Override
                  public boolean hasNext() {
                    return entries.hasNext();
                  }

                  @Override
                  public Map.Entry<SkyKey, SkyValue> next() {
                    InMemoryNodeEntry entry = entries.next();
                    return new SimpleImmutableEntry<>(entry.getKey(), entry.toValue());
                  }
                };
              }

              @Override
              public int size() {
                return viewSize(doneOnly);
              }
            };
          }
        });
  }

  @Override
  public Collection<InMemoryNodeEntry> getAllNodeEntries() {
    return Collections.unmodifiableCollection(
        new AbstractCollection<>() {
          @Override
          public Iterator<InMemoryNodeEntry> iterator() {
            return nodeIterator(false);
          }

          @Override
          public int size() {
            return valuesSize();
          }
        });
  }

  @Override
  public void parallelForEach(Consumer<InMemoryNodeEntry> consumer) {
    // The interface permits sequential callbacks. Never hold the SQL monitor while invoking one.
    for (InMemoryNodeEntry entry : getAllNodeEntries()) {
      consumer.accept(entry);
    }
  }

  @Override
  public void removeIfDone(SkyKey key) {
    List<Runnable> refunds = codec.ownsValueRecords() ? new ArrayList<>(2) : null;
    Throwable primary = null;
    try {
      synchronized (this) {
        checkOpen();
        NodeEntry entry = getIfPresent(key);
        if (entry != null && entry.isDone()) {
          removeLocked(key, refunds);
        }
      }
    } catch (RuntimeException | Error failure) {
      primary = failure;
      throw failure;
    } finally {
      runValueRefunds(refunds, primary);
    }
  }

  @Override
  public void cleanupInterningPools() {
    // This backend never installs a global SkyKey or Label pool. The explicit-owner evaluator
    // constructor likewise allocates no temporary graph or interning pool.
  }

  @Override
  public void remove(SkyKey key) {
    List<Runnable> refunds = codec.ownsValueRecords() ? new ArrayList<>(2) : null;
    Throwable primary = null;
    try {
      synchronized (this) {
        removeLocked(key, refunds);
      }
    } catch (RuntimeException | Error failure) {
      primary = failure;
      throw failure;
    } finally {
      runValueRefunds(refunds, primary);
    }
  }

  private void removeLocked(SkyKey key, @Nullable List<Runnable> refunds) {
    checkOpen();
    long operationCharge = codec.ownsValueRecords() ? 3L * limits.maxRecordBytes() : 0;
    reserve(operationCharge);
    try {
      byte[] encoded = keyIdentityBytes(key);
      long removedId = 0;
      ValueRecord retired = null;
      database.setAutoCommit(false);
      try (PreparedStatement select =
          database.prepareStatement("SELECT id FROM nodes WHERE identity=?")) {
        select.setBytes(1, encoded);
        try (ResultSet rows = select.executeQuery()) {
          if (rows.next()) {
            long id = rows.getLong(1);
            removedId = id;
            retired = valueRecordToRetire(row(id));
            if (active.remove(id) != null) {
              reservedBytes -= activeCharge();
            }
            try (PreparedStatement retire =
                database.prepareStatement("UPDATE external_values SET state=2 WHERE node_id=?")) {
              retire.setLong(1, id);
              retire.executeUpdate();
            }
            try (PreparedStatement payload =
                database.prepareStatement("DELETE FROM node_values WHERE node_id=?")) {
              payload.setLong(1, id);
              payload.executeUpdate();
            }
          }
        }
      }
      try (PreparedStatement delete =
          database.prepareStatement("DELETE FROM nodes WHERE identity=?")) {
        delete.setBytes(1, encoded);
        delete.executeUpdate();
      }
      externalCommitHook.accept(ExternalCommitPoint.BEFORE_COMMIT);
      database.commit();
      if (retired != null) {
        java.util.Objects.requireNonNull(refunds)
            .add(codec.retireValue(retired.owner(), retired.bytes()));
      }
      externalCommitHook.accept(ExternalCommitPoint.AFTER_COMMIT);
      database.setAutoCommit(true);
      drainExternalReleases();
      if (removedId != 0) {
        collectAdjacencyHistory(removedId);
      }
      // Escaped old wrappers remain charged until collected and fail on their next operation.
    } catch (SQLException | IOException | RuntimeException | Error e) {
      try {
        database.rollback();
        database.setAutoCommit(true);
      } catch (SQLException | RuntimeException | Error cleanup) {
        if (e != cleanup) {
          e.addSuppressed(cleanup);
        }
      }
      poisoned = e;
      if (e instanceof Error error) {
        throw error;
      }
      throw failure((Exception) e);
    } finally {
      reservedBytes -= operationCharge;
    }
  }

  private record ValueRecord(ValueRecordOwner owner, byte[] bytes) {}

  @Nullable
  private ValueRecord valueRecordToRetire(Row row) throws SQLException, IOException {
    if (!codec.ownsValueRecords() || row.adjacency().generation() == 0) {
      return null;
    }
    byte[] bytes = readPayload(row);
    if (bytes[0] == 1) {
      return null; // External descriptor lifetime belongs to its existing bridge.
    }
    if (bytes[0] != 0) {
      throw new IOException("Unsupported ordinary value record tag");
    }
    return new ValueRecord(
        new ValueRecordOwner(valueOwnerEpoch, row.id(), row.adjacency().generation()),
        java.util.Arrays.copyOfRange(bytes, 1, bytes.length));
  }

  private void runValueRefunds(@Nullable List<Runnable> refunds, @Nullable Throwable primary) {
    if (refunds == null || refunds.isEmpty()) {
      return;
    }
    if (Thread.holdsLock(this)) {
      throw new IllegalStateException("Value refunds require the graph monitor to be released");
    }
    Throwable failed = null;
    for (Runnable refund : refunds) {
      try {
        refund.run();
      } catch (RuntimeException | Error failure) {
        if (failed == null) {
          failed = failure;
        } else if (failed != failure) {
          failed.addSuppressed(failure);
        }
      }
    }
    if (failed != null) {
      synchronized (this) {
        poisoned = failed;
      }
      if (primary != null) {
        if (primary != failed) {
          primary.addSuppressed(failed);
        }
        return;
      }
      if (failed instanceof Error error) {
        throw error;
      }
      throw (RuntimeException) failed;
    }
  }

  private Row row(long id) throws SQLException, IOException {
    try (PreparedStatement statement =
        database.prepareStatement(
            "SELECT state,dirty_type,length(data),data,checksum,length(key),key,flags,"
                + "length(identity),identity,length(adjacency),adjacency FROM nodes"
                + " WHERE id=?")) {
      statement.setLong(1, id);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new StaleEntryException(id);
        }
        if (rows.getLong(3) > limits.maxRecordBytes()
            || rows.getLong(6) > limits.maxKeyBytes()
            || rows.getLong(9) <= 0
            || rows.getLong(9) > limits.maxKeyBytes()
            || rows.getLong(11) > 44) {
          throw new IOException("Stored graph record exceeds configured limit");
        }
        int state = rows.getInt(1);
        String dirtyType = rows.getString(2);
        int flags = rows.getInt(8);
        byte[] data = rows.getBytes(4);
        byte[] checksum = rows.getBytes(5);
        byte[] adjacencyBytes = rows.getBytes(12);
        Adjacency adjacency = Adjacency.parse(adjacencyBytes);
        if (data == null) {
          if (state == DONE || state == DIRTY || checksum != null || adjacencyBytes != null) {
            throw new IOException("Missing completed graph record");
          }
        } else if (checksum == null
            || adjacencyBytes == null
            || !MessageDigest.isEqual(
                checksum,
                digest(
                    id,
                    state,
                    dirtyType,
                    flags,
                    rows.getBytes(10),
                    rows.getBytes(7),
                    adjacencyBytes,
                    data))) {
          throw new IOException("Completed graph record checksum mismatch");
        }
        return new Row(id, state, dirtyType, flags, data, adjacency);
      }
    }
  }

  private void store(
      long id, int state, @Nullable String dirtyType, int flags, @Nullable byte[] data)
      throws SQLException {
    // State-only updates change the checked header atomically. Callers changing adjacency or a
    // payload enclose all corresponding rows and this header in the same transaction.
    byte[] key = null;
    byte[] identity = null;
    byte[] adjacency = null;
    if (data != null) {
      try (PreparedStatement select =
          database.prepareStatement("SELECT identity,key,adjacency FROM nodes WHERE id=?")) {
        select.setLong(1, id);
        try (ResultSet rows = select.executeQuery()) {
          if (!rows.next()) {
            throw new StaleEntryException(id);
          }
          identity = rows.getBytes(1);
          key = rows.getBytes(2);
          adjacency = rows.getBytes(3);
        }
      }
    }
    try (PreparedStatement statement =
        database.prepareStatement(
            "UPDATE nodes SET state=?,dirty_type=?,data=?,checksum=?,flags=? WHERE id=?")) {
      statement.setInt(1, state);
      statement.setString(2, dirtyType);
      statement.setBytes(3, data);
      statement.setBytes(
          4,
          data == null
              ? null
              : digest(id, state, dirtyType, flags, identity, key, adjacency, data));
      statement.setInt(5, flags);
      statement.setLong(6, id);
      if (statement.executeUpdate() != 1) {
        throw new StaleEntryException(id);
      }
    }
  }

  private void storeCompleted(
      long id, NativeEntry entry, int flags, byte[] data, @Nullable List<Runnable> refunds)
      throws SQLException, IOException {
    SkyValue value = entry.getValueMaybeWithMetadataNonBlocking();
    StoredReference reference = value instanceof StoredReference stored ? stored : null;
    Codec.PreparedValueEncoding preparedEncoding = null;
    boolean commitAttempted = false;
    Throwable primary = null;
    database.setAutoCommit(false);
    try {
      Row previous = row(id);
      ValueRecord retired = valueRecordToRetire(previous);
      if (reference != null) {
        if (reference.graphOwner != this || reference.owner.nodeIncarnation() != id) {
          throw new IOException("Foreign external graph descriptor");
        }
        try (PreparedStatement query =
            database.prepareStatement(
                "SELECT node_id,generation,length(descriptor),descriptor,checksum,state"
                    + " FROM external_values WHERE node_id=? AND generation=?")) {
          query.setLong(1, id);
          query.setLong(2, reference.owner.valueGeneration());
          try (ResultSet rows = query.executeQuery()) {
            if (!rows.next()
                || rows.getInt(6) == 2
                || !java.util.Arrays.equals(
                    externalRecord(rows).descriptor(), reference.descriptor)) {
              throw new IOException("External graph descriptor is not retained");
            }
          }
        }
      }
      try (PreparedStatement retire =
          database.prepareStatement(
              "UPDATE external_values SET state=2 WHERE node_id=? AND generation!=?")) {
        retire.setLong(1, id);
        retire.setLong(2, reference == null ? 0 : reference.owner.valueGeneration());
        retire.executeUpdate();
      }
      if (reference != null) {
        try (PreparedStatement install =
            database.prepareStatement(
                "UPDATE external_values SET state=1 WHERE node_id=? AND generation=?")) {
          install.setLong(1, id);
          install.setLong(2, reference.owner.valueGeneration());
          install.executeUpdate();
        }
      }
      Adjacency next = writeCompletedAdjacency(id, entry, previous.adjacency());
      if (reference == null && codec.ownsValueRecords()) {
        preparedEncoding =
            codec.prepareValue(
                value,
                limits.maxRecordBytes() - 1,
                new ValueRecordOwner(valueOwnerEpoch, id, next.generation()));
      }
      byte[] payload = encodeGraphValue(value, preparedEncoding);
      try (PreparedStatement writeValue =
          database.prepareStatement(
              "INSERT INTO node_values VALUES(?,?,?,?) ON CONFLICT(node_id) DO UPDATE SET"
                  + " generation=excluded.generation,data=excluded.data,checksum=excluded.checksum")) {
        writeValue.setLong(1, id);
        writeValue.setLong(2, next.generation());
        writeValue.setBytes(3, payload);
        writeValue.setBytes(4, payloadChecksum(id, next.generation(), payload));
        writeValue.executeUpdate();
        payloadBytesWritten += payload.length;
      }
      storeAdjacency(id, next);
      store(id, DONE, null, flags, data);
      observePublishedVersions(entry);
      externalCommitHook.accept(ExternalCommitPoint.BEFORE_COMMIT);
      commitAttempted = true;
      database.commit();
      // The checked SQL mutation owns the ticket now. Detach/refcount exactly once before any
      // post-commit observer can fail; only the detached budget callbacks run outside the monitor.
      if (preparedEncoding != null) {
        java.util.Objects.requireNonNull(refunds).add(preparedEncoding.commit());
      }
      if (retired != null) {
        java.util.Objects.requireNonNull(refunds)
            .add(codec.retireValue(retired.owner(), retired.bytes()));
      }
      if (reference instanceof PreparedValue prepared) {
        prepared.installed = true;
      }
      externalCommitHook.accept(ExternalCommitPoint.AFTER_COMMIT);
    } catch (SQLException | IOException | RuntimeException | Error e) {
      primary = e;
      try {
        database.rollback();
        if (!commitAttempted && preparedEncoding != null) {
          java.util.Objects.requireNonNull(refunds).add(preparedEncoding.discard());
        }
      } catch (SQLException | RuntimeException | Error cleanup) {
        if (cleanup != e) {
          e.addSuppressed(cleanup);
        }
      }
      // A thrown commit may already have persisted its bytes. Keep that one charged pending
      // encoding in the codec until terminal command cleanup; rollback is not commit evidence.
      if (e instanceof IllegalStateException && !(e instanceof CapacityException)) {
        poisoned = e;
      }
      throw e;
    } finally {
      try {
        database.setAutoCommit(true);
      } catch (SQLException | RuntimeException | Error cleanup) {
        if (primary == null) {
          throw cleanup;
        }
        if (primary != cleanup) {
          primary.addSuppressed(cleanup);
        }
      }
    }
    if (reference instanceof PreparedValue prepared) {
      prepared.original.graphPublished(entry.getKey(), entry.getVersion());
      externalValues.published(entry.getKey(), prepared.owner, prepared.original);
    }
    drainExternalReleases();
    collectAdjacencyHistory(id);
  }

  private static byte[] payloadChecksum(long id, long generation, byte[] payload) {
    return digest(id, 10, null, 0, longs(generation), payload);
  }

  private static byte[] longs(long... values) {
    ByteBuffer bytes = ByteBuffer.allocate(values.length * Long.BYTES);
    for (long value : values) {
      bytes.putLong(value);
    }
    return bytes.array();
  }

  private static byte[] groupChecksum(long id, long generation, int ordinal, int size) {
    return digest(id, 11, null, 0, longs(generation, ordinal, size));
  }

  private static byte[] directChecksum(
      long id, long generation, int group, int ordinal, byte[] identity, byte[] key) {
    return digest(id, 12, null, 0, longs(generation, group, ordinal), identity, key);
  }

  private static byte[] reverseChecksum(
      long id, long born, long dead, byte[] identity, byte[] key) {
    return digest(id, 13, null, 0, longs(born, dead), identity, key);
  }

  private byte[] readPayload(Row row) throws SQLException, IOException {
    try (PreparedStatement select =
        database.prepareStatement(
            "SELECT generation,length(data),length(checksum),data,checksum,typeof(generation) FROM"
                + " node_values WHERE node_id=?")) {
      select.setLong(1, row.id());
      try (ResultSet result = select.executeQuery()) {
        if (!result.next()
            || !"integer".equals(result.getString(6))
            || result.getLong(1) != row.adjacency().generation()
            || result.getLong(2) <= 0
            || result.getLong(2) > limits.maxRecordBytes()
            || result.getLong(3) != 32) {
          throw new IOException("Missing or invalid graph payload row");
        }
        byte[] payload = result.getBytes(4);
        payloadBytesRead += payload.length;
        if (!MessageDigest.isEqual(
            result.getBytes(5), payloadChecksum(row.id(), row.adjacency().generation(), payload))) {
          throw new IOException("Graph payload checksum mismatch");
        }
        return payload;
      }
    }
  }

  private void storeAdjacency(long id, Adjacency adjacency) throws SQLException {
    try (PreparedStatement update =
        database.prepareStatement("UPDATE nodes SET adjacency=? WHERE id=?")) {
      update.setBytes(1, adjacency.bytes());
      update.setLong(2, id);
      if (update.executeUpdate() != 1) {
        throw new StaleEntryException(id);
      }
    }
  }

  private static long nextRevision(long previous) throws IOException {
    if (previous == Long.MAX_VALUE) {
      throw new IOException("Graph adjacency generation exhausted");
    }
    return previous + 1;
  }

  /** Called only inside the completed-header/value/owner transaction. */
  private Adjacency writeCompletedAdjacency(long id, NativeEntry entry, Adjacency previous)
      throws SQLException, IOException {
    long generation = nextRevision(previous.generation());
    long revision = nextRevision(previous.reverseRevision());
    int groups = 0;
    int directCount = 0;
    long directBytes = 0;
    GroupedDeps deps = GroupedDeps.decompress(entry.getCompressedDirectDepsForDoneEntry());
    try (PreparedStatement groupWrite =
            database.prepareStatement("INSERT INTO dependency_groups VALUES(?,?,?,?,?)");
        PreparedStatement edgeWrite =
            database.prepareStatement("INSERT INTO direct_edges VALUES(?,?,?,?,?,?,?)")) {
      for (List<SkyKey> group : deps) {
        if (group.isEmpty()) {
          throw new IOException("Completed dependency groups must be nonempty");
        }
        groupWrite.setLong(1, id);
        groupWrite.setLong(2, generation);
        groupWrite.setInt(3, groups);
        groupWrite.setInt(4, group.size());
        groupWrite.setBytes(5, groupChecksum(id, generation, groups, group.size()));
        groupWrite.executeUpdate();
        adjacencyRowsWritten++;
        int ordinal = 0;
        for (SkyKey key : group) {
          byte[] identity = keyIdentityBytes(key);
          byte[] full = keyBytes(key);
          edgeWrite.setLong(1, id);
          edgeWrite.setLong(2, generation);
          edgeWrite.setInt(3, groups);
          edgeWrite.setInt(4, ordinal);
          edgeWrite.setBytes(5, identity);
          edgeWrite.setBytes(6, full);
          edgeWrite.setBytes(7, directChecksum(id, generation, groups, ordinal, identity, full));
          edgeWrite.executeUpdate();
          adjacencyRowsWritten++;
          directCount++;
          directBytes += full.length;
          ordinal++;
        }
        groups++;
      }
    }
    // DONE point operations never enter this path. Native dirty reconstruction already owns the
    // complete adjacency; publication replaces it atomically while preserving escaped old views.
    if (previous.reverseCount() != 0) {
      try (AdjacencyCursor cursor = new AdjacencyCursor(newAdjacencyToken(id, previous, true))) {
        while (cursor.hasNext()) {
          Edge edge = cursor.nextEdge();
          retireReverse(id, edge, revision);
        }
      }
    }
    int reverseCount = 0;
    long reverseBytes = 0;
    for (SkyKey parent : entry.getReverseDepsForDoneEntry()) {
      byte[] identity = keyIdentityBytes(parent);
      byte[] full = keyBytes(parent);
      insertReverse(id, revision, identity, full);
      reverseCount++;
      reverseBytes += full.length;
    }
    return new Adjacency(
        generation, groups, directCount, revision, reverseCount, directBytes, reverseBytes);
  }

  private record Edge(long position, int group, int ordinal, byte[] identity, byte[] key) {}

  private void insertReverse(long id, long revision, byte[] identity, byte[] key)
      throws SQLException {
    try (PreparedStatement insert =
        database.prepareStatement("INSERT INTO reverse_edges VALUES(?,?,NULL,?,?,?)")) {
      insert.setLong(1, id);
      insert.setLong(2, revision);
      insert.setBytes(3, identity);
      insert.setBytes(4, key);
      insert.setBytes(5, reverseChecksum(id, revision, 0, identity, key));
      insert.executeUpdate();
      adjacencyRowsWritten++;
    }
  }

  private void retireReverse(long id, Edge edge, long revision) throws SQLException, IOException {
    try (PreparedStatement update =
        database.prepareStatement(
            "UPDATE reverse_edges SET dead=?,checksum=? WHERE node_id=? AND born=?"
                + " AND identity=? AND dead IS NULL")) {
      update.setLong(1, revision);
      update.setBytes(
          2, reverseChecksum(id, edge.position(), revision, edge.identity(), edge.key()));
      update.setLong(3, id);
      update.setLong(4, edge.position());
      update.setBytes(5, edge.identity());
      if (update.executeUpdate() != 1) {
        throw new IOException("Missing live reverse dependency");
      }
      adjacencyRowsWritten++;
    }
  }

  private void mutateDoneReverse(
      Row row, Collection<SkyKey> parents, boolean add, boolean tolerateAbsent)
      throws SQLException, IOException {
    Adjacency before = row.adjacency();
    long revision = nextRevision(before.reverseRevision());
    int count = before.reverseCount();
    long bytes = before.reverseKeyBytes();
    database.setAutoCommit(false);
    try {
      for (SkyKey parent : parents) {
        byte[] identity = keyIdentityBytes(parent);
        Edge existing = null;
        try (PreparedStatement query =
            database.prepareStatement(
                "SELECT"
                    + " born,dead,length(identity),length(key),length(checksum),identity,key,checksum,typeof(born),typeof(dead)"
                    + " FROM reverse_edges WHERE node_id=? AND identity=? AND dead IS NULL")) {
          query.setLong(1, row.id());
          query.setBytes(2, identity);
          try (ResultSet result = query.executeQuery()) {
            if (result.next()) {
              existing = reverseEdge(row.id(), result);
              adjacencyRowsRead++;
              if (existing.position() > before.reverseRevision()) {
                throw new IOException("Reverse edge newer than its completed header");
              }
            }
          }
        }
        if (add) {
          if (existing != null) {
            throw new IllegalStateException("Duplicate reverse dependency: " + parent);
          }
          byte[] full = keyBytes(parent);
          checkCapacity(
              "reverse dependency slots", (long) count + 1, growthLimits.reverseDepSlots());
          checkCapacity("reverse operations", 1, growthLimits.reverseOperationSlots());
          checkCapacity(
              "edge key bytes",
              before.directKeyBytes() + bytes + full.length,
              growthLimits.edgeKeyBytes());
          insertReverse(row.id(), revision, identity, full);
          count++;
          bytes += full.length;
        } else if (existing != null) {
          checkCapacity("reverse operations", 1, growthLimits.reverseOperationSlots());
          retireReverse(row.id(), existing, revision);
          count--;
          bytes -= existing.key().length;
        } else if (!tolerateAbsent) {
          throw new IllegalStateException("Missing reverse dependency: " + parent);
        }
      }
      if (count < 0 || bytes < 0) {
        throw new IOException("Invalid reverse adjacency accounting");
      }
      storeAdjacency(
          row.id(),
          new Adjacency(
              before.generation(),
              before.groups(),
              before.directCount(),
              revision,
              count,
              before.directKeyBytes(),
              bytes));
      store(row.id(), row.state(), row.dirtyType(), row.flags(), row.data());
      database.commit();
      recordsWritten++;
    } catch (SQLException | IOException | RuntimeException e) {
      database.rollback();
      // Keep the native graph's fail-closed consistency contract. Capacity rejection is safe to
      // retry after rollback; a missing/duplicate reverse dependency is a consistency violation.
      if (e instanceof IllegalStateException && !(e instanceof CapacityException)) {
        poisoned = e;
      }
      throw e;
    } finally {
      database.setAutoCommit(true);
    }
    collectAdjacencyHistory(row.id());
  }

  private Edge reverseEdge(long id, ResultSet row) throws SQLException, IOException {
    long born = row.getLong(1);
    long dead = row.getLong(2);
    boolean live = row.wasNull();
    if (!"integer".equals(row.getString(9))
        || born <= 0
        || !(live ? "null" : "integer").equals(row.getString(10))
        || (!live && dead <= born)) {
      throw new IOException("Invalid reverse dependency revision");
    }
    checkEdgeLengths(row.getLong(3), row.getLong(4), row.getLong(5));
    byte[] identity = row.getBytes(6);
    byte[] key = row.getBytes(7);
    if (!MessageDigest.isEqual(
        row.getBytes(8), reverseChecksum(id, born, live ? 0 : dead, identity, key))) {
      throw new IOException("Reverse dependency checksum mismatch");
    }
    return new Edge(born, -1, -1, identity, key);
  }

  private void checkEdgeLengths(long identity, long key, long checksum) throws IOException {
    if (identity <= 0
        || identity > limits.maxKeyBytes()
        || key < 0
        || key > limits.maxKeyBytes()
        || checksum != 32) {
      throw new IOException("Invalid encoded dependency row length");
    }
  }

  private static final class AdjacencyToken {
    final long tokenId;
    final long nodeId;
    final Adjacency adjacency;
    final boolean reverse;
    final boolean invalidation;

    AdjacencyToken(
        long tokenId, long nodeId, Adjacency adjacency, boolean reverse, boolean invalidation) {
      this.tokenId = tokenId;
      this.nodeId = nodeId;
      this.adjacency = adjacency;
      this.reverse = reverse;
      this.invalidation = invalidation;
    }
  }

  private static final class AdjacencyReference extends WeakReference<AdjacencyToken> {
    final long tokenId;
    final long nodeId;
    final Adjacency adjacency;
    final boolean reverse;
    final long charge;
    long pageBytes;

    AdjacencyReference(AdjacencyToken token, ReferenceQueue<AdjacencyToken> queue, long charge) {
      super(token, queue);
      tokenId = token.tokenId;
      nodeId = token.nodeId;
      adjacency = token.adjacency;
      reverse = token.reverse;
      this.charge = charge;
    }
  }

  private AdjacencyToken newAdjacencyToken(long id, Adjacency adjacency, boolean reverse) {
    return newAdjacencyToken(id, adjacency, reverse, false);
  }

  private AdjacencyToken newAdjacencyToken(
      long id, Adjacency adjacency, boolean reverse, boolean invalidation) {
    // Includes the last canonical cursor key after a page has been consumed and released.
    long charge = ADJACENCY_VIEW_BYTES + limits.maxKeyBytes();
    reserve(charge);
    AdjacencyToken token =
        new AdjacencyToken(++nextAdjacencyView, id, adjacency, reverse, invalidation);
    adjacencyViews.put(token.tokenId, new AdjacencyReference(token, adjacencyQueue, charge));
    return token;
  }

  private void releaseAdjacencyToken(AdjacencyToken token) throws SQLException {
    AdjacencyReference reference = adjacencyViews.remove(token.tokenId);
    if (reference != null) {
      reservedBytes -= reference.charge + reference.pageBytes;
      collectAdjacencyHistory(reference.nodeId);
    }
  }

  private void drainAdjacencyViews() throws SQLException {
    AdjacencyReference reference;
    while ((reference = (AdjacencyReference) adjacencyQueue.poll()) != null) {
      if (adjacencyViews.remove(reference.tokenId, reference)) {
        reservedBytes -= reference.charge + reference.pageBytes;
        collectAdjacencyHistory(reference.nodeId);
      }
    }
  }

  /** No JDBC cursor or transaction outlives a single page read. */
  private Collection<SkyKey> adjacencyView(Row row, boolean reverse) {
    return adjacencyView(row, reverse, false);
  }

  private Collection<SkyKey> adjacencyView(Row row, boolean reverse, boolean invalidation) {
    AdjacencyToken token = newAdjacencyToken(row.id(), row.adjacency(), reverse, invalidation);
    return Collections.unmodifiableCollection(
        new AbstractCollection<>() {
          @Override
          public int size() {
            synchronized (DiskBackedProcessableGraph.this) {
              checkOpen();
              return token.reverse ? token.adjacency.reverseCount() : token.adjacency.directCount();
            }
          }

          @Override
          public Iterator<SkyKey> iterator() {
            synchronized (DiskBackedProcessableGraph.this) {
              checkOpen();
              try {
                return new AdjacencyCursor(
                    newAdjacencyToken(
                        token.nodeId, token.adjacency, token.reverse, token.invalidation));
              } catch (RuntimeException | Error e) {
                if (token.invalidation) {
                  poisoned = e;
                }
                throw e;
              }
            }
          }
        });
  }

  private int adjacencyPageBytes() {
    return (int)
        Math.max(2L * limits.maxKeyBytes() + 128, Math.min(65536, limits.maxRecordBytes()));
  }

  /** Rows are independently checksummed. Integrity is verified on consumption, including EOF. */
  private final class AdjacencyCursor implements Iterator<SkyKey>, AutoCloseable {
    private final AdjacencyToken token;
    private List<Edge> page = List.of();
    private int offset;
    private boolean ended;
    private long reverseAfter;
    private byte[] reverseIdentityAfter = new byte[0];
    private int group;
    private int groupSize;
    private int ordinal;
    private int consumed;
    private long consumedKeyBytes;

    AdjacencyCursor(AdjacencyToken token) {
      this.token = token;
    }

    private void releasePage() {
      AdjacencyReference reference = adjacencyViews.get(token.tokenId);
      if (reference != null) {
        reservedBytes -= reference.pageBytes;
        reference.pageBytes = 0;
      }
      page = List.of();
      offset = 0;
    }

    private void admitRow(int bytes) {
      reserve(bytes);
      adjacencyViews.get(token.tokenId).pageBytes += bytes;
    }

    @Override
    public boolean hasNext() {
      synchronized (DiskBackedProcessableGraph.this) {
        checkOpen();
        if (offset < page.size()) {
          return true;
        }
        if (ended) {
          return false;
        }
        releasePage();
        try {
          if (token.reverse) {
            readReversePage();
          } else {
            readDirectPage();
          }
          return offset < page.size();
        } catch (SQLException | IOException e) {
          releasePage();
          throw failure(e);
        } catch (RuntimeException | Error e) {
          releasePage();
          if (token.invalidation) {
            // This cursor may already have exposed a dirty child but not all of its parents.
            // A partially propagated invalidation must never acquire a clean shutdown marker.
            poisoned = e;
          }
          throw e;
        }
      }
    }

    private void finish() throws IOException {
      int expected = token.reverse ? token.adjacency.reverseCount() : token.adjacency.directCount();
      long expectedBytes =
          token.reverse ? token.adjacency.reverseKeyBytes() : token.adjacency.directKeyBytes();
      if (consumed != expected || consumedKeyBytes != expectedBytes) {
        throw new IOException("Dependency terminal count/byte mismatch");
      }
      ended = true;
    }

    private void readReversePage() throws SQLException, IOException {
      ArrayList<Edge> next = new ArrayList<>();
      int bytes = 0;
      try (PreparedStatement select =
          database.prepareStatement(
              "SELECT"
                  + " born,dead,length(identity),length(key),length(checksum),identity,key,checksum,typeof(born),typeof(dead)"
                  + " FROM reverse_edges WHERE node_id=? AND born<=? AND (dead IS NULL OR dead>?)"
                  + " AND (born,identity)>(?,?) ORDER BY born,identity LIMIT ?")) {
        select.setLong(1, token.nodeId);
        select.setLong(2, token.adjacency.reverseRevision());
        select.setLong(3, token.adjacency.reverseRevision());
        // First page has a zero sentinel; valid revisions are strictly positive. A malformed
        // hidden revision is detected by the independently checksummed header's terminal count.
        select.setLong(4, reverseAfter);
        select.setBytes(5, reverseIdentityAfter);
        select.setInt(6, ADJACENCY_PAGE_ROWS);
        try (ResultSet rows = select.executeQuery()) {
          while (rows.next()) {
            checkEdgeLengths(rows.getLong(3), rows.getLong(4), rows.getLong(5));
            int charge = Math.toIntExact(rows.getLong(3) + rows.getLong(4) + 96);
            if (!next.isEmpty() && charge > adjacencyPageBytes() - bytes) {
              break;
            }
            admitRow(charge);
            Edge edge = reverseEdge(token.nodeId, rows);
            adjacencyRowsRead++;
            next.add(edge);
            bytes += charge;
          }
        }
      }
      if (next.isEmpty()) {
        finish();
      } else {
        page = next;
        peakAdjacencyPageRows = Math.max(peakAdjacencyPageRows, next.size());
        peakAdjacencyPageBytes = Math.max(peakAdjacencyPageBytes, bytes);
      }
    }

    private void readDirectPage() throws SQLException, IOException {
      if (groupSize == 0) {
        if (group == token.adjacency.groups()) {
          // Includes missing/extra groups and misplaced edges not selected by a valid group.
          try (PreparedStatement select =
              database.prepareStatement(
                  "SELECT (SELECT count(*) FROM dependency_groups WHERE node_id=? AND"
                      + " generation=?), (SELECT count(*) FROM direct_edges WHERE node_id=? AND"
                      + " generation=?)")) {
            select.setLong(1, token.nodeId);
            select.setLong(2, token.adjacency.generation());
            select.setLong(3, token.nodeId);
            select.setLong(4, token.adjacency.generation());
            try (ResultSet result = select.executeQuery()) {
              if (!result.next()
                  || result.getLong(1) != token.adjacency.groups()
                  || result.getLong(2) != token.adjacency.directCount()) {
                throw new IOException("Dependency group/edge terminal count mismatch");
              }
            }
          }
          finish();
          return;
        }
        groupSize = readGroupSize(token.nodeId, token.adjacency, group);
        ordinal = 0;
      }
      ArrayList<Edge> next = new ArrayList<>();
      int bytes = 0;
      try (PreparedStatement select =
          database.prepareStatement(
              "SELECT ordinal,length(identity),length(key),length(checksum),identity,key,checksum,"
                  + "typeof(ordinal) FROM direct_edges WHERE node_id=? AND generation=?"
                  + " AND group_ordinal=? AND ordinal>=? ORDER BY ordinal LIMIT ?")) {
        select.setLong(1, token.nodeId);
        select.setLong(2, token.adjacency.generation());
        select.setInt(3, group);
        select.setInt(4, ordinal);
        select.setInt(5, ADJACENCY_PAGE_ROWS);
        try (ResultSet rows = select.executeQuery()) {
          while (rows.next()) {
            long storedOrdinal = rows.getLong(1);
            if (!"integer".equals(rows.getString(8))
                || storedOrdinal != ordinal + next.size()
                || storedOrdinal >= groupSize) {
              throw new IOException("Dependency ordinal discontinuity");
            }
            checkEdgeLengths(rows.getLong(2), rows.getLong(3), rows.getLong(4));
            int charge = Math.toIntExact(rows.getLong(2) + rows.getLong(3) + 96);
            if (!next.isEmpty() && charge > adjacencyPageBytes() - bytes) {
              break;
            }
            admitRow(charge);
            byte[] identity = rows.getBytes(5);
            byte[] key = rows.getBytes(6);
            if (!MessageDigest.isEqual(
                rows.getBytes(7),
                directChecksum(
                    token.nodeId,
                    token.adjacency.generation(),
                    group,
                    (int) storedOrdinal,
                    identity,
                    key))) {
              throw new IOException("Direct dependency checksum mismatch");
            }
            adjacencyRowsRead++;
            next.add(new Edge(0, group, (int) storedOrdinal, identity, key));
            bytes += charge;
          }
        }
      }
      if (next.isEmpty()) {
        throw new IOException("Missing direct dependency row");
      }
      page = next;
      peakAdjacencyPageRows = Math.max(peakAdjacencyPageRows, next.size());
      peakAdjacencyPageBytes = Math.max(peakAdjacencyPageBytes, bytes);
    }

    Edge nextEdge() {
      synchronized (DiskBackedProcessableGraph.this) {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        Edge edge = page.get(offset++);
        consumed++;
        consumedKeyBytes += edge.key().length;
        if (token.reverse) {
          reverseAfter = edge.position();
          reverseIdentityAfter = edge.identity();
        } else if (++ordinal == groupSize) {
          group++;
          groupSize = 0;
        }
        return edge;
      }
    }

    @Override
    public SkyKey next() {
      synchronized (DiskBackedProcessableGraph.this) {
        Edge edge = nextEdge();
        try {
          return decodeEdgeKey(edge);
        } catch (IOException e) {
          throw failure(e);
        } catch (RuntimeException | Error e) {
          if (token.invalidation) {
            poisoned = e;
          }
          throw e;
        }
      }
    }

    @Override
    public void close() throws SQLException {
      releasePage();
      releaseAdjacencyToken(token);
    }
  }

  private SkyKey decodeEdgeKey(Edge edge) throws IOException {
    SkyKey key = codec.decodeKey(edge.key());
    if (!java.util.Arrays.equals(keyIdentityBytes(key), edge.identity())) {
      throw new IOException("Dependency canonical identity mismatch");
    }
    return key;
  }

  private int readGroupSize(long id, Adjacency adjacency, int group)
      throws SQLException, IOException {
    try (PreparedStatement select =
        database.prepareStatement(
            "SELECT size,length(checksum),checksum,typeof(size),typeof(ordinal)"
                + " FROM dependency_groups WHERE node_id=? AND generation=? AND ordinal=?")) {
      select.setLong(1, id);
      select.setLong(2, adjacency.generation());
      select.setInt(3, group);
      try (ResultSet result = select.executeQuery()) {
        if (!result.next()
            || !"integer".equals(result.getString(4))
            || !"integer".equals(result.getString(5))
            || result.getLong(1) <= 0
            || result.getLong(1) > adjacency.directCount()
            || result.getLong(2) != 32) {
          throw new IOException("Missing or invalid dependency group");
        }
        int size = result.getInt(1);
        if (!MessageDigest.isEqual(
            result.getBytes(3), groupChecksum(id, adjacency.generation(), group, size))) {
          throw new IOException("Dependency group checksum mismatch");
        }
        adjacencyRowsRead++;
        return size;
      }
    }
  }

  private GroupedDeps readDirectDeps(Row row) throws SQLException, IOException {
    checkCapacity("dependency groups", row.adjacency().groups(), growthLimits.dependencyGroups());
    checkCapacity(
        "direct dependency slots", row.adjacency().directCount(), growthLimits.directDepSlots());
    checkCapacity("edge key bytes", row.adjacency().directKeyBytes(), growthLimits.edgeKeyBytes());
    GroupedDeps result = new GroupedDeps();
    try (AdjacencyCursor cursor =
        new AdjacencyCursor(newAdjacencyToken(row.id(), row.adjacency(), false))) {
      ArrayList<SkyKey> group = new ArrayList<>();
      int ordinal = 0;
      while (cursor.hasNext()) {
        Edge edge = cursor.nextEdge();
        if (edge.group() != ordinal) {
          result.appendGroup(group);
          group = new ArrayList<>();
          ordinal = edge.group();
        }
        group.add(decodeEdgeKey(edge));
      }
      if (!group.isEmpty()) {
        result.appendGroup(group);
      }
    }
    return result;
  }

  private List<SkyKey> readReverseDeps(Row row) throws SQLException, IOException {
    checkCapacity(
        "reverse dependency slots", row.adjacency().reverseCount(), growthLimits.reverseDepSlots());
    checkCapacity("edge key bytes", row.adjacency().reverseKeyBytes(), growthLimits.edgeKeyBytes());
    List<SkyKey> result = new ArrayList<>();
    try (AdjacencyCursor cursor =
        new AdjacencyCursor(newAdjacencyToken(row.id(), row.adjacency(), true))) {
      while (cursor.hasNext()) {
        result.add(cursor.next());
      }
    }
    return result;
  }

  /** Reclaims only history older than all escaped snapshots. No payload is fetched. */
  private void collectAdjacencyHistory(long id) throws SQLException {
    long generation = Long.MAX_VALUE;
    long revision = Long.MAX_VALUE;
    boolean live = false;
    try (PreparedStatement select =
        database.prepareStatement("SELECT length(adjacency),adjacency FROM nodes WHERE id=?")) {
      select.setLong(1, id);
      try (ResultSet result = select.executeQuery()) {
        if (result.next()) {
          live = true;
          // Fixed-size metadata was validated by the owning operation. Do not decode keys/values.
          if (result.getLong(1) > 44) {
            throw new SQLException("Invalid graph adjacency header length during reclamation");
          }
          byte[] bytes = result.getBytes(2);
          if (bytes != null && bytes.length == 44) {
            ByteBuffer input = ByteBuffer.wrap(bytes);
            generation = input.getLong();
            input.position(16);
            revision = input.getLong();
          }
        }
      }
    }
    boolean directPinned = false;
    boolean reversePinned = false;
    for (AdjacencyReference reference : adjacencyViews.values()) {
      if (reference.nodeId == id) {
        if (reference.reverse) {
          reversePinned = true;
          revision = Math.min(revision, reference.adjacency.reverseRevision());
        } else {
          directPinned = true;
          generation = Math.min(generation, reference.adjacency.generation());
        }
      }
    }
    for (String table : List.of("direct_edges", "dependency_groups")) {
      try (PreparedStatement delete =
          database.prepareStatement(
              "DELETE FROM "
                  + table
                  + " WHERE node_id=? AND "
                  + (!directPinned && !live ? "1=1" : "generation<?"))) {
        delete.setLong(1, id);
        if (directPinned || live) {
          delete.setLong(2, generation);
        }
        adjacencyRowsWritten += delete.executeUpdate();
      }
    }
    try (PreparedStatement delete =
        database.prepareStatement(
            "DELETE FROM reverse_edges WHERE node_id=? AND "
                + (!live && !reversePinned ? "1=1" : "dead IS NOT NULL AND dead<=?"))) {
      delete.setLong(1, id);
      if (live || reversePinned) {
        delete.setLong(2, revision);
      }
      adjacencyRowsWritten += delete.executeUpdate();
    }
  }

  private static byte[] digest(
      long id, int state, @Nullable String dirtyType, int flags, byte[]... fields) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(
          ByteBuffer.allocate(Long.BYTES + 2 * Integer.BYTES)
              .putLong(id)
              .putInt(state)
              .putInt(flags)
              .array());
      digestField(
          digest, dirtyType == null ? new byte[0] : dirtyType.getBytes(StandardCharsets.UTF_8));
      for (byte[] field : fields) {
        digestField(digest, field);
      }
      return digest.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError("JDK must support SHA-256", e);
    }
  }

  private static void digestField(MessageDigest digest, byte[] bytes) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
    digest.update(bytes);
  }

  private Object invoke(long id, SkyKey key, Method method, Object[] arguments) throws Throwable {
    List<Runnable> refunds = codec.ownsValueRecords() ? new ArrayList<>(2) : null;
    Throwable primary = null;
    try {
      synchronized (this) {
        return invokeLocked(id, key, method, arguments, refunds);
      }
    } catch (Throwable failure) {
      primary = failure;
      throw failure;
    } finally {
      runValueRefunds(refunds, primary);
    }
  }

  private Object invokeLocked(
      long id, SkyKey key, Method method, Object[] arguments, @Nullable List<Runnable> refunds)
      throws Throwable {
    checkOpen();
    // One reconstruction/encoding buffer reservation at a time, because calls are serialized.
    long operationCharge = (codec.ownsValueRecords() ? 5L : 3L) * limits.maxRecordBytes();
    reserve(operationCharge);
    boolean acquiredActive = false;
    boolean invocationStarted = false;
    try {
      Row row = row(id);
      NativeEntry entry = active.get(id);
      if (entry == null) {
        Object metadataResult = metadataOperation(row, key, method.getName(), arguments);
        if (metadataResult != NATIVE_OPERATION) {
          return metadataResult;
        }
        if (row.state() != DONE
            && !(row.state() == DIRTY
                && (method.getName().equals("markDirty") || isIdleRead(method.getName())))) {
          checkCapacity("active delegates", active.size() + 1L, growthLimits.activeDelegates());
        }
        // Reserve before decoding, even when this call will only inspect a DONE record.
        reserve(activeCharge());
        acquiredActive = true;
        entry = row.data() == null ? new NativeEntry(key) : decode(key, row);
        if (row.state() == DIRTY) {
          entry.markDirty(NodeEntry.DirtyType.valueOf(row.dirtyType()));
        } else if (row.state() == ACTIVE) {
          throw new IOException("Missing native active state for node " + id);
        }
      }
      Object result;
      if (method.getName().equals("setValue")
          && ValueWithMetadata.justValue((SkyValue) arguments[0]) instanceof SkyValueReference) {
        // Only a prepared descriptor may cross publication. Native acknowledgement is deferred.
        if (!(arguments[0] instanceof PreparedValue prepared)
            || prepared.graphOwner != this
            || prepared.owner.nodeIncarnation() != id
            || prepared.discarded
            || prepared.installed
            || !prepared.key.equals(key)
            || !currentPreparation(prepared.owner)) {
          throw new IOException("Unprepared or stale external graph value");
        }
      }
      admitGrowth(entry, method.getName(), arguments);
      long retiredKeyBytes = 0;
      int groupsBeforeRetirement = 0;
      if (method.getName().equals("retireInvocationDependencies")) {
        GroupedDeps deps = entry.getTemporaryDirectDeps();
        groupsBeforeRetirement = deps.numGroups();
        for (SkyKey child : (Set<SkyKey>) arguments[0]) {
          // Equal keys can have different diagnostic bytes. Refund the admitted representative,
          // while leaving missing-child rejection to native retirement before any credit returns.
          SkyKey admitted =
              deps instanceof GroupedDeps.Invocation invocation
                  ? invocation.storedKey(child)
                  : null;
          retiredKeyBytes += keyBytes(admitted == null ? child : admitted).length;
        }
      }
      try {
        invocationStarted = true;
        result = method.invoke(entry, arguments);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
      if (method.getName().equals("retireInvocationDependencies")) {
        // Native retirement has now validated the invocation and freed the removed members and
        // empty groups. Ordinary removals retain their conservative cumulative charges.
        entry.admittedDirectDeps -= ((Set<?>) arguments[0]).size();
        entry.admittedGroups -= groupsBeforeRetirement - entry.getTemporaryDirectDeps().numGroups();
        entry.admittedDirectEdgeKeyBytes -= retiredKeyBytes;
        entry.admittedEdgeKeyBytes -= retiredKeyBytes;
      }
      if (method.getName().equals("getTemporaryDirectDeps")) {
        if (key instanceof InvocationControllerKey) {
          // Reads must not copy an ever-growing semantic prefix on every partial activation.
          // The view owns no native delegate, rejects a retired generation, and cannot mutate
          // storage or bypass reservations. Individual groups are copied only when requested.
          WeakReference<NativeEntry> expected = new WeakReference<>(entry);
          result =
              GroupedDeps.readOnlyView(
                  this,
                  () -> {
                    checkOpen();
                    NativeEntry current = active.get(id);
                    if (current == null || current != expected.get()) {
                      throw new StaleEntryException(id);
                    }
                    return current.getTemporaryDirectDeps();
                  });
        } else {
          GroupedDeps source = (GroupedDeps) result;
          GroupedDeps snapshot =
              key.skipsBatchPrefetch() ? new GroupedDeps.WithHashSet() : new GroupedDeps();
          for (List<SkyKey> group : source) {
            snapshot.appendGroup(group);
          }
          result = snapshot;
        }
      }
      if (entry.isDone()) {
        if (row.state() != DONE || changesDoneRecord(method.getName(), arguments)) {
          byte[] encoded = encode(entry);
          SkyValue completed = entry.getValueMaybeWithMetadataNonBlocking();
          int flags =
              (ValueWithMetadata.justValue(completed) == null ? 0 : HAS_VALUE)
                  | (ValueWithMetadata.getMaybeErrorInfo(completed) == null ? 0 : HAS_ERROR);
          storeCompleted(id, entry, flags, encoded, refunds);
          recordsWritten++;
        }
        if (active.remove(id) != null) {
          reservedBytes -= activeCharge();
        }
      } else if (method.getName().equals("markDirty") && row.state() != ACTIVE) {
        // Unscheduled dirty closure stays on disk, without one active delegate per invalidated
        // node.
        NodeEntry.DirtyType requested = (NodeEntry.DirtyType) arguments[0];
        String kind =
            entry.isChanged()
                ? NodeEntry.DirtyType.CHANGE.name()
                : NodeEntry.DirtyType.DIRTY.name();
        if (requested == NodeEntry.DirtyType.REWIND && row.state() == DONE) {
          kind = requested.name();
        }
        store(id, DIRTY, kind, row.flags(), row.data());
      } else if (row.state() == DIRTY && isIdleRead(method.getName())) {
        // The immutable old record and dirty flag already contain the complete idle state.
      } else {
        if (acquiredActive) {
          active.put(id, entry);
          peakActiveDelegates = Math.max(peakActiveDelegates, active.size());
          acquiredActive = false; // Transfer reservation to the registry.
        }
        store(id, ACTIVE, row.dirtyType(), row.flags(), row.data());
      }
      return result;
    } catch (SQLException | IOException e) {
      throw failure(e);
    } catch (RuntimeException | Error e) {
      if (invocationStarted) {
        // A native mutation or subsequent consolidation may have only partly completed. Never
        // certify that generation as clean merely because its old disk record remains readable.
        poisoned = e;
      }
      throw e;
    } finally {
      if (acquiredActive) {
        reservedBytes -= activeCharge();
      }
      reservedBytes -= operationCharge;
    }
  }

  private void checkCapacity(String component, long requested, long maximum) {
    if (requested > maximum) {
      capacityRejections++;
      throw new CapacityException(
          "Native graph " + component + " limit exceeded: " + requested + " > " + maximum);
    }
  }

  /** Checks all proposed growth before changing counters or calling a native mutation. */
  @SuppressWarnings("unchecked")
  private void admitGrowth(NativeEntry entry, String method, Object[] arguments)
      throws IOException {
    Iterable<? extends SkyKey> keys = List.of();
    long direct = 0;
    long groups = 0;
    long reverse = 0;
    long reverseOperations = 0;
    switch (method) {
      case "addSingletonTemporaryDirectDep":
        keys = List.of((SkyKey) arguments[0]);
        direct = 1;
        groups = 1;
        break;
      case "addTemporaryDirectDepGroup":
        keys = (List<SkyKey>) arguments[0];
        direct = ((List<?>) arguments[0]).size();
        groups = direct == 0 ? 0 : 1;
        break;
      case "addTemporaryDirectDepsInGroups":
        keys = (Set<SkyKey>) arguments[0];
        direct = ((Set<?>) arguments[0]).size();
        groups = ((List<?>) arguments[1]).size();
        break;
      case "addReverseDepAndCheckIfDone":
        if (arguments[0] != null) {
          keys = List.of((SkyKey) arguments[0]);
          reverse = 1;
          // Reserve the possible pending operation even when native DONE registration can
          // directly append to its consolidated representation.
          reverseOperations = 1;
        }
        break;
      case "checkIfDoneForDirtyReverseDep", "removeReverseDep":
        if (method.equals("checkIfDoneForDirtyReverseDep") && entry.isDone()) {
          return;
        }
        // The native CHECK and REMOVE each append a pending reverse operation.
        keys = List.of((SkyKey) arguments[0]);
        reverseOperations = 1;
        break;
      default:
        return;
    }
    checkCapacity(
        "direct dependency slots",
        entry.admittedDirectDeps + direct,
        growthLimits.directDepSlots());
    checkCapacity(
        "dependency groups", entry.admittedGroups + groups, growthLimits.dependencyGroups());
    checkCapacity(
        "reverse dependency slots",
        entry.admittedReverseDeps + reverse,
        growthLimits.reverseDepSlots());
    checkCapacity(
        "reverse operations",
        entry.admittedReverseOperations + reverseOperations,
        growthLimits.reverseOperationSlots());
    long keyBytes = entry.admittedEdgeKeyBytes;
    long directKeyBytes = entry.admittedDirectEdgeKeyBytes;
    for (SkyKey key : keys) {
      int encodedLength = keyBytes(key).length;
      keyBytes += encodedLength;
      if (direct != 0) {
        directKeyBytes += encodedLength;
      }
      checkCapacity("edge key bytes", keyBytes, growthLimits.edgeKeyBytes());
    }
    entry.admittedDirectDeps += direct;
    entry.admittedGroups += groups;
    entry.admittedReverseDeps += reverse;
    entry.admittedReverseOperations += reverseOperations;
    entry.admittedEdgeKeyBytes = keyBytes;
    entry.admittedDirectEdgeKeyBytes = directKeyBytes;
  }

  private static boolean changesDoneRecord(String method, Object[] arguments) {
    return switch (method) {
      case "addReverseDepAndCheckIfDone" -> arguments[0] != null;
      case "removeReverseDep",
          "removeReverseDepsFromDoneEntryDueToDeletion",
          "setValue",
          "markClean" ->
          true;
      default -> false;
    };
  }

  /** Closed-form operations on persisted DONE/unscheduled DIRTY metadata never decode a payload. */
  private Object metadataOperation(Row row, SkyKey nodeKey, String method, Object[] arguments)
      throws IOException, SQLException {
    if (row.state() == ACTIVE) {
      return NATIVE_OPERATION;
    }
    switch (method) {
      case "addReverseDepAndCheckIfDone":
        if (row.state() == DONE) {
          if (arguments[0] != null) {
            mutateDoneReverse(row, List.of((SkyKey) arguments[0]), true, false);
          }
          return NodeEntry.DependencyState.DONE;
        }
        break;
      case "checkIfDoneForDirtyReverseDep":
        if (row.state() == DONE) {
          return NodeEntry.DependencyState.DONE;
        }
        break;
      case "removeReverseDep":
        if (row.state() == DONE) {
          mutateDoneReverse(row, List.of((SkyKey) arguments[0]), false, false);
          return null;
        }
        break;
      case "removeReverseDepsFromDoneEntryDueToDeletion":
        if (row.state() == DONE) {
          mutateDoneReverse(row, (Collection<SkyKey>) arguments[0], false, true);
          return null;
        }
        break;
      case "isDone":
        return row.state() == DONE;
      case "isDirty":
        return row.state() != DONE;
      case "isChanged":
        return row.state() == DIRTY && !NodeEntry.DirtyType.DIRTY.name().equals(row.dirtyType());
      case "getLifecycleState":
        return lifecycle(row);
      case "getMaxTransitiveSourceVersion":
        return null; // IncrementalInMemoryNodeEntry uses graph versions in this backend.
      case "getVersion":
        if (row.data() == null) {
          return Version.minimal();
        }
        try (DataInputStream input = recordInput(row.data())) {
          return codec.decodeVersion(readField(input));
        }
      case "getChangePruningMetadata":
        if (row.state() != DIRTY || !NodeEntry.DirtyType.DIRTY.name().equals(row.dirtyType())) {
          return null;
        }
        try (DataInputStream input = recordInput(row.data())) {
          skipField(input); // last changed version
          Version lastEvaluated = codec.decodeVersion(readField(input));
          return new InMemoryNodeEntry.ChangePruningMetadata(
              adjacencyView(row, false), lastEvaluated);
        }
      case "getValueMaybeWithMetadata", "getValueMaybeWithMetadataNonBlocking":
        if (row.state() != DONE) {
          return null;
        }
        return decodeGraphValue(row.id(), nodeKey, readPayload(row));
      case "toValueNonBlocking":
        return row.data() == null
            ? null
            : ValueWithMetadata.justValue(decodeGraphValue(row.id(), nodeKey, readPayload(row)));
      case "getErrorInfo":
        if (row.state() == DONE && (row.flags() & HAS_ERROR) == 0) {
          return null;
        }
        break;
      case "getDirectDeps":
        if (row.state() == DONE) {
          return adjacencyView(row, false);
        }
        break;
      case "getCompressedDirectDepsForDoneEntry":
        if (row.state() == DONE) {
          return readDirectDeps(row).compress();
        }
        break;
      case "hasAtLeastOneDep":
        if (row.state() == DONE) {
          return row.adjacency().directCount() != 0;
        }
        break;
      case "noDepsLastBuild":
        if (row.state() == DIRTY) {
          return row.adjacency().directCount() == 0;
        }
        break;
      case "getReverseDepsForDoneEntry":
        if (row.state() == DONE) {
          return adjacencyView(row, true);
        }
        break;
      case "getAllReverseDepsForNodeBeingDeleted":
        return row.data() == null ? List.of() : adjacencyView(row, true);
      case "getAllDirectDepsForIncompleteNode":
        if (row.state() != DONE) {
          return row.data() == null
              ? ImmutableSet.of()
              : ImmutableSet.copyOf(readDirectDeps(row).getAllElementsAsIterable());
        }
        break;
      case "markDirty":
        NodeEntry.DirtyType requested = (NodeEntry.DirtyType) arguments[0];
        if (row.state() == DONE) {
          if (requested == NodeEntry.DirtyType.REWIND && (row.flags() & HAS_ERROR) != 0) {
            return NATIVE_OPERATION; // Preserve native error-specific rewind reporting.
          }
          if (requested == NodeEntry.DirtyType.DIRTY && row.adjacency().directCount() == 0) {
            throw new IllegalStateException("A dependency-free node cannot be marked DIRTY");
          }
          // Admit the escaping invalidation snapshot before changing persisted state. A capacity
          // rejection must not leave a dirty child whose caller never received its parent set.
          Collection<SkyKey> reverse =
              requested == NodeEntry.DirtyType.REWIND ? null : adjacencyView(row, true, true);
          store(row.id(), DIRTY, requested.name(), row.flags(), row.data());
          return requested == NodeEntry.DirtyType.REWIND
              ? NodeEntry.MarkedDirtyResult.forRewinding()
              : NodeEntry.MarkedDirtyResult.withReverseDeps(reverse);
        }
        if (row.state() == DIRTY) {
          boolean changed = !NodeEntry.DirtyType.DIRTY.name().equals(row.dirtyType());
          if (requested == NodeEntry.DirtyType.CHANGE) {
            if (changed) {
              throw new IllegalStateException("Cannot mark node changed twice");
            }
            store(row.id(), DIRTY, requested.name(), row.flags(), row.data());
          } else if (requested == NodeEntry.DirtyType.DIRTY && !changed) {
            throw new IllegalStateException("Cannot mark node dirty twice");
          }
          return null;
        }
        break;
      case "tryPromoteDirtyToChanged":
        NodeEntry.LifecycleState state = lifecycle(row);
        if (state == NodeEntry.LifecycleState.CHECK_DEPENDENCIES) {
          store(row.id(), DIRTY, NodeEntry.DirtyType.CHANGE.name(), row.flags(), row.data());
        }
        return state;
      default:
        break;
    }
    return NATIVE_OPERATION;
  }

  private static NodeEntry.LifecycleState lifecycle(Row row) {
    return switch (row.state()) {
      case DONE -> NodeEntry.LifecycleState.DONE;
      case NEW -> NodeEntry.LifecycleState.NOT_YET_EVALUATING;
      case DIRTY ->
          NodeEntry.DirtyType.DIRTY.name().equals(row.dirtyType())
              ? NodeEntry.LifecycleState.CHECK_DEPENDENCIES
              : NodeEntry.LifecycleState.NEEDS_REBUILDING;
      default -> throw new IllegalStateException("Active lifecycle belongs to its native delegate");
    };
  }

  private DataInputStream recordInput(byte[] bytes) throws IOException {
    DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
    if (input.readInt() != FORMAT) {
      throw new IOException("Unknown graph record format");
    }
    return input;
  }

  private static void skipField(DataInputStream input) throws IOException {
    int length = input.readInt();
    if (length < 0 || length > input.available()) {
      throw new IOException("Invalid graph record field length");
    }
    input.skipNBytes(length);
  }

  private static boolean isIdleRead(String method) {
    return switch (method) {
      case "isDone",
          "isDirty",
          "isChanged",
          "getVersion",
          "getLifecycleState",
          "toValue",
          "toValueNonBlocking",
          "getErrorInfo",
          "getMaxTransitiveSourceVersion",
          "getValueMaybeWithMetadataNonBlocking" ->
          true;
      default -> false;
    };
  }

  private byte[] encode(NativeEntry entry) throws IOException {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    OutputStream limited =
        new OutputStream() {
          private int size;

          @Override
          public void write(int value) throws IOException {
            if (++size > limits.maxRecordBytes()) {
              throw new IOException("Completed graph record exceeds configured limit");
            }
            buffer.write(value);
          }

          @Override
          public void write(byte[] bytes, int offset, int length) throws IOException {
            if (length > limits.maxRecordBytes() - size) {
              throw new IOException("Completed graph record exceeds configured limit");
            }
            size += length;
            buffer.write(bytes, offset, length);
          }
        };
    try (DataOutputStream out = new DataOutputStream(limited)) {
      out.writeInt(FORMAT);
      writeField(out, codec.encodeVersion(entry.version.lastChanged(), limits.maxRecordBytes()));
      writeField(out, codec.encodeVersion(entry.version.lastEvaluated(), limits.maxRecordBytes()));
      // Payload and adjacency have independent bounded rows. No combined node/edge blob exists.
    }
    return buffer.toByteArray();
  }

  private byte[] encodeGraphValue(
      SkyValue value, @Nullable Codec.PreparedValueEncoding preparedEncoding) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      if (value instanceof StoredReference reference && reference.graphOwner == this) {
        out.writeByte(1);
        out.writeLong(reference.owner.runtimeEpoch().getMostSignificantBits());
        out.writeLong(reference.owner.runtimeEpoch().getLeastSignificantBits());
        out.writeLong(reference.owner.nodeIncarnation());
        out.writeLong(reference.owner.valueGeneration());
        writeField(out, reference.descriptor);
      } else {
        if (ValueWithMetadata.justValue(value) instanceof SkyValueReference) {
          throw new IOException("Unsupported external reference or reference metadata wrapper");
        }
        out.writeByte(0);
        out.write(
            preparedEncoding == null
                ? codec.encodeValue(value, limits.maxRecordBytes() - 1)
                : preparedEncoding.bytes());
      }
    }
    return checked(bytes.toByteArray(), limits.maxRecordBytes());
  }

  private SkyValue decodeGraphValue(long id, SkyKey key, byte[] bytes) throws IOException {
    try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
      int tag = input.readUnsignedByte();
      if (tag == 0) {
        return codec.decodeValue(input.readAllBytes());
      }
      if (tag != 1 || externalValues == null) {
        throw new IOException("Unsupported graph payload tag");
      }
      ExternalValueOwner owner =
          new ExternalValueOwner(
              new UUID(input.readLong(), input.readLong()), input.readLong(), input.readLong());
      byte[] descriptor = readField(input);
      if (input.available() != 0
          || owner.nodeIncarnation() != id
          || !owner.runtimeEpoch().equals(externalValues.runtimeEpoch())) {
        throw new IOException("External descriptor graph identity mismatch");
      }
      validateExternalDescriptor(owner, descriptor);
      // A descriptor carries no read pin. Each reader opens an independently retired scope.
      return new StoredReference(key, owner, descriptor);
    } catch (IllegalArgumentException e) {
      throw new IOException("Invalid external graph descriptor", e);
    }
  }

  private void validateExternalDescriptor(ExternalValueOwner owner, byte[] descriptor)
      throws IOException {
    try (PreparedStatement query =
        database.prepareStatement(
            "SELECT node_id,generation,length(descriptor),descriptor,checksum,state"
                + " FROM external_values WHERE node_id=? AND generation=?")) {
      query.setLong(1, owner.nodeIncarnation());
      query.setLong(2, owner.valueGeneration());
      try (ResultSet row = query.executeQuery()) {
        if (!row.next()
            || row.getInt(6) != 1
            || !java.util.Arrays.equals(externalRecord(row).descriptor(), descriptor)) {
          throw new IOException("Missing or mismatched installed external descriptor");
        }
      }
    } catch (SQLException e) {
      throw new IOException("Cannot validate external graph descriptor", e);
    }
  }

  private void writeField(DataOutputStream out, byte[] bytes) throws IOException {
    checked(bytes, limits.maxRecordBytes());
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] readField(DataInputStream input) throws IOException {
    int length = input.readInt();
    if (length < 0 || length > input.available()) {
      throw new IOException("Invalid graph record field length");
    }
    return input.readNBytes(length);
  }

  private NativeEntry decode(SkyKey key, Row row) throws IOException, SQLException {
    try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(row.data()))) {
      if (input.readInt() != FORMAT) {
        throw new IOException("Unknown graph record format");
      }
      Version changed = codec.decodeVersion(readField(input));
      Version evaluated = codec.decodeVersion(readField(input));
      if (input.available() != 0) {
        throw new IOException("Trailing graph record data");
      }
      Adjacency adjacency = row.adjacency();
      checkCapacity("dependency groups", adjacency.groups(), growthLimits.dependencyGroups());
      checkCapacity(
          "direct dependency slots", adjacency.directCount(), growthLimits.directDepSlots());
      checkCapacity(
          "reverse dependency slots", adjacency.reverseCount(), growthLimits.reverseDepSlots());
      checkCapacity(
          "edge key bytes",
          adjacency.directKeyBytes() + adjacency.reverseKeyBytes(),
          growthLimits.edgeKeyBytes());
      // Native dirty/active reconstruction is intentionally eager and governed by GrowthLimits.
      // Point mutations and escaped DONE metadata views never enter this materialization path.
      GroupedDeps deps = readDirectDeps(row);
      List<SkyKey> reverse = readReverseDeps(row);
      SkyValue value = decodeGraphValue(row.id(), key, readPayload(row));
      NativeEntry restored = new NativeEntry(key);
      restored.restore(value, changed, evaluated, deps, reverse);
      restored.admittedDirectDeps = adjacency.directCount();
      restored.admittedGroups = adjacency.groups();
      restored.admittedReverseDeps = adjacency.reverseCount();
      restored.admittedEdgeKeyBytes = adjacency.directKeyBytes() + adjacency.reverseKeyBytes();
      restored.admittedDirectEdgeKeyBytes = adjacency.directKeyBytes();
      recordsRead++;
      return restored;
    }
  }

  private long count(String predicate) throws SQLException {
    try (Statement statement = database.createStatement();
        ResultSet rows = statement.executeQuery("SELECT count(*) FROM nodes WHERE " + predicate)) {
      rows.next();
      return rows.getLong(1);
    }
  }

  public synchronized Snapshot snapshot() {
    checkOpen();
    try {
      return new Snapshot(
          count("1"),
          count("state=" + DONE),
          active.size(),
          wrappers.size(),
          reservedBytes,
          peakReservedBytes,
          recordsWritten,
          recordsRead,
          peakActiveDelegates,
          capacityRejections,
          payloadBytesRead,
          payloadBytesWritten,
          adjacencyRowsRead,
          adjacencyRowsWritten,
          peakAdjacencyPageRows,
          peakAdjacencyPageBytes,
          adjacencyViews.size());
    } catch (SQLException e) {
      throw failure(e);
    }
  }

  /**
   * Permanently retires this graph instead of preserving completed rows for reopening.
   *
   * <p>The caller must first quiesce evaluation and retire its evaluator-owned value leases. This
   * monotonic transition fences further graph access and releases every installed or unpublished
   * external payload owner. Already issued read scopes retain their independent pins until their
   * last lease closes. Pending operations and failed cleanup keep this same graph owner alive:
   * await {@link #whenExternalOperationsComplete}, retry failed cleanup if necessary, then call
   * this method again. Neither this method nor {@link #close} waits for payload I/O.
   *
   * <p>A discarded database is never certified reusable. It may be deleted only after this method
   * succeeds and every other session-owned resource has retired. Ordinary {@code close()} retains
   * its existing clean-close/reopen behavior. A clean close that has already retired metadata
   * cannot be upgraded to discard: another graph may now own the database and its payload roots.
   */
  public synchronized void discardAndClose() throws IOException {
    if (!discardRequested) {
      if (closed || databaseClosed) {
        throw new IOException("Cannot discard graph after metadata was closed for reopening");
      }
      discardRequested = true;
    }
    close();
  }

  @Override
  public synchronized void close() throws IOException {
    if (databaseClosed) {
      return;
    }
    if (closed) {
      // The clean certificate may already have admitted a different graph owner. Never issue SQL,
      // even a repeated clean-marker UPDATE, after the terminal metadata attempt.
      closeDatabase();
      return;
    }
    externalClosing = true;
    if (restorations != null) {
      if (restorationCloseFailureReported && restorations.failure() != null) {
        restorations.retry();
      }
      restorations.beginClose();
    }
    if (externalValues != null) {
      if (externalOperations == 0
          && !releasingExternal
          && (externalFailure != null || !pendingDiscards.isEmpty())
          && externalCloseFailureReported) {
        // A previous close reported the failed drain. A later coordinator attempt may schedule one
        // bounded retry, but never wait for an asynchronous worker while holding the graph monitor.
        scheduleExternalCleanupRetry();
      }
      try (Statement retire = database.createStatement()) {
        retire.executeUpdate(
            "UPDATE external_values SET state=2 WHERE "
                + (discardRequested || poisoned != null || !active.isEmpty()
                    ? "state!=2"
                    : "state=0"));
      } catch (SQLException e) {
        throw new IOException("Cannot retire unpublished graph payloads", e);
      }
      drainExternalReleases();
      if (externalOperations != 0 || releasingExternal) {
        throw new IOException("External graph cleanup is pending; await its fence and retry close");
      }
      if (externalFailure != null || !pendingDiscards.isEmpty()) {
        externalCloseFailureReported = true;
        throw new IOException(
            "External graph cleanup failed; retry required cleanup before close", externalFailure);
      }
    }
    if (restorations != null && !restorations.isTerminal()) {
      IOException failure = restorations.failure();
      if (failure != null) {
        restorationCloseFailureReported = true;
        restorations.acknowledgeFailure(failure);
        throw new IOException("Restored graph owner cleanup failed; retry close", failure);
      }
      throw new IOException(
          "External graph cleanup is pending for restored read-pin owners; await its fence and"
              + " retry close");
    }
    // This transition invalidates all graph views before either the clean certificate or physical
    // connection close. Metadata cleanup is attempted only once. A failed cleanup leaves an unclean
    // database (or an ambiguous certificate) and must never be "repaired" by a subsequent close.
    closed = true;
    IOException failure = null;
    try {
      closeHook.accept(ClosePoint.BEFORE_ADJACENCY_CLEANUP);
      // Closing explicitly invalidates escaped I/O views, so their history can now be reclaimed.
      // Drain one bounded registry entry at a time; do not materialize a graph-sized cleanup list.
      while (!adjacencyViews.isEmpty()) {
        Iterator<AdjacencyReference> iterator = adjacencyViews.values().iterator();
        AdjacencyReference reference = iterator.next();
        iterator.remove();
        collectAdjacencyHistory(reference.nodeId);
        reservedBytes -= reference.charge + reference.pageBytes;
      }
      if (!discardRequested && poisoned == null && active.isEmpty()) {
        closeHook.accept(ClosePoint.BEFORE_CLEAN_MARKER);
        setCleanShutdown(true);
      }
    } catch (SQLException | RuntimeException e) {
      failure = new IOException("Cannot retire disk graph metadata", e);
    }
    try {
      closeDatabase();
    } catch (IOException e) {
      if (failure == null) {
        failure = e;
      } else {
        failure.addSuppressed(e);
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void closeDatabase() throws IOException {
    try {
      closeHook.accept(ClosePoint.BEFORE_CONNECTION_CLOSE);
      database.close();
    } catch (SQLException | RuntimeException e) {
      // An exception does not establish that JDBC released its resource. Retain the owner and its
      // reservations until a subsequent close returns normally; that retry performs no SQL.
      throw new IOException("Cannot close disk graph connection", e);
    }
    databaseClosed = true;
    active.clear();
    wrappers.clear();
    adjacencyViews.clear();
    reservedBytes = 0;
  }
}
