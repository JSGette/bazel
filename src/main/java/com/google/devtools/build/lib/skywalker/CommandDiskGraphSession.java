// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.InMemoryGraph;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
import javax.annotation.Nullable;

/**
 * One fresh command's disk graph and bounded opaque native-object registry.
 *
 * <p>The evaluator and final command observers have separate ownership. Releasing the evaluator
 * cannot invalidate final observers' native aliases. Only {@link #finishCommand} permanently
 * discards the graph, after its evaluator lease has retired. Failed cleanup retains this same
 * session for retry. No file, object handle, or semantic graph is adopted by another command.
 *
 * <p>The root ledger reserves graph-buffer and registry capacity, plus any ordinary action pager
 * buffers and store pending capacity, before use. Native pin weights are declared units; the
 * transitive native heap, JDBC heap, and overall process heap are not measured or qualified by this
 * session.
 */
public final class CommandDiskGraphSession {
  public static final long DEFAULT_BUDGET_BYTES = 256L << 20;
  public static final long MINIMUM_BUDGET_BYTES = 64L << 20;
  public static final long ACTION_STORE_PENDING_BYTES = 16L << 20;
  private static final BoundedOpaqueGraphCodec.Limits OPAQUE_LIMITS =
      new BoundedOpaqueGraphCodec.Limits(32768, 32768, 32768, 1024);
  private final Path parent;
  private final ByteBudget budget;
  @Nullable private final ActionPaging actionPaging;
  @Nullable private Path directory;
  @Nullable private ByteBudget.Lease graphCapacity;
  @Nullable private ByteBudget.Lease registryCapacity;
  @Nullable private ByteBudget.Lease actionCapacity;
  @Nullable private ByteBudget actionBuffers;
  @Nullable private SkyWalkerActionValuePager actionPager;
  @Nullable private SqliteCompletionStore actionStore;
  @Nullable private SqliteCompletionStore.OpenFailure failedActionOpen;
  @Nullable private ThreadPoolExecutor actionIo;
  @Nullable private BoundedOpaqueGraphCodec codec;
  @Nullable private DiskBackedProcessableGraph graph;
  @Nullable private DiskBackedProcessableGraph.OpenFailure failedOpen;
  @Nullable private DiskBackedProcessableGraph.Snapshot lastGraphSnapshot;
  private boolean openAttempted;
  private boolean evaluatorClaimed;
  private boolean evaluatorReleased;
  private boolean closing;
  private boolean retirementRunning;
  private boolean closed;

  public record Snapshot(
      long declaredBudgetBytes,
      long reservedCapacityBytes,
      boolean evaluatorClaimed,
      boolean evaluatorReleased,
      boolean closing,
      boolean closed,
      @Nullable BoundedOpaqueGraphCodec.Snapshot opaque,
      @Nullable DiskBackedProcessableGraph.Snapshot graph,
      @Nullable ByteBudget.Snapshot actionBuffers,
      long declaredActionStorePendingBytes,
      @Nullable SkyWalkerActionValuePager.Snapshot actions) {}

  /** Only ordinary immutable action payloads; rich/native analysis payloads remain unsupported. */
  public record ActionPaging(
      FileSystem fileSystem, long bufferBytes, long encodedResidentTargetBytes) {
    public ActionPaging {
      java.util.Objects.requireNonNull(fileSystem);
      if (bufferBytes < (8L << 20) || encodedResidentTargetBytes < 0) {
        throw new IllegalArgumentException("Invalid ordinary command action-paging limits");
      }
    }
  }

  /** Construction allocates no graph resources; retain this owner before calling {@link #open}. */
  public CommandDiskGraphSession(Path parent, long budgetBytes) {
    this(parent, budgetBytes, null);
  }

  public CommandDiskGraphSession(
      Path parent, long budgetBytes, @Nullable ActionPaging actionPaging) {
    if (budgetBytes < MINIMUM_BUDGET_BYTES || budgetBytes > (4L << 30)) {
      throw new IllegalArgumentException(
          "Command disk graph declared budget must be between 67108864 and 4294967296 bytes");
    }
    if (actionPaging != null
        && actionPaging.bufferBytes()
            > budgetBytes - MINIMUM_BUDGET_BYTES - ACTION_STORE_PENDING_BYTES) {
      throw new IllegalArgumentException(
          "Command disk graph budget must also admit its action buffers and 16777216 store pending"
              + " bytes, in addition to 67108864 graph/opaque bytes");
    }
    this.parent = parent;
    this.actionPaging = actionPaging;
    budget = new ByteBudget(budgetBytes);
  }

  /** A failed open is terminal for installation; the retained session must finish cleanup. */
  public synchronized void open() throws IOException {
    if (openAttempted || closing || closed) {
      throw new IOException("Command disk graph cannot reopen or retry installation");
    }
    openAttempted = true;
    long actionBytes =
        actionPaging == null ? 0 : actionPaging.bufferBytes() + ACTION_STORE_PENDING_BYTES;
    long graphAndRegistryBytes = budget.snapshot().limitBytes() - actionBytes;
    long graphBytes = graphAndRegistryBytes / 2;
    long registryBytes = graphAndRegistryBytes - graphBytes;
    graphCapacity = budget.tryAcquire(graphBytes);
    registryCapacity = budget.tryAcquire(registryBytes);
    if (actionPaging != null) {
      actionCapacity = budget.tryAcquire(actionBytes);
      actionBuffers = actionCapacity.subBudget(actionPaging.bufferBytes());
    }
    codec = new BoundedOpaqueGraphCodec(registryCapacity.subBudget(registryBytes), OPAQUE_LIMITS);
    Files.createDirectories(parent);
    directory = Files.createTempDirectory(parent, "command-opaque-");
    if (actionPaging != null) {
      // The store's separate finite pending ledger is covered by actionCapacity. Pager operations
      // use the root-backed sub-budget, including their already admitted staged store copies.
      try {
        actionStore =
            SqliteCompletionStore.open(
                directory.resolve("action-values.sqlite"), ACTION_STORE_PENDING_BYTES, 1024);
      } catch (SqliteCompletionStore.OpenFailure failure) {
        failedActionOpen = failure;
        throw failure;
      }
      actionIo =
          new ThreadPoolExecutor(
              2,
              2,
              0,
              SECONDS,
              new ArrayBlockingQueue<>(64),
              Thread.ofPlatform().daemon(true).name("skywalker-command-action-store-", 0).factory(),
              new ThreadPoolExecutor.AbortPolicy());
      actionPager =
          new SkyWalkerActionValuePager(
              actionStore,
              actionPaging.fileSystem(),
              actionIo,
              "command-disk-" + UUID.randomUUID(),
              1 << 20,
              actionBuffers);
      actionPager.setEncodedResidentTargetBytes(actionPaging.encodedResidentTargetBytes());
    }
    try {
      graph =
          new DiskBackedProcessableGraph(
              directory.resolve("graph.sqlite"),
              codec,
              new DiskBackedProcessableGraph.Limits(graphBytes, 65536, 64),
              new DiskBackedProcessableGraph.GrowthLimits(
                  4096, 65536, 65536, 65536, 65536, 4L << 20),
              actionPager == null ? null : new NativeActionGraphAdapter(actionPager));
    } catch (DiskBackedProcessableGraph.OpenFailure failure) {
      // Constructor failure can still own a JDBC connection whose first close failed. Retain
      // that exact checked owner before the failure crosses any evaluator/command boundary.
      failedOpen = failure;
      throw failure;
    }
  }

  public synchronized InMemoryGraph graph() {
    if (graph == null || closing || closed) {
      throw new IllegalStateException("Command disk graph is not available");
    }
    return graph;
  }

  /** The exact evaluator lease, never a callback through a mutable global backend selector. */
  public synchronized EvaluatorLease claimEvaluator() {
    if (graph == null || evaluatorClaimed || closing || closed) {
      throw new IllegalStateException("Command disk graph evaluator ownership is unavailable");
    }
    evaluatorClaimed = true;
    return new EvaluatorLease();
  }

  public final class EvaluatorLease implements AutoCloseable {
    private EvaluatorLease() {}

    @Override
    public void close() {
      synchronized (CommandDiskGraphSession.this) {
        // The evaluator already quiesced evaluation and retired all of its value leases. The
        // command owner still pins opaque objects until every final observer has finished.
        evaluatorReleased = true;
      }
    }
  }

  public synchronized boolean evaluatorReleased() {
    return evaluatorReleased;
  }

  public synchronized boolean evaluatorClaimed() {
    return evaluatorClaimed;
  }

  @Nullable
  public synchronized SkyWalkerActionValuePager actionPager() {
    return actionPager;
  }

  /** Shared declared buffer domain for optional command observers as well as the owned pager. */
  @Nullable
  public synchronized ByteBudget actionPagingBudget() {
    return actionBuffers;
  }

  /** Validates late BuildTool configuration against the exact pre-sync admitted owner. */
  public synchronized void validateActionPaging(
      boolean enabled, boolean runfiles, long encodedResidentTargetBytes) throws IOException {
    if (closing
        || closed
        || runfiles
        || enabled != (actionPaging != null)
        || (actionPaging != null
            && encodedResidentTargetBytes != actionPaging.encodedResidentTargetBytes())) {
      throw new IOException("Command disk action paging differs from its pre-sync admission");
    }
  }

  public synchronized void validatePagingBudget(long bytes) throws IOException {
    if (closing || closed || (actionPaging != null && bytes != actionPaging.bufferBytes())) {
      throw new IOException("Command disk action paging differs from its pre-sync admission");
    }
  }

  public synchronized Snapshot snapshot() {
    if (graph != null && !closing) {
      lastGraphSnapshot = graph.snapshot();
    }
    return new Snapshot(
        budget.snapshot().limitBytes(),
        budget.snapshot().usedBytes(),
        evaluatorClaimed,
        evaluatorReleased,
        closing,
        closed,
        codec == null ? null : codec.snapshot(),
        lastGraphSnapshot,
        actionBuffers == null ? null : actionBuffers.snapshot(),
        actionPaging == null ? 0 : ACTION_STORE_PENDING_BYTES,
        actionPager == null ? null : actionPager.snapshot());
  }

  /** Called after final observers; resources and reservations survive any failed cleanup. */
  public void finishCommand() throws IOException {
    synchronized (this) {
      if (closed) {
        return;
      }
      if (retirementRunning) {
        throw new IOException("Command disk graph retirement is already running; owner retained");
      }
      if (evaluatorClaimed && !evaluatorReleased) {
        throw new IOException("Command disk graph still has an evaluator owner");
      }
      closing = true;
      retirementRunning = true;
    }
    try {
      // No coordinator wait, store close, or budget refund runs under the session monitor. Their
      // completion listeners may reenter this exact owner's accessors on the I/O thread.
      finishResources();
      synchronized (this) {
        closed = true;
      }
    } finally {
      synchronized (this) {
        retirementRunning = false;
      }
    }
  }

  private void finishResources() throws IOException {
    if (failedOpen != null) {
      failedOpen.close();
      failedOpen = null;
    }
    if (failedActionOpen != null) {
      failedActionOpen.close();
      failedActionOpen = null;
    }
    if (graph != null) {
      try {
        graph.discardAndClose();
      } catch (IOException failure) {
        if (actionPager == null) {
          throw failure;
        }
        // Terminal discard can initiate asynchronous descriptor/read-pin retirement. Wait only
        // on this coordinator thread, outside the graph monitor, then retry the exact graph once.
        // A failed fence or repeated close leaves this entire session owned for a later retry.
        try {
          Uninterruptibles.getUninterruptibly(graph.whenExternalOperationsComplete(), 30, SECONDS);
        } catch (ExecutionException | TimeoutException cleanupFailure) {
          var incomplete =
              new IOException("Command disk graph external retirement is incomplete", failure);
          incomplete.addSuppressed(cleanupFailure);
          throw incomplete;
        }
        graph.discardAndClose();
      }
    }
    retireActions();
    if (actionBuffers != null && actionBuffers.snapshot().usedBytes() != 0) {
      throw new IOException("Command action buffers remain owned after I/O retirement");
    }
    if (codec != null) {
      codec.close();
    }
    if (directory != null) {
      for (String name :
          List.of(
              "graph.sqlite-wal",
              "graph.sqlite-shm",
              "graph.sqlite",
              "action-values.sqlite-wal",
              "action-values.sqlite-shm",
              "action-values.sqlite",
              "action-values.sqlite.owner")) {
        Files.deleteIfExists(directory.resolve(name));
      }
      Files.delete(directory);
      directory = null;
    }
    if (registryCapacity != null) {
      registryCapacity.close();
    }
    if (graphCapacity != null) {
      graphCapacity.close();
    }
    if (actionCapacity != null) {
      actionCapacity.close();
    }
  }

  /** Package-local fault boundary for actual publication/retirement tests, never a second owner. */
  synchronized SqliteCompletionStore actionStoreForTesting() {
    return java.util.Objects.requireNonNull(actionStore);
  }

  private void retireActions() throws IOException {
    if (actionPager != null) {
      actionPager.close();
    }
    if (actionIo != null) {
      actionIo.shutdown();
      boolean interrupted = Thread.interrupted();
      try {
        long deadline = System.nanoTime() + SECONDS.toNanos(30);
        while (!actionIo.isTerminated()) {
          long remaining = deadline - System.nanoTime();
          if (remaining <= 0) {
            throw new IOException("Command action I/O is still owned; retry retirement");
          }
          try {
            actionIo.awaitTermination(remaining, NANOSECONDS);
          } catch (InterruptedException e) {
            interrupted = true;
          }
        }
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
    if (actionPager != null) {
      actionPager.finishRetirement();
    }
    if (actionStore != null) {
      actionStore.close();
    }
  }

  /**
   * Exact backend access for finite failure/lifetime tests; production code uses {@link #graph}.
   */
  public synchronized DiskBackedProcessableGraph backendForTesting() {
    if (graph == null) {
      throw new IllegalStateException("Command disk graph was not opened");
    }
    return graph;
  }
}
