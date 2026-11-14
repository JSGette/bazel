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
import java.util.function.Consumer;
import javax.annotation.Nullable;

/**
 * Experimental disk-authoritative completed-node metadata backend for native evaluator tests.
 *
 * <p>No production graph factory selects this backend. Tests inject its {@link InMemoryGraph}
 * facade into the native {@link InMemoryMemoizingEvaluator}. It delegates the active node state
 * machine to {@link IncrementalInMemoryNodeEntry}; DONE entries have no strong resident delegate or
 * key index. A bounded weak registry preserves identity of escaped wrappers. SQLite transactions
 * replace an entire checksummed completed record, including ordered dependency groups and reverse
 * dependencies. A deleted incarnation can never modify its replacement. Schema, codec identity and
 * an exclusive clean-close marker are validated before reopening; no unclean shutdown recovery is
 * attempted.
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
 */
public final class DiskBackedProcessableGraph implements InMemoryGraph, AutoCloseable {
  /**
   * Exact, deterministic encodings; decoders must preserve the supported slice's identity rules.
   */
  public interface Codec {
    /** Changes whenever encodings or supported identity/metadata semantics change. */
    String formatId();

    byte[] encodeKey(SkyKey key, int limit) throws IOException;

    SkyKey decodeKey(byte[] bytes) throws IOException;

    byte[] encodeValue(SkyValue value, int limit) throws IOException;

    SkyValue decodeValue(byte[] bytes) throws IOException;

    byte[] encodeVersion(Version version, int limit) throws IOException;

    Version decodeVersion(byte[] bytes) throws IOException;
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
      long capacityRejections) {}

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
  private static final int FORMAT = 1;
  private static final int SCHEMA = 3;
  private static final int HAS_VALUE = 1;
  private static final int HAS_ERROR = 2;
  private static final Object NATIVE_OPERATION = new Object();
  private static final long WRAPPER_BYTES = 512;
  private final Codec codec;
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
  private boolean closed;
  @Nullable private Throwable poisoned;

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
      long id, int state, @Nullable String dirtyType, int flags, @Nullable byte[] data) {}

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
    this.codec = codec;
    this.limits = limits;
    this.growthLimits = growthLimits;
    String codecId = codec.formatId();
    if (codecId == null || codecId.isBlank() || codecId.length() > 256) {
      throw new IOException("Invalid experimental graph codec identity");
    }
    Connection opened = null;
    try {
      opened = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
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
                + " key BLOB NOT NULL UNIQUE, state INTEGER NOT NULL, dirty_type TEXT, data BLOB,"
                + " checksum BLOB, flags INTEGER NOT NULL DEFAULT 0)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS graph_metadata (singleton INTEGER PRIMARY KEY"
                + " CHECK(singleton=1), schema_version INTEGER NOT NULL, codec_id TEXT NOT NULL,"
                + " clean_shutdown INTEGER NOT NULL)");
      }
      try (PreparedStatement insert =
          database.prepareStatement("INSERT OR IGNORE INTO graph_metadata VALUES(1,?,?,1)")) {
        insert.setInt(1, SCHEMA);
        insert.setString(2, codecId);
        insert.executeUpdate();
      }
      try (Statement statement = database.createStatement();
          ResultSet metadata =
              statement.executeQuery(
                  "SELECT schema_version,codec_id,clean_shutdown FROM graph_metadata WHERE"
                      + " singleton=1")) {
        if (!metadata.next()
            || metadata.getInt(1) != SCHEMA
            || !codecId.equals(metadata.getString(2))) {
          throw new IOException("Experimental graph schema or codec identity mismatch");
        }
        if (metadata.getInt(3) != 1) {
          throw new IOException(
              "Unclean or concurrently owned experimental graph; recovery is not implemented");
        }
      }
      if (count("state=" + ACTIVE) != 0) {
        throw new IOException("Unfinished disk graph generation; recovery is not implemented");
      }
      setCleanShutdown(false);
      database.commit();
      database.setAutoCommit(true);
    } catch (SQLException | IOException e) {
      if (opened != null) {
        try {
          opened.close();
        } catch (SQLException suppressed) {
          e.addSuppressed(suppressed);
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
    if (closed || poisoned != null) {
      throw new GraphStorageException("Disk graph is closed or unusable", poisoned);
    }
    drainWrappers();
  }

  private GraphStorageException failure(Exception cause) {
    poisoned = cause;
    return new GraphStorageException("Experimental disk graph storage failed", cause);
  }

  private byte[] keyBytes(SkyKey key) throws IOException {
    return checked(codec.encodeKey(key, limits.maxKeyBytes()), limits.maxKeyBytes());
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
      byte[] encoded = keyBytes(key);
      try (PreparedStatement statement =
          database.prepareStatement("SELECT id FROM nodes WHERE key=?")) {
        statement.setBytes(1, encoded);
        try (ResultSet rows = statement.executeQuery()) {
          return rows.next() ? wrapper(rows.getLong(1), key, encoded.length) : null;
        }
      }
    } catch (SQLException | IOException e) {
      throw failure(e);
    }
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
                    case "getKey" -> key;
                    case "keepsEdges" -> true;
                    default -> invoke(id, key, method, arguments);
                  };
                });
    wrappers.put(id, new WrapperReference(created, wrapperQueue, id, charge));
    return created;
  }

  private synchronized NodeEntry create(SkyKey key) {
    checkOpen();
    try (PreparedStatement statement =
        database.prepareStatement("INSERT OR IGNORE INTO nodes(key,state) VALUES(?,?)")) {
      statement.setBytes(1, keyBytes(key));
      statement.setInt(2, NEW);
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
        database.prepareStatement("SELECT 1 FROM nodes WHERE key=? AND " + selection(doneOnly))) {
      statement.setBytes(1, keyBytes(key));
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
                  "SELECT id,length(key),key FROM nodes WHERE id>? AND id<=? AND "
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
              if (rows.getLong(2) > limits.maxKeyBytes()) {
                throw new IOException("Stored graph key exceeds configured limit");
              }
              byte[] encoded = rows.getBytes(3);
              SkyKey key = codec.decodeKey(encoded);
              ready = (InMemoryNodeEntry) wrapper(nextId, key, encoded.length);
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
  public synchronized void removeIfDone(SkyKey key) {
    checkOpen();
    try (PreparedStatement statement =
        database.prepareStatement("DELETE FROM nodes WHERE key=? AND state=?")) {
      statement.setBytes(1, keyBytes(key));
      statement.setInt(2, DONE);
      statement.executeUpdate();
    } catch (SQLException | IOException e) {
      throw failure(e);
    }
  }

  @Override
  public void cleanupInterningPools() {
    // This experimental graph never installs a global SkyKey or Label pool. Its test-injected
    // memoizing evaluator must explicitly use usePooledInterning=false as well.
  }

  @Override
  public synchronized void remove(SkyKey key) {
    checkOpen();
    try {
      byte[] encoded = keyBytes(key);
      try (PreparedStatement select =
          database.prepareStatement("SELECT id FROM nodes WHERE key=?")) {
        select.setBytes(1, encoded);
        try (ResultSet rows = select.executeQuery()) {
          if (rows.next() && active.remove(rows.getLong(1)) != null) {
            reservedBytes -= activeCharge();
          }
        }
      }
      try (PreparedStatement delete = database.prepareStatement("DELETE FROM nodes WHERE key=?")) {
        delete.setBytes(1, encoded);
        delete.executeUpdate();
      }
      // Escaped old wrappers remain charged until collected and fail on their next operation.
    } catch (SQLException | IOException e) {
      throw failure(e);
    }
  }

  private Row row(long id) throws SQLException, IOException {
    try (PreparedStatement statement =
        database.prepareStatement(
            "SELECT state,dirty_type,length(data),data,checksum,length(key),key,flags FROM nodes"
                + " WHERE id=?")) {
      statement.setLong(1, id);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new StaleEntryException(id);
        }
        if (rows.getLong(3) > limits.maxRecordBytes() || rows.getLong(6) > limits.maxKeyBytes()) {
          throw new IOException("Stored graph record exceeds configured limit");
        }
        int state = rows.getInt(1);
        String dirtyType = rows.getString(2);
        int flags = rows.getInt(8);
        byte[] data = rows.getBytes(4);
        byte[] checksum = rows.getBytes(5);
        if (data == null) {
          if (state == DONE || state == DIRTY || checksum != null) {
            throw new IOException("Missing completed graph record");
          }
        } else if (checksum == null
            || !MessageDigest.isEqual(
                checksum, digest(id, state, dirtyType, flags, rows.getBytes(7), data))) {
          throw new IOException("Completed graph record checksum mismatch");
        }
        return new Row(id, state, dirtyType, flags, data);
      }
    }
  }

  private void store(
      long id, int state, @Nullable String dirtyType, int flags, @Nullable byte[] data)
      throws SQLException {
    // One row contains all completed metadata, so each auto-commit update is one atomic
    // transaction.
    byte[] key = null;
    if (data != null) {
      try (PreparedStatement select =
          database.prepareStatement("SELECT key FROM nodes WHERE id=?")) {
        select.setLong(1, id);
        try (ResultSet rows = select.executeQuery()) {
          if (!rows.next()) {
            throw new StaleEntryException(id);
          }
          key = rows.getBytes(1);
        }
      }
    }
    try (PreparedStatement statement =
        database.prepareStatement(
            "UPDATE nodes SET state=?,dirty_type=?,data=?,checksum=?,flags=? WHERE id=?")) {
      statement.setInt(1, state);
      statement.setString(2, dirtyType);
      statement.setBytes(3, data);
      statement.setBytes(4, data == null ? null : digest(id, state, dirtyType, flags, key, data));
      statement.setInt(5, flags);
      statement.setLong(6, id);
      if (statement.executeUpdate() != 1) {
        throw new StaleEntryException(id);
      }
    }
  }

  private static byte[] digest(
      long id, int state, @Nullable String dirtyType, int flags, byte[] key, byte[] data) {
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
      digestField(digest, key);
      digestField(digest, data);
      return digest.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError("JDK must support SHA-256", e);
    }
  }

  private static void digestField(MessageDigest digest, byte[] bytes) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
    digest.update(bytes);
  }

  private synchronized Object invoke(long id, SkyKey key, Method method, Object[] arguments)
      throws Throwable {
    checkOpen();
    // One reconstruction/encoding buffer reservation at a time, because calls are serialized.
    long operationCharge = 3L * limits.maxRecordBytes();
    reserve(operationCharge);
    boolean acquiredActive = false;
    boolean invocationStarted = false;
    try {
      Row row = row(id);
      NativeEntry entry = active.get(id);
      if (entry == null) {
        Object metadataResult = metadataOperation(row, method.getName(), arguments);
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
        entry = row.data() == null ? new NativeEntry(key) : decode(key, row.data());
        if (row.state() == DIRTY) {
          entry.markDirty(NodeEntry.DirtyType.valueOf(row.dirtyType()));
        } else if (row.state() == ACTIVE) {
          throw new IOException("Missing native active state for node " + id);
        }
      }
      Object result;
      if (method.getName().equals("setValue")
          && ValueWithMetadata.justValue((SkyValue) arguments[0]) instanceof SkyValueReference) {
        // Reject before native graphPublished callbacks can make an unsupported payload evictable.
        throw new IOException(
            "Reference-valued graph records are outside this prototype codec scope");
      }
      admitGrowth(entry, method.getName(), arguments);
      long retiredKeyBytes = 0;
      int groupsBeforeRetirement = 0;
      if (method.getName().equals("retireInvocationDependencies")) {
        groupsBeforeRetirement = entry.getTemporaryDirectDeps().numGroups();
        for (SkyKey child : (Set<SkyKey>) arguments[0]) {
          retiredKeyBytes += keyBytes(child).length;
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
          store(id, DONE, null, flags, encoded);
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
  private Object metadataOperation(Row row, String method, Object[] arguments)
      throws IOException, SQLException {
    if (row.state() == ACTIVE) {
      return NATIVE_OPERATION;
    }
    switch (method) {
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
          skipField(input); // opaque completed payload, deliberately not decoded
          return new InMemoryNodeEntry.ChangePruningMetadata(
              readEdges(input).deps().getAllElementsAsIterable(), lastEvaluated);
        }
      case "getValueMaybeWithMetadata", "getValueMaybeWithMetadataNonBlocking":
        if (row.state() != DONE) {
          return null;
        }
        break;
      case "getErrorInfo":
        if (row.state() == DONE && (row.flags() & HAS_ERROR) == 0) {
          return null;
        }
        break;
      case "getDirectDeps":
        if (row.state() == DONE) {
          return edges(row.data()).deps().getAllElementsAsIterable();
        }
        break;
      case "getCompressedDirectDepsForDoneEntry":
        if (row.state() == DONE) {
          return edges(row.data()).deps().compress();
        }
        break;
      case "hasAtLeastOneDep":
        if (row.state() == DONE) {
          return !edges(row.data()).deps().isEmpty();
        }
        break;
      case "noDepsLastBuild":
        if (row.state() == DIRTY) {
          return edges(row.data()).deps().isEmpty();
        }
        break;
      case "getReverseDepsForDoneEntry":
        if (row.state() == DONE) {
          return edges(row.data()).reverse();
        }
        break;
      case "getAllReverseDepsForNodeBeingDeleted":
        return row.data() == null ? List.of() : edges(row.data()).reverse();
      case "getAllDirectDepsForIncompleteNode":
        if (row.state() != DONE) {
          return row.data() == null
              ? ImmutableSet.of()
              : ImmutableSet.copyOf(edges(row.data()).deps().getAllElementsAsIterable());
        }
        break;
      case "markDirty":
        NodeEntry.DirtyType requested = (NodeEntry.DirtyType) arguments[0];
        if (row.state() == DONE) {
          if (requested == NodeEntry.DirtyType.REWIND && (row.flags() & HAS_ERROR) != 0) {
            return NATIVE_OPERATION; // Preserve native error-specific rewind reporting.
          }
          Edges previous = edges(row.data());
          if (requested == NodeEntry.DirtyType.DIRTY && previous.deps().isEmpty()) {
            throw new IllegalStateException("A dependency-free node cannot be marked DIRTY");
          }
          store(row.id(), DIRTY, requested.name(), row.flags(), row.data());
          return requested == NodeEntry.DirtyType.REWIND
              ? NodeEntry.MarkedDirtyResult.forRewinding()
              : NodeEntry.MarkedDirtyResult.withReverseDeps(previous.reverse());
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

  private record Edges(GroupedDeps deps, List<SkyKey> reverse) {}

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

  private Edges edges(byte[] bytes) throws IOException {
    try (DataInputStream input = recordInput(bytes)) {
      skipField(input); // last changed version
      skipField(input); // last evaluated version
      skipField(input); // opaque value and event/error metadata, deliberately not decoded
      return readEdges(input);
    }
  }

  private Edges readEdges(DataInputStream input) throws IOException {
    GroupedDeps deps = new GroupedDeps();
    int groups = readCount(input);
    for (int group = 0; group < groups; group++) {
      int size = readCount(input);
      List<SkyKey> keys = new ArrayList<>(size);
      for (int i = 0; i < size; i++) {
        keys.add(codec.decodeKey(readField(input)));
      }
      deps.appendGroup(keys);
    }
    int count = readCount(input);
    List<SkyKey> reverse = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reverse.add(codec.decodeKey(readField(input)));
    }
    if (input.available() != 0) {
      throw new IOException("Trailing graph record data");
    }
    return new Edges(deps, reverse);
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
      // Metadata must be encoded by the injected codec, never silently stripped to the plain value.
      SkyValue value = entry.getValueMaybeWithMetadataNonBlocking();
      if (ValueWithMetadata.justValue(value) instanceof SkyValueReference) {
        throw new IOException(
            "Reference-valued graph records are outside this prototype codec scope");
      }
      writeField(out, codec.encodeValue(value, limits.maxRecordBytes()));
      GroupedDeps deps = GroupedDeps.decompress(entry.getCompressedDirectDepsForDoneEntry());
      out.writeInt(deps.numGroups());
      for (int group = 0; group < deps.numGroups(); group++) {
        List<SkyKey> keys = deps.getDepGroup(group);
        out.writeInt(keys.size());
        for (SkyKey key : keys) {
          writeField(out, keyBytes(key));
        }
      }
      Collection<SkyKey> reverse = entry.getReverseDepsForDoneEntry();
      out.writeInt(reverse.size());
      for (SkyKey key : reverse) {
        writeField(out, keyBytes(key));
      }
    }
    return buffer.toByteArray();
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

  private static int readCount(DataInputStream input) throws IOException {
    int count = input.readInt();
    if (count < 0 || count > input.available() / Integer.BYTES) {
      throw new IOException("Invalid graph record collection length");
    }
    return count;
  }

  private NativeEntry decode(SkyKey key, byte[] bytes) throws IOException {
    try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
      if (input.readInt() != FORMAT) {
        throw new IOException("Unknown graph record format");
      }
      Version changed = codec.decodeVersion(readField(input));
      Version evaluated = codec.decodeVersion(readField(input));
      SkyValue value = codec.decodeValue(readField(input));
      GroupedDeps deps = new GroupedDeps();
      int groups = readCount(input);
      checkCapacity("dependency groups", groups, growthLimits.dependencyGroups());
      long directSlots = 0;
      long encodedKeyBytes = 0;
      for (int group = 0; group < groups; group++) {
        int size = readCount(input);
        directSlots += size;
        checkCapacity("direct dependency slots", directSlots, growthLimits.directDepSlots());
        List<SkyKey> keys = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
          byte[] encoded = readField(input);
          checkCapacity("encoded edge key", encoded.length, limits.maxKeyBytes());
          encodedKeyBytes += encoded.length;
          checkCapacity("edge key bytes", encodedKeyBytes, growthLimits.edgeKeyBytes());
          keys.add(codec.decodeKey(encoded));
        }
        deps.appendGroup(keys);
      }
      int count = readCount(input);
      long directKeyBytes = encodedKeyBytes;
      checkCapacity("reverse dependency slots", count, growthLimits.reverseDepSlots());
      List<SkyKey> reverse = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        byte[] encoded = readField(input);
        checkCapacity("encoded edge key", encoded.length, limits.maxKeyBytes());
        encodedKeyBytes += encoded.length;
        checkCapacity("edge key bytes", encodedKeyBytes, growthLimits.edgeKeyBytes());
        reverse.add(codec.decodeKey(encoded));
      }
      if (input.available() != 0) {
        throw new IOException("Trailing graph record data");
      }
      NativeEntry restored = new NativeEntry(key);
      restored.restore(value, changed, evaluated, deps, reverse);
      restored.admittedDirectDeps = directSlots;
      restored.admittedGroups = groups;
      restored.admittedReverseDeps = count;
      restored.admittedEdgeKeyBytes = encodedKeyBytes;
      restored.admittedDirectEdgeKeyBytes = directKeyBytes;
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
          capacityRejections);
    } catch (SQLException e) {
      throw failure(e);
    }
  }

  @Override
  public synchronized void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    SQLException failure = null;
    try {
      if (poisoned == null && active.isEmpty()) {
        setCleanShutdown(true);
      }
    } catch (SQLException e) {
      failure = e;
    } finally {
      active.clear();
      wrappers.clear();
      reservedBytes = 0;
    }
    try {
      database.close();
    } catch (SQLException e) {
      if (failure == null) {
        failure = e;
      } else {
        failure.addSuppressed(e);
      }
    }
    if (failure != null) {
      throw new IOException(failure);
    }
  }
}
