// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.base.Preconditions.checkState;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.analysis.TopLevelArtifactContext;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.skyframe.InvocationDependencyLedger;
import com.google.devtools.build.skyframe.SkyKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;

/**
 * Ordered admission and durable completion receipts for one fresh SkyWalker invocation.
 *
 * <p>There is no resident per-target index. The exact SQL key is the canonical main-repository
 * label and explicit-target bit, under a fixed configuration/artifact context and checked driver
 * flags. This is invocation progress, not cross-command validity or evaluator crash recovery.
 * Opening, admission, lookup, and publication run on a bounded I/O executor. Full result
 * materialization is deliberately restricted to post-evaluation reporting; this does not bound
 * native result owners.
 */
final class SkyWalkerRequestStore implements InvocationDependencyLedger, AutoCloseable {
  private record Identity(String label, boolean explicitlyRequested) {}

  private final UUID invocationId;
  private final Path database;
  private final BuildConfigurationKey configuration;
  private final TopLevelArtifactContext artifactContext;
  private final boolean skipIncompatibleExplicitTargets;
  private final boolean extraActionTopLevelOnly;
  private final ListeningExecutorService io;
  private final ListenableFuture<Void> ready;
  // Only the I/O thread accesses the connection until close has joined that thread.
  @Nullable private Connection connection;
  private boolean ownsDatabase;
  private boolean claimed;
  private boolean closing;
  private boolean closed;
  @Nullable private Exception cleanupFailure;
  private Callable<Void> cleanupHook = () -> null;

  SkyWalkerRequestStore(
      UUID invocationId,
      Path database,
      BuildConfigurationKey configuration,
      TopLevelArtifactContext artifactContext,
      boolean skipIncompatibleExplicitTargets,
      boolean extraActionTopLevelOnly,
      int window) {
    this.invocationId = invocationId;
    this.database = database.toAbsolutePath().normalize();
    this.configuration = configuration;
    this.artifactContext = artifactContext;
    this.skipIncompatibleExplicitTargets = skipIncompatibleExplicitTargets;
    this.extraActionTopLevelOnly = extraActionTopLevelOnly;
    // At most W receipt operations, one replay lookup, and one admission are outstanding. Extra
    // slots cover open and post-evaluation handoff. Refuse excess work rather than queue
    // unboundedly.
    if (window < 1) {
      throw new IllegalArgumentException("Invocation receipt window must be positive");
    }
    int queueCapacity = (int) Math.min(Integer.MAX_VALUE, 2L * window + 4);
    io =
        MoreExecutors.listeningDecorator(
            new ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                runnable -> {
                  Thread thread = new Thread(runnable, "skywalker-request-store");
                  thread.setDaemon(true);
                  return thread;
                },
                new ThreadPoolExecutor.AbortPolicy()) {
              @Override
              protected void terminated() {
                // This tail owns cleanup even when a caller times out waiting for quiescence.
                // No queued JDBC operation can run after this callback.
                cleanupResources();
              }
            });
    ready =
        io.submit(
            () -> {
              open();
              return null;
            });
  }

  ListenableFuture<Void> ready() {
    return ready;
  }

  private void open() throws IOException {
    try {
      Files.createDirectories(database.getParent());
      // A fresh exclusive file is required: old receipts must never authenticate a new invocation.
      Files.createFile(database);
      ownsDatabase = true;
      Class.forName("org.sqlite.JDBC");
      connection = DriverManager.getConnection("jdbc:sqlite:" + database);
      try (var statement = connection.createStatement()) {
        try (var mode = statement.executeQuery("PRAGMA journal_mode=WAL")) {
          if (!mode.next() || !"wal".equalsIgnoreCase(mode.getString(1))) {
            throw new IOException("Invocation receipts require SQLite WAL support");
          }
        }
        statement.execute("PRAGMA synchronous=FULL");
        statement.execute("PRAGMA mmap_size=0");
        statement.execute("PRAGMA cache_size=-256");
        statement.execute("PRAGMA busy_timeout=0");
        statement.execute(
            "CREATE TABLE admitted (sequence INTEGER PRIMARY KEY, label TEXT NOT NULL,"
                + " explicit INTEGER NOT NULL CHECK(explicit IN (0,1)),"
                + " completed INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0,1)),"
                + " UNIQUE(label,explicit))");
        SkyWalkerDiscoveryCatalog.create(connection);
        statement.execute("PRAGMA user_version=2");
      }
    } catch (SQLException | ClassNotFoundException e) {
      throw new IOException("Cannot open SkyWalker invocation receipts", e);
    }
  }

  @Override
  public synchronized void claim(UUID id) {
    checkState(!closing && !claimed && invocationId.equals(id), "Invalid invocation receipt claim");
    claimed = true;
  }

  private synchronized <T> ListenableFuture<T> submit(Callable<T> operation) {
    if (closing || !claimed) {
      return Futures.immediateFailedFuture(new IOException("Invocation receipts are not active"));
    }
    try {
      return io.submit(
          () -> {
            try {
              Futures.getDone(ready);
              return operation.call();
            } catch (ExecutionException e) {
              throw new IOException("Invocation receipt initialization failed", e.getCause());
            }
          });
    } catch (RejectedExecutionException e) {
      return Futures.immediateFailedFuture(new IOException("Invocation receipt queue is full", e));
    }
  }

  ListenableFuture<Boolean> admit(BuildDriverKey key) {
    return admit(key, ImmutableList.of());
  }

  ListenableFuture<Boolean> admit(
      BuildDriverKey key, ImmutableList<SkyWalkerDiscoveryCatalog.EventRow> events) {
    Identity identity = identity(key);
    return submit(
        () ->
            transaction(
                () -> {
                  SkyWalkerDiscoveryCatalog.appendEvents(connection, events);
                  try (var statement =
                      connection.prepareStatement(
                          "INSERT OR IGNORE INTO admitted(label,explicit) VALUES (?,?)")) {
                    statement.setString(1, identity.label());
                    statement.setInt(2, identity.explicitlyRequested() ? 1 : 0);
                    return statement.executeUpdate() == 1;
                  }
                }));
  }

  ListenableFuture<Void> enqueueVisits(
      ImmutableList<SkyWalkerDiscoveryCatalog.Visit> visits,
      @Nullable SkyWalkerDiscoveryCatalog.Visit completedDirectory) {
    return submit(
        () ->
            transaction(
                () -> {
                  SkyWalkerDiscoveryCatalog.enqueue(connection, visits);
                  if (completedDirectory != null) {
                    SkyWalkerDiscoveryCatalog.directoryVisited(
                        connection, completedDirectory, true);
                  }
                  return null;
                }));
  }

  ListenableFuture<SkyWalkerDiscoveryCatalog.ClaimedVisit> nextVisit() {
    return submit(() -> transaction(() -> SkyWalkerDiscoveryCatalog.poll(connection)));
  }

  ListenableFuture<Void> appendEvents(ImmutableList<SkyWalkerDiscoveryCatalog.EventRow> events) {
    return submit(
        () ->
            transaction(
                () -> {
                  SkyWalkerDiscoveryCatalog.appendEvents(connection, events);
                  return null;
                }));
  }

  ListenableFuture<Void> finishPackage(
      String fragment, ImmutableList<SkyWalkerDiscoveryCatalog.EventRow> events) {
    return submit(
        () ->
            transaction(
                () -> {
                  SkyWalkerDiscoveryCatalog.appendEvents(connection, events);
                  SkyWalkerDiscoveryCatalog.packageVisited(connection, fragment, true);
                  return null;
                }));
  }

  ListenableFuture<SkyWalkerDiscoveryCatalog.DiscoveryEvents> discoveryEvents(
      ImmutableList<String> patterns, RepositoryMapping mapping) {
    return submit(() -> SkyWalkerDiscoveryCatalog.events(connection, patterns, mapping));
  }

  private <T> T transaction(Callable<T> operation) throws Exception {
    connection.setAutoCommit(false);
    Throwable primaryFailure = null;
    try {
      T result = operation.call();
      connection.commit();
      return result;
    } catch (Exception | Error failure) {
      primaryFailure = failure;
      try {
        connection.rollback();
      } catch (SQLException cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    } finally {
      try {
        connection.setAutoCommit(true);
      } catch (SQLException cleanupFailure) {
        if (primaryFailure == null) {
          throw cleanupFailure;
        }
        primaryFailure.addSuppressed(cleanupFailure);
      }
    }
  }

  @Override
  public ListenableFuture<Boolean> contains(SkyKey key) {
    Identity identity = identity(key);
    return submit(
        () -> {
          try (var statement =
              connection.prepareStatement(
                  "SELECT completed FROM admitted WHERE label=? AND explicit=?")) {
            statement.setString(1, identity.label());
            statement.setInt(2, identity.explicitlyRequested() ? 1 : 0);
            try (var row = statement.executeQuery()) {
              return row.next() && row.getInt(1) == 1;
            }
          }
        });
  }

  @Override
  public ListenableFuture<Void> record(SkyKey key) {
    Identity identity = identity(key);
    return submit(
        () -> {
          try (var statement =
              connection.prepareStatement(
                  "UPDATE admitted SET completed=1 WHERE label=? AND explicit=?")) {
            statement.setString(1, identity.label());
            statement.setInt(2, identity.explicitlyRequested() ? 1 : 0);
            if (statement.executeUpdate() != 1) {
              throw new IOException("Cannot complete an unadmitted SkyWalker target");
            }
          }
          // Auto-commit plus synchronous=FULL completes before this future becomes successful.
          return null;
        });
  }

  private Identity identity(SkyKey key) {
    checkState(key instanceof BuildDriverKey, "Only BuildDriver completion receipts are supported");
    BuildDriverKey driver = (BuildDriverKey) key;
    Label label = driver.getActionLookupKey().getLabel();
    checkState(
        label != null && label.getRepository().isMain(), "Expected a main-repository target");
    checkState(
        driver.equals(reconstruct(label, driver.isExplicitlyRequested()))
            && !driver.isTopLevelAspectDriver()
            && !driver.keepGoing()
            && driver.shouldSkipIncompatibleExplicitTargets() == skipIncompatibleExplicitTargets
            && driver.isExtraActionTopLevelOnly() == extraActionTopLevelOnly,
        "Driver identity differs from the invocation's fixed context");
    return new Identity(label.getCanonicalForm(), driver.isExplicitlyRequested());
  }

  private BuildDriverKey reconstruct(Label label, boolean explicit) {
    return BuildDriverKey.ofConfiguredTarget(
        ConfiguredTargetKey.builder().setLabel(label).setConfigurationKey(configuration).build(),
        artifactContext,
        explicit,
        skipIncompatibleExplicitTargets,
        extraActionTopLevelOnly,
        false);
  }

  /** Blocking, interruptible final-result handoff. Never called from a SkyFunction compute. */
  ImmutableList<BuildDriverKey> requestedKeys() throws InterruptedException {
    ListenableFuture<ImmutableList<BuildDriverKey>> future =
        submit(
            () -> {
              ImmutableList.Builder<BuildDriverKey> result = ImmutableList.builder();
              try (var statement = connection.createStatement();
                  var rows =
                      statement.executeQuery(
                          "SELECT label,explicit FROM admitted ORDER BY sequence")) {
                while (rows.next()) {
                  result.add(
                      reconstruct(Label.parseCanonical(rows.getString(1)), rows.getInt(2) != 0));
                }
              }
              return result.build();
            });
    try {
      return future.get();
    } catch (ExecutionException e) {
      throw new IllegalStateException("Cannot read final SkyWalker target catalog", e.getCause());
    }
  }

  synchronized boolean isClosedForTesting() {
    return closed;
  }

  synchronized void setCleanupHookForTesting(Callable<Void> hook) {
    checkState(!closing, "Cleanup already started");
    cleanupHook = hook;
  }

  @Override
  public void close() {
    boolean retry;
    synchronized (this) {
      if (closed) {
        return;
      }
      retry = closing;
      closing = true;
    }
    // Executor termination holds its own main lock before calling cleanupResources(). Never
    // acquire that lock while holding this store's monitor, including on a concurrent retry.
    io.shutdown();
    if (!Uninterruptibles.awaitTerminationUninterruptibly(io, 30, TimeUnit.SECONDS)) {
      throw new IllegalStateException("Invocation receipt I/O did not quiesce");
    }
    if (retry) {
      cleanupResources();
    }
    synchronized (this) {
      if (cleanupFailure != null) {
        throw new IllegalStateException(
            "Cannot close SkyWalker invocation receipts", cleanupFailure);
      }
      checkState(closed, "Invocation receipt cleanup did not finish");
    }
  }

  private synchronized void cleanupResources() {
    if (closed) {
      return;
    }
    try {
      cleanupHook.call();
      if (connection != null) {
        connection.close();
        connection = null;
      }
      if (ownsDatabase) {
        Files.deleteIfExists(database.resolveSibling(database.getFileName() + "-wal"));
        Files.deleteIfExists(database.resolveSibling(database.getFileName() + "-shm"));
        Files.deleteIfExists(database);
      }
      cleanupFailure = null;
      closed = true;
    } catch (Exception e) {
      cleanupFailure = e;
    }
  }
}
