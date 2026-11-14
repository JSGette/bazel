// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Single-daemon reference backing store for immutable, explicitly typed completion certificates.
 *
 * <p>A key includes the caller's codec and snapshot identities. Lookup returns a candidate, never a
 * claim that current source observations match. The caller owns typed encoding, dependency
 * evidence, output-CAS validity, and validation before reuse. This class does not serialize or
 * evict SkyValues.
 *
 * <p>Ready results pin staged bytes until a group commit. WAL + synchronous=FULL atomically
 * publishes payloads, dependency links, and completed roots. A process crash before commit exposes
 * none of that group; after commit SQLite performs recovery on open without a full content scan.
 * Payload checksums are verified on read. External source/output stores are outside this durability
 * guarantee.
 *
 * <p>Run blocking JDBC methods on a coordinator/I/O executor, never a Skyframe worker. The explicit
 * pending/read budgets cover encoded data, not all JDBC/native/Java overhead. SQLite has a
 * separately configured page cache; benchmark its WAL, native memory, and OS page cache as well.
 *
 * <p>Store directories must be local and trusted. Parent-directory aliases are canonicalized before
 * deriving the owner lock and SQLite filename. Database and owner-file symlinks are rejected, as
 * are database hardlinks on Unix filesystems. Callers must not create path aliases or replace files
 * while a store is open; this is not a hostile-directory race defense.
 */
public final class SqliteCompletionStore implements AutoCloseable {
  private static final int FORMAT_VERSION = 3;
  private static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;
  private static final int MAX_CHILDREN = 65_536;
  private static final int MAX_GRAPH_OWNER_PAGE_ROWS = 32;
  private static final int MAX_GRAPH_OWNER_PAGE_BYTES = 256 * 1024;
  private final Connection connection;
  private final FileChannel ownershipChannel;
  private final FileLock ownershipLock;
  private final ByteBudget pendingBudget;
  private final Map<CandidateKey, Integer> pins = new HashMap<>();
  private final HashSet<Batch> batches = new HashSet<>();
  private boolean closed;
  private Consumer<CommitPoint> commitHook = unused -> {};
  private Consumer<GraphOwnerCommitPoint> graphOwnerCommitHook = unused -> {};
  private Consumer<GraphOwnerCommitPoint> graphSequenceCommitHook = unused -> {};
  private Consumer<Candidate> exactRemovalHook = unused -> {};

  synchronized void setExactRemovalHookForTesting(Consumer<Candidate> hook) {
    exactRemovalHook = hook;
  }

  enum GraphOwnerCommitPoint {
    BEFORE_COMMIT,
    AFTER_COMMIT
  }

  synchronized void setGraphOwnerCommitHookForTesting(Consumer<GraphOwnerCommitPoint> hook) {
    graphOwnerCommitHook = hook;
  }

  synchronized void setGraphSequenceCommitHookForTesting(Consumer<GraphOwnerCommitPoint> hook) {
    graphSequenceCommitHook = hook;
  }

  enum CommitPoint {
    AFTER_CHUNKS,
    BEFORE_COMMIT,
    AFTER_COMMIT
  }

  synchronized void setCommitHookForTesting(Consumer<CommitPoint> hook) {
    commitHook = hook;
  }

  public static SqliteCompletionStore open(Path database, long pendingBytes, int cacheKiB)
      throws IOException {
    if (cacheKiB <= 0) {
      throw new IllegalArgumentException("SQLite cache size must be positive");
    }
    Path absolute = canonicalDatabasePath(database);
    Path ownerPath = absolute.resolveSibling(absolute.getFileName() + ".owner");
    if (Files.isSymbolicLink(ownerPath)) {
      throw new IOException("completion store owner file must not be a symbolic link");
    }
    FileChannel owner =
        FileChannel.open(
            ownerPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
    FileLock lock = null;
    Connection db = null;
    try {
      try {
        lock = owner.tryLock();
      } catch (OverlappingFileLockException e) {
        throw new IOException("completion store already has a daemon owner", e);
      }
      if (lock == null) {
        throw new IOException("completion store already has a daemon owner");
      }
      Class.forName("org.sqlite.JDBC");
      db = DriverManager.getConnection("jdbc:sqlite:" + absolute);
      try (var statement = db.createStatement()) {
        try (var mode = statement.executeQuery("PRAGMA journal_mode=WAL")) {
          if (!mode.next() || !"wal".equalsIgnoreCase(mode.getString(1))) {
            throw new IOException("completion store requires local SQLite WAL support");
          }
        }
        statement.execute("PRAGMA synchronous=FULL");
        statement.execute("PRAGMA foreign_keys=ON");
        statement.execute("PRAGMA busy_timeout=0");
        statement.execute("PRAGMA mmap_size=0");
        statement.execute("PRAGMA cache_size=-" + cacheKiB);
        int version;
        try (var result = statement.executeQuery("PRAGMA user_version")) {
          result.next();
          version = result.getInt(1);
        }
        if (version != 0 && version != FORMAT_VERSION) {
          throw new IOException("unsupported completion-store version: " + version);
        }
        statement.execute(
            "CREATE TABLE IF NOT EXISTS chunks ("
                + "digest TEXT PRIMARY KEY CHECK(length(digest)=64), data BLOB NOT NULL)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS edges ("
                + "parent TEXT NOT NULL REFERENCES chunks(digest) ON DELETE CASCADE, "
                + "child TEXT NOT NULL REFERENCES chunks(digest) DEFERRABLE INITIALLY DEFERRED, "
                + "PRIMARY KEY(parent,child))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS completed ("
                + "semantic_key TEXT NOT NULL, snapshot TEXT NOT NULL, codec TEXT NOT NULL, "
                + "value TEXT NOT NULL REFERENCES chunks(digest), "
                + "certificate TEXT NOT NULL REFERENCES chunks(digest), "
                + "PRIMARY KEY(semantic_key,snapshot,codec))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS graph_namespaces ("
                + "epoch TEXT PRIMARY KEY, graph_database_id TEXT NOT NULL UNIQUE, "
                + "payload_high_water INTEGER NOT NULL DEFAULT 0"
                + " CHECK(typeof(payload_high_water)='integer' AND payload_high_water>=0), "
                + "version_high_water INTEGER NOT NULL DEFAULT 0"
                + " CHECK(typeof(version_high_water)='integer' AND version_high_water>=0))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS graph_owners ("
                + "epoch TEXT NOT NULL REFERENCES graph_namespaces(epoch), "
                + "incarnation INTEGER NOT NULL"
                + " CHECK(typeof(incarnation)='integer' AND incarnation>=0), "
                + "generation INTEGER NOT NULL"
                + " CHECK(typeof(generation)='integer' AND generation>=0), "
                + "semantic_key TEXT NOT NULL, snapshot TEXT NOT NULL, codec TEXT NOT NULL, "
                + "value TEXT NOT NULL, certificate TEXT NOT NULL, native_key TEXT NOT NULL, "
                + "encoded_bytes INTEGER NOT NULL"
                + " CHECK(typeof(encoded_bytes)='integer' AND encoded_bytes BETWEEN 1 AND "
                + MAX_CHUNK_BYTES
                + "), "
                + "PRIMARY KEY(epoch,incarnation,generation), "
                + "FOREIGN KEY(semantic_key,snapshot,codec) REFERENCES completed"
                + "(semantic_key,snapshot,codec))");
        statement.execute(
            "CREATE INDEX IF NOT EXISTS graph_owners_candidate ON graph_owners"
                + "(semantic_key,snapshot,codec)");
        statement.execute("PRAGMA user_version=" + FORMAT_VERSION);
      }
      return new SqliteCompletionStore(db, owner, lock, new ByteBudget(pendingBytes));
    } catch (SQLException | ClassNotFoundException | IOException | RuntimeException e) {
      if (db != null) {
        try {
          db.close();
        } catch (SQLException close) {
          e.addSuppressed(close);
        }
      }
      if (lock != null) {
        lock.close();
      }
      owner.close();
      throw new IOException("could not open completion store", e);
    }
  }

  private static Path canonicalDatabasePath(Path database) throws IOException {
    Path absolute = database.toAbsolutePath().normalize();
    if (absolute.getParent() == null) {
      throw new IOException("completion store database must name a file");
    }
    Files.createDirectories(absolute.getParent());
    absolute = absolute.getParent().toRealPath().resolve(absolute.getFileName());
    if (Files.isSymbolicLink(absolute)) {
      throw new IOException("completion store database must not be a symbolic link");
    }
    if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
      if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("completion store database must be a regular file");
      }
      absolute = absolute.toRealPath();
      if (absolute.getFileSystem().supportedFileAttributeViews().contains("unix")
          && ((Number) Files.getAttribute(absolute, "unix:nlink")).longValue() > 1) {
        throw new IOException("completion store database must not have hardlink aliases");
      }
    }
    return absolute;
  }

  private SqliteCompletionStore(
      Connection connection, FileChannel owner, FileLock lock, ByteBudget pendingBudget) {
    this.connection = connection;
    this.ownershipChannel = owner;
    this.ownershipLock = lock;
    this.pendingBudget = pendingBudget;
  }

  /** Stable digest of both payload and canonical adjacency; location never enters the identity. */
  public record Digest(String hex) implements Comparable<Digest> {
    public Digest {
      if (hex == null || !hex.matches("[0-9a-f]{64}")) {
        throw new IllegalArgumentException("expected lowercase SHA-256 digest");
      }
    }

    @Override
    public int compareTo(Digest other) {
      return hex.compareTo(other.hex);
    }
  }

  public record CandidateKey(String semanticKey, String snapshot, String codec) {
    public CandidateKey {
      for (String part : List.of(semanticKey, snapshot, codec)) {
        if (part.isEmpty() || part.length() > 4096) {
          throw new IllegalArgumentException(
              "candidate key fields must contain 1..4096 characters");
        }
      }
    }

    private long encodedBytes() {
      return 128L
          + semanticKey.getBytes(StandardCharsets.UTF_8).length
          + snapshot.getBytes(StandardCharsets.UTF_8).length
          + codec.getBytes(StandardCharsets.UTF_8).length;
    }
  }

  public record Candidate(CandidateKey key, Digest value, Digest certificate) {}

  /** Durable owner namespace, bound to the original graph UUID rather than a new process UUID. */
  public record GraphNamespace(UUID ownerEpoch, UUID graphDatabaseId) {
    public GraphNamespace {
      java.util.Objects.requireNonNull(ownerEpoch);
      java.util.Objects.requireNonNull(graphDatabaseId);
    }
  }

  /** Independent durable high-water marks; callers must explicitly adopt these reservations. */
  public enum GraphSequence {
    PAYLOAD_GENERATION("payload_high_water"),
    EVALUATION_VERSION("version_high_water");

    private final String column;

    GraphSequence(String column) {
      this.column = column;
    }
  }

  public record GraphSequenceRange(long firstInclusive, long lastInclusive) {}

  /**
   * Registers an exact one-to-one binding. Reopening must discover the original namespace, never
   * silently substitute the new process's epoch. This is ownership metadata, not semantic recovery.
   */
  public synchronized void registerGraphNamespace(GraphNamespace namespace) throws IOException {
    checkOpen();
    try (var insert =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO graph_namespaces(epoch,graph_database_id) VALUES (?,?)")) {
      insert.setString(1, namespace.ownerEpoch().toString());
      insert.setString(2, namespace.graphDatabaseId().toString());
      insert.executeUpdate();
      requireGraphNamespace(namespace);
    } catch (SQLException e) {
      throw new IOException("could not bind graph owner namespace", e);
    }
  }

  public synchronized Optional<GraphNamespace> lookupGraphNamespace(UUID graphDatabaseId)
      throws IOException {
    checkOpen();
    try (var query =
        connection.prepareStatement(
            "SELECT length(epoch),epoch FROM graph_namespaces WHERE graph_database_id=?")) {
      query.setString(1, graphDatabaseId.toString());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        if (rows.getLong(1) != 36) {
          throw new IOException("invalid graph owner namespace identity length");
        }
        return Optional.of(new GraphNamespace(UUID.fromString(rows.getString(2)), graphDatabaseId));
      }
    } catch (SQLException | IllegalArgumentException e) {
      throw new IOException("could not read graph owner namespace", e);
    }
  }

  private void requireGraphNamespace(GraphNamespace namespace) throws SQLException, IOException {
    try (var query =
        connection.prepareStatement(
            "SELECT length(graph_database_id),graph_database_id FROM graph_namespaces WHERE"
                + " epoch=?")) {
      query.setString(1, namespace.ownerEpoch().toString());
      try (var rows = query.executeQuery()) {
        if (!rows.next()
            || rows.getLong(1) != 36
            || !namespace.graphDatabaseId().toString().equals(rows.getString(2))) {
          throw new IOException("missing or mismatched graph owner namespace");
        }
      }
    }
  }

  public synchronized long graphSequenceHighWater(GraphNamespace namespace, GraphSequence sequence)
      throws IOException {
    checkOpen();
    try {
      requireGraphNamespace(namespace);
      try (var query =
          connection.prepareStatement(
              "SELECT " + sequence.column + " FROM graph_namespaces WHERE epoch=?")) {
        query.setString(1, namespace.ownerEpoch().toString());
        try (var rows = query.executeQuery()) {
          if (!rows.next() || rows.getLong(1) < 0) {
            throw new IOException("invalid graph sequence high-water mark");
          }
          return rows.getLong(1);
        }
      }
    } catch (SQLException e) {
      throw new IOException("could not read graph sequence high-water mark", e);
    }
  }

  /**
   * Coordinator/I/O-only reservation. Durable before return; an ambiguous failure may burn the
   * range, so retry by reserving a new one. Neither existing pager counters nor native evaluator
   * versions automatically adopt it. A recovery coordinator must do so before issuing new work.
   */
  public synchronized GraphSequenceRange reserveGraphSequence(
      GraphNamespace namespace, GraphSequence sequence, int count) throws IOException {
    return reserveGraphSequence(namespace, sequence, 0, count);
  }

  /**
   * Reserves strictly above both the stored floor and a coordinator-validated existing graph floor.
   * The latter must cover every previously issued identity, including interrupted work.
   */
  public synchronized GraphSequenceRange reserveGraphSequence(
      GraphNamespace namespace, GraphSequence sequence, long minimumExclusive, int count)
      throws IOException {
    checkOpen();
    if (minimumExclusive < 0 || count < 1 || count > 1_000_000) {
      throw new IOException("graph sequence reservation must contain 1..1000000 identities");
    }
    try {
      connection.setAutoCommit(false);
      long previous = Math.max(graphSequenceHighWater(namespace, sequence), minimumExclusive);
      long last = Math.addExact(previous, count);
      try (var update =
          connection.prepareStatement(
              "UPDATE graph_namespaces SET " + sequence.column + "=? WHERE epoch=?")) {
        update.setLong(1, last);
        update.setString(2, namespace.ownerEpoch().toString());
        if (update.executeUpdate() != 1) {
          throw new IOException("graph owner namespace disappeared");
        }
      }
      graphSequenceCommitHook.accept(GraphOwnerCommitPoint.BEFORE_COMMIT);
      connection.commit();
      graphSequenceCommitHook.accept(GraphOwnerCommitPoint.AFTER_COMMIT);
      return new GraphSequenceRange(previous + 1, last);
    } catch (SQLException | IOException | RuntimeException e) {
      rollback(e);
      throw new IOException("could not confirm graph sequence reservation", e);
    } finally {
      autoCommit();
    }
  }

  /** One graph database's never-reused node incarnation and exact value generation. */
  public record GraphOwner(UUID runtimeEpoch, long nodeIncarnation, long valueGeneration) {
    public GraphOwner {
      java.util.Objects.requireNonNull(runtimeEpoch);
      if (nodeIncarnation < 0 || valueGeneration < 0) {
        throw new IllegalArgumentException("graph incarnation and generation must be nonnegative");
      }
    }
  }

  /** Durable graph ownership contains identity only, with no Java key, handle or decoded value. */
  public record GraphRecord(
      GraphOwner owner, Candidate candidate, Digest nativeKey, int encodedBytes) {
    public GraphRecord {
      java.util.Objects.requireNonNull(owner);
      java.util.Objects.requireNonNull(candidate);
      java.util.Objects.requireNonNull(nativeKey);
      if (encodedBytes < 1 || encodedBytes > MAX_CHUNK_BYTES) {
        throw new IllegalArgumentException("graph payload size outside format limits");
      }
    }

    /** Canonical descriptor field bytes, including the complete native-key digest binding. */
    public int descriptorBytes() {
      return 256
          + candidate.key().semanticKey().getBytes(StandardCharsets.UTF_8).length
          + candidate.key().snapshot().getBytes(StandardCharsets.UTF_8).length
          + candidate.key().codec().getBytes(StandardCharsets.UTF_8).length;
    }
  }

  public record GraphOwnerPage(List<GraphRecord> records, int descriptorBytes) {
    public GraphOwnerPage {
      records = List.copyOf(records);
    }
  }

  /**
   * Bounded keyset scan for a quiesced namespace's recovery coordinator. Continue after the last
   * returned owner until an empty page; no JDBC cursor or per-owner Java registry escapes. Both row
   * count and total descriptor bytes are bounded before strings are materialized. Payload blobs are
   * never read. This cannot determine semantic graph reachability: the coordinator must reconcile
   * each exact record against an authoritative graph journal before targeted release.
   */
  public synchronized GraphOwnerPage graphOwnerPage(
      GraphNamespace namespace, Optional<GraphOwner> after, int maxRows, int maxDescriptorBytes)
      throws IOException {
    checkOpen();
    if (maxRows < 1
        || maxRows > MAX_GRAPH_OWNER_PAGE_ROWS
        || maxDescriptorBytes < 1
        || maxDescriptorBytes > MAX_GRAPH_OWNER_PAGE_BYTES
        || (after.isPresent() && !after.get().runtimeEpoch().equals(namespace.ownerEpoch()))) {
      throw new IOException("invalid graph owner page bounds or namespace cursor");
    }
    try {
      requireGraphNamespace(namespace);
      try (var query =
          connection.prepareStatement(
              "SELECT incarnation,generation,length(CAST(semantic_key AS"
                  + " BLOB)),length(CAST(snapshot AS BLOB)),length(CAST(codec AS"
                  + " BLOB)),length(value),length(certificate),length(native_key),"
                  + "semantic_key,snapshot,codec,value,certificate,native_key,encoded_bytes,"
                  + "typeof(incarnation),typeof(generation),typeof(encoded_bytes) FROM"
                  + " graph_owners WHERE epoch=?"
                  // No synthetic first cursor: corrupt negative identities must be read and
                  // rejected, rather than silently omitted from the namespace's first page.
                  + (after.isEmpty() ? "" : " AND (incarnation,generation)>(?,?)")
                  + " ORDER BY incarnation,generation LIMIT ?")) {
        query.setString(1, namespace.ownerEpoch().toString());
        if (after.isPresent()) {
          query.setLong(2, after.get().nodeIncarnation());
          query.setLong(3, after.get().valueGeneration());
          query.setInt(4, maxRows);
        } else {
          query.setInt(2, maxRows);
        }
        try (var rows = query.executeQuery()) {
          List<GraphRecord> records = new ArrayList<>();
          int totalBytes = 0;
          while (rows.next()) {
            if (!"integer".equals(rows.getString(16))
                || !"integer".equals(rows.getString(17))
                || !"integer".equals(rows.getString(18))
                || rows.getLong(1) < 0
                || rows.getLong(2) < 0) {
              throw new IOException("invalid graph owner numeric identity or payload type");
            }
            long encodedBytes = 256;
            for (int column = 3; column <= 5; column++) {
              long length = rows.getLong(column);
              if (length < 1 || length > 4L * 4096) {
                throw new IOException("invalid graph owner key field length");
              }
              encodedBytes += length;
            }
            if (rows.getLong(6) != 64 || rows.getLong(7) != 64 || rows.getLong(8) != 64) {
              throw new IOException("invalid graph owner digest binding length");
            }
            if (rows.getLong(15) < 1 || rows.getLong(15) > MAX_CHUNK_BYTES) {
              throw new IOException("invalid graph owner payload length");
            }
            if (encodedBytes > maxDescriptorBytes - totalBytes) {
              if (records.isEmpty()) {
                throw new IOException("graph owner descriptor exceeds page byte budget");
              }
              break;
            }
            GraphRecord record =
                new GraphRecord(
                    new GraphOwner(namespace.ownerEpoch(), rows.getLong(1), rows.getLong(2)),
                    new Candidate(
                        new CandidateKey(rows.getString(9), rows.getString(10), rows.getString(11)),
                        new Digest(rows.getString(12)),
                        new Digest(rows.getString(13))),
                    new Digest(rows.getString(14)),
                    rows.getInt(15));
            if (record.descriptorBytes() != encodedBytes) {
              throw new IOException("noncanonical graph owner descriptor text");
            }
            records.add(record);
            totalBytes += Math.toIntExact(encodedBytes);
          }
          return new GraphOwnerPage(records, totalBytes);
        }
      }
    } catch (SQLException | IllegalArgumentException e) {
      throw new IOException("could not scan graph owners", e);
    }
  }

  /**
   * Releases a coordinator-proven orphan from the exact persisted namespace. Other owners and read
   * pins still protect its candidate. Releasing every owner is not graph recovery; interrupted
   * native state and invalidation require a separate graph mutation journal and validity check.
   */
  public synchronized boolean releaseGraphOwner(GraphNamespace namespace, GraphRecord expected)
      throws IOException {
    checkOpen();
    try {
      requireGraphNamespace(namespace);
      if (!expected.owner().runtimeEpoch().equals(namespace.ownerEpoch())) {
        throw new IOException("graph owner belongs to another namespace");
      }
      return releaseGraphOwner(expected);
    } catch (SQLException e) {
      throw new IOException("could not reconcile graph owner", e);
    }
  }

  /**
   * Commits graph ownership before a graph descriptor may be published. Failure after COMMIT is
   * deliberately ambiguous: the caller must not publish, and may retry or release this exact row.
   */
  public synchronized void retainGraphOwner(GraphRecord record) throws IOException {
    checkOpen();
    try {
      connection.setAutoCommit(false);
      try (var query =
          connection.prepareStatement("SELECT 1 FROM graph_namespaces WHERE epoch=?")) {
        query.setString(1, record.owner().runtimeEpoch().toString());
        try (var rows = query.executeQuery()) {
          if (!rows.next()) {
            throw new IOException("graph owner requires a registered database namespace");
          }
        }
      }
      try (Pin retained =
          lookup(record.candidate().key())
              .orElseThrow(
                  () -> new IOException("graph owner refers to an unpublished candidate"))) {
        if (!retained.candidate().equals(record.candidate())) {
          throw new IOException("graph owner candidate digest mismatch");
        }
      }
      try (var insert =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO graph_owners VALUES (?,?,?,?,?,?,?,?,?,?)")) {
        bindGraphRecord(insert, record);
        if (insert.executeUpdate() == 0 && !record.equals(readGraphOwner(record.owner()))) {
          throw new IOException("conflicting graph owner identity");
        }
      }
      graphOwnerCommitHook.accept(GraphOwnerCommitPoint.BEFORE_COMMIT);
      connection.commit();
      graphOwnerCommitHook.accept(GraphOwnerCommitPoint.AFTER_COMMIT);
    } catch (SQLException | RuntimeException | IOException e) {
      rollback(e);
      throw new IOException("could not confirm graph payload ownership", e);
    } finally {
      autoCommit();
    }
  }

  /** Pins an exact graph descriptor before its Java handle is reconstructed. */
  public synchronized Pin lookupGraphOwner(GraphRecord expected) throws IOException {
    checkOpen();
    try {
      if (!expected.equals(readGraphOwner(expected.owner()))) {
        throw new IOException("missing or mismatched graph payload owner");
      }
      Pin pin =
          lookup(expected.candidate().key())
              .orElseThrow(() -> new IOException("graph payload candidate disappeared"));
      if (!pin.candidate().equals(expected.candidate())) {
        pin.close();
        throw new IOException("graph payload candidate digest mismatch");
      }
      return pin;
    } catch (SQLException | IllegalArgumentException e) {
      throw new IOException("could not read graph payload owner", e);
    }
  }

  /** Deletes only the expected incarnation/generation and binding, never a replacement owner. */
  public synchronized boolean releaseGraphOwner(GraphRecord expected) throws IOException {
    checkOpen();
    try (var delete =
        connection.prepareStatement(
            "DELETE FROM graph_owners WHERE epoch=? AND incarnation=? AND generation=?"
                + " AND semantic_key=? AND snapshot=? AND codec=? AND value=? AND certificate=?"
                + " AND native_key=? AND encoded_bytes=?")) {
      bindGraphRecord(delete, expected);
      return delete.executeUpdate() != 0;
    } catch (SQLException e) {
      throw new IOException("could not release graph payload owner", e);
    }
  }

  private GraphRecord readGraphOwner(GraphOwner owner) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT semantic_key,snapshot,codec,value,certificate,native_key,encoded_bytes"
                + " FROM graph_owners WHERE epoch=? AND incarnation=? AND generation=?")) {
      bindGraphOwner(query, owner);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new GraphRecord(
            owner,
            new Candidate(
                new CandidateKey(row.getString(1), row.getString(2), row.getString(3)),
                new Digest(row.getString(4)),
                new Digest(row.getString(5))),
            new Digest(row.getString(6)),
            row.getInt(7));
      }
    }
  }

  private static void bindGraphOwner(java.sql.PreparedStatement statement, GraphOwner owner)
      throws SQLException {
    statement.setString(1, owner.runtimeEpoch().toString());
    statement.setLong(2, owner.nodeIncarnation());
    statement.setLong(3, owner.valueGeneration());
  }

  private static void bindGraphRecord(java.sql.PreparedStatement statement, GraphRecord record)
      throws SQLException {
    bindGraphOwner(statement, record.owner());
    statement.setString(4, record.candidate().key().semanticKey());
    statement.setString(5, record.candidate().key().snapshot());
    statement.setString(6, record.candidate().key().codec());
    statement.setString(7, record.candidate().value().hex());
    statement.setString(8, record.candidate().certificate().hex());
    statement.setString(9, record.nativeKey().hex());
    statement.setInt(10, record.encodedBytes());
  }

  synchronized int pinCountForTesting() {
    return pins.values().stream().mapToInt(Integer::intValue).sum();
  }

  public synchronized Batch newBatch() throws IOException {
    return newBatch(pendingBudget);
  }

  /** Uses an already admitted producer's staging allowance, retaining its credit through close. */
  synchronized Batch newBatch(ByteBudget stagingBudget) throws IOException {
    checkOpen();
    var batch = new Batch(java.util.Objects.requireNonNull(stagingBudget));
    batches.add(batch);
    return batch;
  }

  public ByteBudget.Snapshot pendingBytes() {
    return pendingBudget.snapshot();
  }

  public ListenableFuture<Void> whenPendingCapacityAvailable(long bytes) {
    return pendingBudget.whenAvailable(bytes);
  }

  /** Returns a retained candidate, whose certificate must still be validated by the caller. */
  public synchronized Optional<Pin> lookup(CandidateKey key) throws IOException {
    checkOpen();
    try (var query =
        connection.prepareStatement(
            "SELECT value,certificate FROM completed WHERE semantic_key=? AND snapshot=? AND"
                + " codec=?")) {
      bindKey(query, key);
      try (var result = query.executeQuery()) {
        if (!result.next()) {
          return Optional.empty();
        }
        return Optional.of(
            pin(
                new Candidate(
                    key, new Digest(result.getString(1)), new Digest(result.getString(2)))));
      }
    } catch (SQLException | IllegalArgumentException e) {
      throw new IOException("could not read completion candidate", e);
    }
  }

  /** Checks size before fetching payload; the returned lease owns the read buffer. */
  public synchronized ReadChunk read(Digest digest, ByteBudget readBudget) throws IOException {
    checkOpen();
    try (var sizeQuery =
        connection.prepareStatement("SELECT length(data) FROM chunks WHERE digest=?")) {
      sizeQuery.setString(1, digest.hex());
      int size;
      try (var sizes = sizeQuery.executeQuery()) {
        if (!sizes.next()) {
          throw new IOException("missing immutable chunk: " + digest.hex());
        }
        size = sizes.getInt(1);
      }
      if (size < 0 || size > MAX_CHUNK_BYTES) {
        throw new IOException("immutable chunk size outside format limits");
      }
      int childCount;
      try (var countQuery =
          connection.prepareStatement("SELECT count(*) FROM edges WHERE parent=?")) {
        countQuery.setString(1, digest.hex());
        try (var count = countQuery.executeQuery()) {
          count.next();
          childCount = count.getInt(1);
        }
      }
      if (childCount < 0 || childCount > MAX_CHILDREN) {
        throw new IOException("immutable chunk adjacency outside format limits");
      }
      var lease = reserve(readBudget, charge(size, childCount));
      try {
        var children = children(digest);
        byte[] bytes;
        try (var query = connection.prepareStatement("SELECT data FROM chunks WHERE digest=?")) {
          query.setString(1, digest.hex());
          try (var result = query.executeQuery()) {
            if (!result.next()) {
              throw new IOException("immutable chunk vanished");
            }
            bytes = result.getBytes(1);
          }
        }
        if (bytes.length != size || !digest.equals(digest(bytes, children))) {
          throw new IOException("immutable chunk checksum mismatch: " + digest.hex());
        }
        return new ReadChunk(bytes, children, lease);
      } catch (IOException | SQLException | RuntimeException e) {
        lease.close();
        throw e;
      }
    } catch (SQLException e) {
      throw new IOException("could not read immutable chunk", e);
    }
  }

  private List<Digest> children(Digest digest) throws SQLException, IOException {
    try (var query =
        connection.prepareStatement("SELECT child FROM edges WHERE parent=? ORDER BY child")) {
      query.setString(1, digest.hex());
      var children = new ArrayList<Digest>();
      try (var result = query.executeQuery()) {
        while (result.next()) {
          if (children.size() == MAX_CHILDREN) {
            throw new IOException("immutable chunk adjacency outside format limits");
          }
          children.add(new Digest(result.getString(1)));
        }
      }
      return List.copyOf(children);
    }
  }

  /** Active handle pins and persistent graph owners both forbid candidate removal. */
  public synchronized boolean remove(CandidateKey key) throws IOException {
    return remove(key, null);
  }

  /** Retry-safe retirement of one exact candidate, even after its graph owner was deleted. */
  public synchronized boolean remove(Candidate expected) throws IOException {
    return remove(expected.key(), expected);
  }

  private boolean remove(CandidateKey key, Candidate expected) throws IOException {
    checkOpen();
    if (pins.containsKey(key)) {
      return false;
    }
    if (expected != null) {
      exactRemovalHook.accept(expected);
    }
    try (var delete =
        connection.prepareStatement(
            "DELETE FROM completed WHERE semantic_key=? AND snapshot=? AND codec=?"
                + " AND NOT EXISTS (SELECT 1 FROM graph_owners WHERE"
                + " graph_owners.semantic_key=completed.semantic_key"
                + " AND graph_owners.snapshot=completed.snapshot"
                + " AND graph_owners.codec=completed.codec)"
                + (expected == null ? "" : " AND value=? AND certificate=?"))) {
      bindKey(delete, key);
      if (expected != null) {
        delete.setString(4, expected.value().hex());
        delete.setString(5, expected.certificate().hex());
      }
      return delete.executeUpdate() != 0;
    } catch (SQLException e) {
      throw new IOException("could not remove completion candidate", e);
    }
  }

  /**
   * Explicit maintenance, never startup/admission work; preserves the full retained root closure.
   */
  public synchronized int collectGarbage() throws IOException {
    checkOpen();
    if (!batches.isEmpty()) {
      throw new IOException("cannot collect while a publication batch may reference old chunks");
    }
    String live =
        "WITH RECURSIVE live(digest) AS (SELECT value FROM completed UNION SELECT certificate FROM"
            + " completed UNION SELECT child FROM edges JOIN live ON parent=digest) ";
    try {
      connection.setAutoCommit(false);
      int deleted;
      try (var statement = connection.createStatement()) {
        statement.executeUpdate(
            live + "DELETE FROM edges WHERE parent NOT IN (SELECT digest FROM live)");
        deleted =
            statement.executeUpdate(
                live + "DELETE FROM chunks WHERE digest NOT IN (SELECT digest FROM live)");
      }
      connection.commit();
      return deleted;
    } catch (SQLException e) {
      rollback(e);
      throw new IOException("could not collect unretained chunks", e);
    } finally {
      autoCommit();
    }
  }

  public final class Batch implements AutoCloseable {
    private final ByteBudget stagingBudget;
    private final Map<Digest, PendingChunk> chunks = new LinkedHashMap<>();
    private final List<ReadyResult> results = new ArrayList<>();
    private final List<ByteBudget.Lease> leases = new ArrayList<>();
    private boolean finished;

    private Batch(ByteBudget stagingBudget) {
      this.stagingBudget = stagingBudget;
    }

    /** Copies bytes only after admission. Equal chunks in this batch consume one reservation. */
    public Digest put(byte[] bytes, List<Digest> references) throws IOException {
      synchronized (SqliteCompletionStore.this) {
        checkActive();
        if (bytes.length > MAX_CHUNK_BYTES || references.size() > MAX_CHILDREN) {
          throw new IOException("immutable chunk outside format limits");
        }
        List<Digest> canonical = List.copyOf(new TreeSet<>(references));
        Digest digest = digest(bytes, canonical);
        if (!chunks.containsKey(digest)) {
          var lease = reserve(stagingBudget, charge(bytes.length, canonical.size()));
          leases.add(lease);
          chunks.put(digest, new PendingChunk(bytes.clone(), canonical));
        }
        return digest;
      }
    }

    /**
     * Marks a caller-computed result semantically ready; durability is a distinct future. Payloads
     * may be consumed by already pinned live values while this group awaits commit.
     */
    public ReadyResult complete(CandidateKey key, Digest value, Digest certificate)
        throws IOException {
      synchronized (SqliteCompletionStore.this) {
        checkActive();
        leases.add(reserve(stagingBudget, key.encodedBytes()));
        var ready = new ReadyResult(pin(new Candidate(key, value, certificate)));
        results.add(ready);
        return ready;
      }
    }

    /** One flush per group; no per-node fsync and no runtime-wide analysis/execution barrier. */
    public void commit() throws IOException {
      IOException failure = null;
      synchronized (SqliteCompletionStore.this) {
        checkActive();
        try {
          connection.setAutoCommit(false);
          try (var insert =
                  connection.prepareStatement("INSERT OR IGNORE INTO chunks VALUES (?,?)");
              var edge = connection.prepareStatement("INSERT OR IGNORE INTO edges VALUES (?,?)")) {
            for (var entry : chunks.entrySet()) {
              insert.setString(1, entry.getKey().hex());
              insert.setBytes(2, entry.getValue().bytes());
              if (insert.executeUpdate() == 0) {
                verifyExistingChunk(entry.getKey(), entry.getValue());
              }
            }
            for (var entry : chunks.entrySet()) {
              for (var child : entry.getValue().children()) {
                edge.setString(1, entry.getKey().hex());
                edge.setString(2, child.hex());
                edge.executeUpdate();
              }
            }
          }
          commitHook.accept(CommitPoint.AFTER_CHUNKS);
          try (var insert =
              connection.prepareStatement("INSERT OR IGNORE INTO completed VALUES (?,?,?,?,?)")) {
            for (var result : results) {
              var candidate = result.semanticReady();
              bindKey(insert, candidate.key());
              insert.setString(4, candidate.value().hex());
              insert.setString(5, candidate.certificate().hex());
              if (insert.executeUpdate() == 0) {
                try (var existing = lookup(candidate.key()).orElseThrow()) {
                  if (!existing.candidate().equals(candidate)) {
                    throw new IOException(
                        "conflicting completion under the same semantic identity");
                  }
                }
              }
            }
          }
          commitHook.accept(CommitPoint.BEFORE_COMMIT);
          connection.commit();
          commitHook.accept(CommitPoint.AFTER_COMMIT);
        } catch (SQLException | IOException | RuntimeException e) {
          rollback(e);
          failure = new IOException("could not confirm completion group publication", e);
        } finally {
          finished = true;
          batches.remove(this);
          chunks.clear();
          try {
            autoCommit();
          } catch (IOException e) {
            failure = e;
          }
        }
      }
      finish(failure);
      if (failure != null) {
        throw failure;
      }
    }

    private void checkActive() throws IOException {
      checkOpen();
      if (finished) {
        throw new IOException("publication batch is already closed");
      }
    }

    private void finish(IOException failure) {
      var completedResults = List.copyOf(results);
      results.clear();
      for (var lease : leases) {
        lease.close();
      }
      leases.clear();
      for (var result : completedResults) {
        if (failure == null) {
          result.durable.set(result.semanticReady());
        } else {
          result.durable.setException(failure);
          result.close();
        }
      }
    }

    @Override
    public void close() {
      synchronized (SqliteCompletionStore.this) {
        if (finished) {
          return;
        }
        finished = true;
        batches.remove(this);
        chunks.clear();
      }
      finish(new IOException("publication batch abandoned before commit"));
    }
  }

  private record PendingChunk(byte[] bytes, List<Digest> children) {}

  /**
   * Validates only a duplicate being republished, without materializing its old payload in Java.
   */
  private void verifyExistingChunk(Digest digest, PendingChunk expected)
      throws SQLException, IOException {
    try (var query =
        connection.prepareStatement(
            "SELECT length(data)=? AND data=? FROM chunks WHERE digest=?")) {
      query.setInt(1, expected.bytes().length);
      query.setBytes(2, expected.bytes());
      query.setString(3, digest.hex());
      try (var result = query.executeQuery()) {
        if (!result.next() || result.getInt(1) != 1) {
          throw new IOException("existing immutable chunk is corrupt: " + digest.hex());
        }
      }
    }
    try (var query =
        connection.prepareStatement("SELECT child FROM edges WHERE parent=? ORDER BY child")) {
      query.setString(1, digest.hex());
      int index = 0;
      try (var result = query.executeQuery()) {
        while (result.next()) {
          if (index == expected.children().size()
              || !result.getString(1).equals(expected.children().get(index++).hex())) {
            throw new IOException("existing immutable chunk adjacency is corrupt: " + digest.hex());
          }
        }
      }
      if (index != expected.children().size()) {
        throw new IOException("existing immutable chunk adjacency is corrupt: " + digest.hex());
      }
    }
  }

  public final class ReadyResult implements AutoCloseable {
    private final Pin pin;
    private final SettableFuture<Candidate> durable = SettableFuture.create();

    private ReadyResult(Pin pin) {
      this.pin = pin;
    }

    public Candidate semanticReady() {
      return pin.candidate();
    }

    public ListenableFuture<Candidate> durableReady() {
      return Futures.nonCancellationPropagating(durable);
    }

    @Override
    public void close() {
      pin.close();
    }
  }

  public final class Pin implements AutoCloseable {
    private final Candidate candidate;
    private boolean released;

    private Pin(Candidate candidate) {
      this.candidate = candidate;
    }

    public Candidate candidate() {
      return candidate;
    }

    @Override
    public void close() {
      synchronized (SqliteCompletionStore.this) {
        if (!released) {
          released = true;
          pins.compute(candidate.key(), (key, count) -> count == 1 ? null : count - 1);
        }
      }
    }
  }

  /** The returned read-only buffer and adjacency are usable only while this handle is open. */
  public static final class ReadChunk implements AutoCloseable {
    private byte[] bytes;
    private List<Digest> children;
    private final ByteBudget.Lease lease;

    private ReadChunk(byte[] bytes, List<Digest> children, ByteBudget.Lease lease) {
      this.bytes = bytes;
      this.children = children;
      this.lease = lease;
    }

    public ByteBuffer bytes() {
      if (bytes == null) {
        throw new IllegalStateException("read handle is closed");
      }
      return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
    }

    public List<Digest> children() {
      if (bytes == null) {
        throw new IllegalStateException("read handle is closed");
      }
      return children;
    }

    @Override
    public void close() {
      bytes = null;
      children = List.of();
      lease.close();
    }
  }

  private Pin pin(Candidate candidate) {
    pins.merge(candidate.key(), 1, Integer::sum);
    return new Pin(candidate);
  }

  private static ByteBudget.Lease reserve(ByteBudget budget, long bytes) throws IOException {
    if (bytes > budget.snapshot().limitBytes()) {
      throw new IOException("encoded record exceeds the configured byte budget");
    }
    var lease = budget.tryAcquire(bytes);
    if (lease == null) {
      throw new IOException("encoded-byte budget exhausted; commit or await released capacity");
    }
    return lease;
  }

  private static long charge(int bytes, int children) {
    return 128L + bytes + 64L * children;
  }

  static Digest digest(byte[] bytes, List<Digest> children) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update("SkyWalkerChunkV1".getBytes(StandardCharsets.US_ASCII));
      digest.update(ByteBuffer.allocate(8).putInt(bytes.length).putInt(children.size()).array());
      for (var child : children) {
        digest.update(HexFormat.of().parseHex(child.hex()));
      }
      digest.update(bytes);
      return new Digest(HexFormat.of().formatHex(digest.digest()));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static void bindKey(java.sql.PreparedStatement statement, CandidateKey key)
      throws SQLException {
    statement.setString(1, key.semanticKey());
    statement.setString(2, key.snapshot());
    statement.setString(3, key.codec());
  }

  private void checkOpen() throws IOException {
    if (closed) {
      throw new IOException("completion store is closed");
    }
  }

  private void rollback(Exception failure) {
    try {
      connection.rollback();
    } catch (SQLException e) {
      failure.addSuppressed(e);
    }
  }

  private void autoCommit() throws IOException {
    try {
      connection.setAutoCommit(true);
    } catch (SQLException e) {
      throw new IOException("could not reset completion-store transaction", e);
    }
  }

  @Override
  public void close() throws IOException {
    List<Batch> abandoned;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      abandoned = List.copyOf(batches);
    }
    for (var batch : abandoned) {
      batch.close();
    }
    try {
      connection.close();
    } catch (SQLException e) {
      throw new IOException("could not close completion store", e);
    } finally {
      ownershipLock.close();
      ownershipChannel.close();
    }
  }
}
