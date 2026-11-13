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
  private static final int FORMAT_VERSION = 1;
  private static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;
  private static final int MAX_CHILDREN = 65_536;
  private final Connection connection;
  private final FileChannel ownershipChannel;
  private final FileLock ownershipLock;
  private final ByteBudget pendingBudget;
  private final Map<CandidateKey, Integer> pins = new HashMap<>();
  private final HashSet<Batch> batches = new HashSet<>();
  private boolean closed;
  private Consumer<CommitPoint> commitHook = unused -> {};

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

  public synchronized Batch newBatch() throws IOException {
    checkOpen();
    var batch = new Batch();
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

  /** All published roots remain retained until explicitly removed; active pins forbid removal. */
  public synchronized boolean remove(CandidateKey key) throws IOException {
    checkOpen();
    if (pins.containsKey(key)) {
      return false;
    }
    try (var delete =
        connection.prepareStatement(
            "DELETE FROM completed WHERE semantic_key=? AND snapshot=? AND codec=?")) {
      bindKey(delete, key);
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
    private final Map<Digest, PendingChunk> chunks = new LinkedHashMap<>();
    private final List<ReadyResult> results = new ArrayList<>();
    private final List<ByteBudget.Lease> leases = new ArrayList<>();
    private boolean finished;

    private Batch() {}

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
          var lease = reserve(pendingBudget, charge(bytes.length, canonical.size()));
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
        leases.add(reserve(pendingBudget, key.encodedBytes()));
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

  private static Digest digest(byte[] bytes, List<Digest> children) {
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
