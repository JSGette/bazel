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
import javax.annotation.Nullable;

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
  private static final int FORMAT_VERSION = 4;
  private static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;
  private static final int MAX_CHILDREN = 65_536;
  private static final int MAX_GRAPH_OWNER_PAGE_ROWS = 32;
  private static final int MAX_GRAPH_OWNER_PAGE_BYTES = 256 * 1024;
  private final Connection connection;
  private final Resources resources;
  private final ByteBudget pendingBudget;
  private final Map<CandidateKey, Integer> pins = new HashMap<>();
  private final HashSet<Batch> batches = new HashSet<>();
  private boolean closed;
  private boolean closeComplete;
  private boolean closeRunning;
  @Nullable private MutableAuthority mutableAuthority;
  private Consumer<CommitPoint> commitHook = unused -> {};
  private Consumer<GraphOwnerCommitPoint> graphOwnerCommitHook = unused -> {};
  private Consumer<GraphOwnerCommitPoint> graphSequenceCommitHook = unused -> {};
  private Consumer<GraphOwnerCommitPoint> clearStateCommitHook = unused -> {};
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

  synchronized void setClearStateCommitHookForTesting(Consumer<GraphOwnerCommitPoint> hook) {
    clearStateCommitHook = hook;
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
    return open(
        database,
        pendingBytes,
        cacheKiB,
        path -> DriverManager.getConnection("jdbc:sqlite:" + path));
  }

  @FunctionalInterface
  interface ConnectionFactory {
    Connection open(Path path) throws SQLException;
  }

  /**
   * Failed initialization that still owns resources. Retain this exact owner and its reservations
   * until close succeeds; retries only close resources and never replay initialization.
   */
  public static final class OpenFailure extends IOException implements AutoCloseable {
    private final Resources resources;

    private OpenFailure(Throwable failure, Resources resources, Throwable cleanup) {
      super("could not open completion store; failed cleanup remains owned", failure);
      this.resources = resources;
      addSuppressed(cleanup);
    }

    @Override
    public void close() throws IOException {
      resources.close();
    }
  }

  /** Keep the owner lock until the exact JDBC connection has successfully closed. */
  private static final class Resources implements AutoCloseable {
    private final FileChannel channel;
    @Nullable private FileLock lock;
    @Nullable private Connection connection;

    Resources(FileChannel channel) {
      this.channel = channel;
    }

    @Override
    public synchronized void close() throws IOException {
      if (connection != null) {
        try {
          connection.close();
        } catch (SQLException | RuntimeException failure) {
          throw new IOException("could not close completion store connection", failure);
        }
        connection = null;
      }
      if (lock != null) {
        lock.close();
        lock = null;
      }
      channel.close();
    }
  }

  static SqliteCompletionStore open(
      Path database, long pendingBytes, int cacheKiB, ConnectionFactory connectionFactory)
      throws IOException {
    if (cacheKiB <= 0) {
      throw new IllegalArgumentException("SQLite cache size must be positive");
    }
    ByteBudget pendingBudget = new ByteBudget(pendingBytes);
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
    Resources resources = new Resources(owner);
    try {
      try {
        resources.lock = owner.tryLock();
      } catch (OverlappingFileLockException e) {
        throw new IOException("completion store already has a daemon owner", e);
      }
      if (resources.lock == null) {
        throw new IOException("completion store already has a daemon owner");
      }
      Class.forName("org.sqlite.JDBC");
      Connection db = connectionFactory.open(absolute);
      resources.connection = db;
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
            "CREATE TABLE IF NOT EXISTS completed (semantic_key TEXT NOT NULL, snapshot TEXT NOT"
                + " NULL, codec TEXT NOT NULL, value TEXT NOT NULL REFERENCES chunks(digest),"
                + " certificate TEXT NOT NULL REFERENCES chunks(digest), mutable_epoch TEXT,"
                + " mutable_generation INTEGER, CHECK((mutable_epoch IS NULL AND mutable_generation"
                + " IS NULL) OR (typeof(mutable_epoch)='text' AND length(mutable_epoch)=36 AND"
                + " typeof(mutable_generation)='integer' AND mutable_generation>0)), PRIMARY"
                + " KEY(semantic_key,snapshot,codec), FOREIGN KEY(mutable_epoch,mutable_generation)"
                + " REFERENCES mutable_generations(epoch,generation) DEFERRABLE INITIALLY"
                + " DEFERRED)");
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
        statement.execute(
            "CREATE TABLE IF NOT EXISTS mutable_generations (epoch TEXT NOT NULL REFERENCES"
                + " graph_namespaces(epoch), generation INTEGER NOT NULL"
                + " CHECK(typeof(generation)='integer' AND generation>0), native_key TEXT NOT NULL"
                + " CHECK(typeof(native_key)='text' AND length(native_key)=64), semantic_key TEXT"
                + " NOT NULL, snapshot TEXT NOT NULL, codec TEXT NOT NULL, value TEXT NOT NULL,"
                + " certificate TEXT NOT NULL, initial_mask INTEGER NOT NULL"
                + " CHECK(typeof(initial_mask)='integer' AND initial_mask IN (0,1,3)), clear_mask"
                + " INTEGER NOT NULL CHECK(typeof(clear_mask)='integer' AND clear_mask IN (0,1,3)"
                + " AND clear_mask>=initial_mask), retired INTEGER NOT NULL"
                + " CHECK(typeof(retired)='integer' AND retired IN (0,1)), state_hash TEXT NOT NULL"
                + " CHECK(typeof(state_hash)='text' AND length(state_hash)=64), PRIMARY"
                + " KEY(epoch,generation))");
        statement.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS mutable_generations_live_candidate"
                + " ON mutable_generations(semantic_key,snapshot,codec) WHERE retired!=1");
        statement.execute("PRAGMA user_version=" + FORMAT_VERSION);
      }
      return new SqliteCompletionStore(db, resources, pendingBudget);
    } catch (SQLException | ClassNotFoundException | IOException | RuntimeException e) {
      try {
        resources.close();
      } catch (IOException | RuntimeException cleanup) {
        throw new OpenFailure(e, resources, cleanup);
      }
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
      Connection connection, Resources resources, ByteBudget pendingBudget) {
    this.connection = connection;
    this.resources = resources;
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

  /** Exact payload generation; the caller must reserve its number in this persisted namespace. */
  public record MutableGeneration(
      GraphNamespace namespace, long generation, Digest nativeKey, Candidate candidate) {
    public MutableGeneration {
      java.util.Objects.requireNonNull(namespace);
      java.util.Objects.requireNonNull(nativeKey);
      java.util.Objects.requireNonNull(candidate);
      java.util.Objects.requireNonNull(candidate.key());
      java.util.Objects.requireNonNull(candidate.value());
      java.util.Objects.requireNonNull(candidate.certificate());
      if (generation <= 0) {
        throw new IllegalArgumentException("mutable payload generation must be positive");
      }
    }
  }

  /** Native configured-target clearing is monotone; ALL also clears transitive packages. */
  public enum ClearState {
    NONE(0),
    PACKAGES(1),
    ALL(3);

    private final int mask;

    ClearState(int mask) {
      this.mask = mask;
    }

    private static ClearState fromMask(long mask) throws IOException {
      if (mask == 0) {
        return NONE;
      }
      if (mask == 1) {
        return PACKAGES;
      }
      if (mask == 3) {
        return ALL;
      }
      throw new IOException("invalid mutable payload clear-state mask");
    }
  }

  private record MutableState(ClearState initial, ClearState current, boolean retired) {}

  /** One live canonical-replica authority per store; no process-global generation registry. */
  synchronized MutableAuthority claimMutableAuthority() throws IOException {
    checkOpen();
    if (mutableAuthority != null) {
      throw new IOException("mutable generation authority already owns this store");
    }
    mutableAuthority = new MutableAuthority();
    return mutableAuthority;
  }

  final class MutableAuthority implements AutoCloseable {
    private MutableAuthority() {}

    ClearState advance(MutableGeneration identity, ClearState requested) throws IOException {
      synchronized (SqliteCompletionStore.this) {
        if (mutableAuthority != this) {
          throw new IOException("mutable generation authority is retired");
        }
        return advanceClearStateInternal(identity, requested);
      }
    }

    @Override
    public void close() {
      synchronized (SqliteCompletionStore.this) {
        if (mutableAuthority == this) {
          mutableAuthority = null;
        }
      }
    }
  }

  /**
   * Reads metadata only. A separate exact candidate pin must protect subsequent payload access.
   * Missing, retired, corrupt, or differently bound generations fail closed. Store recovery of this
   * observation does not validate native graph inputs or authorize unclean graph reuse.
   */
  public synchronized ClearState readClearState(MutableGeneration expected) throws IOException {
    checkOpen();
    try {
      return requireMutableState(expected, false).current();
    } catch (SQLException e) {
      throw new IOException("could not read mutable payload clear state", e);
    }
  }

  /**
   * I/O-only exact-generation update. An ambiguous AFTER_COMMIT failure is safe to retry; a weaker
   * request never replaces a stronger state. No handle-local flag is authoritative.
   */
  public synchronized ClearState advanceClearState(MutableGeneration expected, ClearState requested)
      throws IOException {
    if (mutableAuthority != null) {
      throw new IOException("mutable clear must pass through the live generation authority");
    }
    return advanceClearStateInternal(expected, requested);
  }

  private ClearState advanceClearStateInternal(MutableGeneration expected, ClearState requested)
      throws IOException {
    checkOpen();
    java.util.Objects.requireNonNull(requested);
    IOException failure = null;
    ClearState result = null;
    try {
      connection.setAutoCommit(false);
      MutableState prior = requireMutableState(expected, false);
      result = ClearState.fromMask(prior.current().mask | requested.mask);
      if (result != prior.current()) {
        updateMutableState(expected, new MutableState(prior.initial(), result, false));
        clearStateCommitHook.accept(GraphOwnerCommitPoint.BEFORE_COMMIT);
        connection.commit();
        clearStateCommitHook.accept(GraphOwnerCommitPoint.AFTER_COMMIT);
      } else {
        connection.commit();
      }
    } catch (SQLException | IOException | RuntimeException e) {
      rollback(e);
      failure = new IOException("could not confirm mutable payload clear-state update", e);
    } finally {
      try {
        autoCommit();
      } catch (IOException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
    return java.util.Objects.requireNonNull(result);
  }

  /**
   * Retires exactly this generation, preserving active pins and graph owners. An identity-only
   * durable tombstone prevents identifier reuse even if the candidate key and bytes are later
   * recreated. Tombstones grow with retired generations; this prerequisite does not claim bounded
   * disk use.
   */
  public synchronized boolean removeMutableGeneration(MutableGeneration expected)
      throws IOException {
    checkOpen();
    IOException failure = null;
    boolean removed = false;
    try {
      connection.setAutoCommit(false);
      MutableState prior = requireMutableState(expected, true);
      if (!prior.retired() && !pins.containsKey(expected.candidate().key())) {
        exactRemovalHook.accept(expected.candidate());
        removed = deleteCandidate(expected.candidate().key(), expected.candidate());
        if (removed) {
          updateMutableState(expected, new MutableState(prior.initial(), prior.current(), true));
        }
      }
      if (removed) {
        clearStateCommitHook.accept(GraphOwnerCommitPoint.BEFORE_COMMIT);
      }
      connection.commit();
      if (removed) {
        clearStateCommitHook.accept(GraphOwnerCommitPoint.AFTER_COMMIT);
      }
    } catch (SQLException | IOException | RuntimeException e) {
      rollback(e);
      failure = new IOException("could not confirm mutable payload generation retirement", e);
    } finally {
      try {
        autoCommit();
      } catch (IOException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
    return removed;
  }

  private void requireMutableReservation(MutableGeneration expected)
      throws SQLException, IOException {
    requireGraphNamespace(expected.namespace());
    try (var query =
        connection.prepareStatement(
            "SELECT typeof(payload_high_water),payload_high_water FROM graph_namespaces WHERE"
                + " epoch=?")) {
      query.setString(1, expected.namespace().ownerEpoch().toString());
      try (var rows = query.executeQuery()) {
        if (!rows.next()
            || !rows.getString(1).equals("integer")
            || rows.getLong(2) < expected.generation()) {
          throw new IOException("mutable payload generation was not durably reserved");
        }
      }
    }
  }

  private MutableState requireMutableState(MutableGeneration expected, boolean allowRetired)
      throws SQLException, IOException {
    requireMutableReservation(expected);
    try (var query =
        connection.prepareStatement(
            "SELECT native_key=? AND semantic_key=? AND snapshot=? AND codec=? AND value=? AND"
                + " certificate=?,"
                + "typeof(generation),typeof(initial_mask),initial_mask,typeof(clear_mask),clear_mask,typeof(retired),retired,typeof(state_hash),length(state_hash),state_hash"
                + " FROM mutable_generations WHERE epoch=? AND generation=?")) {
      query.setString(1, expected.nativeKey().hex());
      query.setString(2, expected.candidate().key().semanticKey());
      query.setString(3, expected.candidate().key().snapshot());
      query.setString(4, expected.candidate().key().codec());
      query.setString(5, expected.candidate().value().hex());
      query.setString(6, expected.candidate().certificate().hex());
      query.setString(7, expected.namespace().ownerEpoch().toString());
      query.setLong(8, expected.generation());
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new IOException("missing or differently bound mutable payload generation");
        }
        if (!rows.getString(2).equals("integer")
            || !rows.getString(3).equals("integer")
            || !rows.getString(5).equals("integer")
            || !rows.getString(7).equals("integer")
            || !rows.getString(9).equals("text")
            || rows.getLong(10) != 64) {
          throw new IOException("invalid mutable payload state metadata type or length");
        }
        ClearState initial = ClearState.fromMask(rows.getLong(4));
        ClearState current = ClearState.fromMask(rows.getLong(6));
        long retired = rows.getLong(8);
        if (initial.mask > current.mask || (retired != 0 && retired != 1)) {
          throw new IOException("invalid mutable payload state transition metadata");
        }
        MutableState state = new MutableState(initial, current, retired == 1);
        if (!mutableStateHash(expected, state).equals(rows.getString(11))) {
          throw new IOException("mutable payload state checksum mismatch");
        }
        if (state.retired() && !allowRetired) {
          throw new IOException("mutable payload generation is retired");
        }
        if (!state.retired()) {
          requireExactMutableCandidate(expected);
        }
        return state;
      }
    }
  }

  private void requireExactMutableCandidate(MutableGeneration identity)
      throws SQLException, IOException {
    Candidate expected = identity.candidate();
    try (var query =
        connection.prepareStatement(
            "SELECT value=? AND certificate=? AND mutable_epoch=? AND mutable_generation=?"
                + " AND typeof(mutable_epoch)='text' AND typeof(mutable_generation)='integer'"
                + " FROM completed WHERE semantic_key=? AND snapshot=? AND codec=?")) {
      query.setString(1, expected.value().hex());
      query.setString(2, expected.certificate().hex());
      query.setString(3, identity.namespace().ownerEpoch().toString());
      query.setLong(4, identity.generation());
      query.setString(5, expected.key().semanticKey());
      query.setString(6, expected.key().snapshot());
      query.setString(7, expected.key().codec());
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new IOException("mutable payload candidate is missing or was replaced");
        }
      }
    }
  }

  private boolean hasLiveMutableBinding(CandidateKey key) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT EXISTS (SELECT 1 FROM completed WHERE semantic_key=? AND snapshot=? AND codec=?"
                + " AND (mutable_epoch IS NOT NULL OR mutable_generation IS NOT NULL)) OR EXISTS"
                + " (SELECT 1 FROM mutable_generations WHERE semantic_key=? AND snapshot=? AND"
                + " codec=? AND retired!=1)")) {
      bindKey(query, key);
      query.setString(4, key.semanticKey());
      query.setString(5, key.snapshot());
      query.setString(6, key.codec());
      try (var rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private void updateMutableState(MutableGeneration expected, MutableState state)
      throws SQLException, IOException {
    try (var update =
        connection.prepareStatement(
            "UPDATE mutable_generations SET clear_mask=?,retired=?,state_hash=? WHERE epoch=? AND"
                + " generation=?")) {
      update.setInt(1, state.current().mask);
      update.setInt(2, state.retired() ? 1 : 0);
      update.setString(3, mutableStateHash(expected, state));
      update.setString(4, expected.namespace().ownerEpoch().toString());
      update.setLong(5, expected.generation());
      if (update.executeUpdate() != 1) {
        throw new IOException("mutable generation disappeared");
      }
    }
  }

  private static String mutableStateHash(MutableGeneration identity, MutableState state) {
    try {
      MessageDigest hash = MessageDigest.getInstance("SHA-256");
      hashStateText(hash, "SkyWalkerMutableGenerationV1");
      hashStateText(hash, identity.namespace().ownerEpoch().toString());
      hashStateText(hash, identity.namespace().graphDatabaseId().toString());
      hashStateText(hash, Long.toString(identity.generation()));
      hashStateText(hash, identity.nativeKey().hex());
      hashStateText(hash, identity.candidate().key().semanticKey());
      hashStateText(hash, identity.candidate().key().snapshot());
      hashStateText(hash, identity.candidate().key().codec());
      hashStateText(hash, identity.candidate().value().hex());
      hashStateText(hash, identity.candidate().certificate().hex());
      hash.update((byte) state.initial().mask);
      hash.update((byte) state.current().mask);
      hash.update((byte) (state.retired() ? 1 : 0));
      return HexFormat.of().formatHex(hash.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static void hashStateText(MessageDigest hash, String value) {
    int length = value.length();
    for (int shift = 24; shift >= 0; shift -= 8) {
      hash.update((byte) (length >>> shift));
    }
    // Exact UTF-16 code units, without allocating unbounded intermediate text buffers.
    for (int i = 0; i < length; i++) {
      char c = value.charAt(i);
      hash.update((byte) (c >>> 8));
      hash.update((byte) c);
    }
  }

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
    try {
      if (hasLiveMutableBinding(key)) {
        throw new IOException("mutable payload requires exact generation-aware retirement");
      }
      if (expected != null) {
        exactRemovalHook.accept(expected);
      }
      return deleteCandidate(key, expected);
    } catch (SQLException e) {
      throw new IOException("could not remove completion candidate", e);
    }
  }

  private boolean deleteCandidate(CandidateKey key, @Nullable Candidate expected)
      throws SQLException {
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
        var ready = new ReadyResult(pin(new Candidate(key, value, certificate)), null);
        results.add(ready);
        return ready;
      }
    }

    /**
     * Atomically publishes one exact mutable generation with its immutable payload. Retry of the
     * same generation preserves all later clears; ordinary complete cannot bypass this binding.
     * This method does not expose mutable state until the returned durability future succeeds.
     */
    public ReadyResult completeMutable(MutableGeneration identity, ClearState initialState)
        throws IOException {
      synchronized (SqliteCompletionStore.this) {
        checkActive();
        java.util.Objects.requireNonNull(initialState);
        leases.add(reserve(stagingBudget, identity.candidate().key().encodedBytes() + 256));
        var ready =
            new ReadyResult(
                pin(identity.candidate()), new MutablePublication(identity, initialState));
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
              connection.prepareStatement(
                  "INSERT OR IGNORE INTO completed"
                      + "(semantic_key,snapshot,codec,value,certificate) VALUES (?,?,?,?,?)")) {
            for (var result : results) {
              var candidate = result.semanticReady();
              if (result.mutable == null && hasLiveMutableBinding(candidate.key())) {
                throw new IOException(
                    "ordinary completion cannot bypass a mutable generation binding");
              }
              bindKey(insert, candidate.key());
              insert.setString(4, candidate.value().hex());
              insert.setString(5, candidate.certificate().hex());
              boolean inserted = insert.executeUpdate() != 0;
              if (!inserted) {
                try (var existing = lookup(candidate.key()).orElseThrow()) {
                  if (!existing.candidate().equals(candidate)) {
                    throw new IOException(
                        "conflicting completion under the same semantic identity");
                  }
                }
              }
              if (result.mutable != null) {
                publishMutableGeneration(result.mutable, inserted);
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
            if (failure == null) {
              failure = e;
            } else {
              failure.addSuppressed(e);
            }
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

  private record MutablePublication(MutableGeneration identity, ClearState initial) {}

  private void publishMutableGeneration(MutablePublication publication, boolean insertedCandidate)
      throws SQLException, IOException {
    MutableGeneration identity = publication.identity();
    requireMutableReservation(identity);
    boolean exists;
    try (var query =
        connection.prepareStatement(
            "SELECT 1 FROM mutable_generations WHERE epoch=? AND generation=?")) {
      query.setString(1, identity.namespace().ownerEpoch().toString());
      query.setLong(2, identity.generation());
      try (var rows = query.executeQuery()) {
        exists = rows.next();
      }
    }
    if (exists) {
      MutableState state = requireMutableState(identity, true);
      if (insertedCandidate || state.retired() || state.initial() != publication.initial()) {
        throw new IOException("mutable generation cannot be rebound or reset");
      }
      return; // Exact retry preserves the current mask, including a later ALL observation.
    }
    if (!insertedCandidate) {
      throw new IOException("mutable state must be published atomically with its candidate");
    }
    MutableState state = new MutableState(publication.initial(), publication.initial(), false);
    try (var update =
        connection.prepareStatement(
            "UPDATE completed SET mutable_epoch=?,mutable_generation=? WHERE semantic_key=? AND"
                + " snapshot=? AND codec=? AND mutable_epoch IS NULL AND mutable_generation IS"
                + " NULL")) {
      update.setString(1, identity.namespace().ownerEpoch().toString());
      update.setLong(2, identity.generation());
      update.setString(3, identity.candidate().key().semanticKey());
      update.setString(4, identity.candidate().key().snapshot());
      update.setString(5, identity.candidate().key().codec());
      if (update.executeUpdate() != 1) {
        throw new IOException("mutable candidate marker changed");
      }
    }
    try (var insert =
        connection.prepareStatement(
            "INSERT INTO mutable_generations VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
      insert.setString(1, identity.namespace().ownerEpoch().toString());
      insert.setLong(2, identity.generation());
      insert.setString(3, identity.nativeKey().hex());
      insert.setString(4, identity.candidate().key().semanticKey());
      insert.setString(5, identity.candidate().key().snapshot());
      insert.setString(6, identity.candidate().key().codec());
      insert.setString(7, identity.candidate().value().hex());
      insert.setString(8, identity.candidate().certificate().hex());
      insert.setInt(9, state.initial().mask);
      insert.setInt(10, state.current().mask);
      insert.setInt(11, 0);
      insert.setString(12, mutableStateHash(identity, state));
      insert.executeUpdate();
    }
  }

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
    @Nullable private final MutablePublication mutable;
    private final SettableFuture<Candidate> durable = SettableFuture.create();

    private ReadyResult(Pin pin, @Nullable MutablePublication mutable) {
      this.pin = pin;
      this.mutable = mutable;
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
      if (closeComplete) {
        return;
      }
      if (closeRunning) {
        throw new IOException("completion store retirement is already running; owner retained");
      }
      if (mutableAuthority != null) {
        throw new IOException("mutable generation authority must drain before closing its store");
      }
      closed = true;
      abandoned = List.copyOf(batches);
      closeRunning = true;
    }
    try {
      // Batch completion and budget listeners may reenter the store. No callback or JDBC close
      // runs under its monitor. A failure leaves admission closed and this exact owner retryable.
      for (var batch : abandoned) {
        batch.close();
      }
      resources.close();
      synchronized (this) {
        closeComplete = true;
      }
    } finally {
      synchronized (this) {
        closeRunning = false;
      }
    }
  }
}
