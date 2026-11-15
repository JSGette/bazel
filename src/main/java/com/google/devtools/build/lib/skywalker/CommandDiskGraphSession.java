// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.InMemoryGraph;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.annotation.Nullable;

/**
 * One fresh command's disk graph and bounded opaque native-object registry.
 *
 * <p>The evaluator and final command observers have separate ownership. Releasing the evaluator
 * cannot invalidate final observers' native aliases. Only {@link #finishCommand} permanently
 * discards the graph, after its evaluator lease has retired. Failed cleanup retains this same
 * session for retry. No file, object handle, or semantic graph is adopted by another command.
 *
 * <p>The root ledger reserves both graph-buffer capacity and registry capacity before use. Native
 * pin weights are declared units; the transitive native heap, JDBC heap, and overall process heap
 * are not measured or qualified by this session.
 */
public final class CommandDiskGraphSession {
  public static final long DEFAULT_BUDGET_BYTES = 256L << 20;
  public static final long MINIMUM_BUDGET_BYTES = 64L << 20;
  private static final BoundedOpaqueGraphCodec.Limits OPAQUE_LIMITS =
      new BoundedOpaqueGraphCodec.Limits(32768, 32768, 32768, 1024);
  private final Path parent;
  private final ByteBudget budget;
  @Nullable private Path directory;
  @Nullable private ByteBudget.Lease graphCapacity;
  @Nullable private ByteBudget.Lease registryCapacity;
  @Nullable private BoundedOpaqueGraphCodec codec;
  @Nullable private DiskBackedProcessableGraph graph;
  @Nullable private DiskBackedProcessableGraph.OpenFailure failedOpen;
  @Nullable private DiskBackedProcessableGraph.Snapshot lastGraphSnapshot;
  private boolean openAttempted;
  private boolean evaluatorClaimed;
  private boolean evaluatorReleased;
  private boolean closing;
  private boolean closed;

  public record Snapshot(
      long declaredBudgetBytes,
      long reservedCapacityBytes,
      boolean evaluatorClaimed,
      boolean evaluatorReleased,
      boolean closing,
      boolean closed,
      @Nullable BoundedOpaqueGraphCodec.Snapshot opaque,
      @Nullable DiskBackedProcessableGraph.Snapshot graph) {}

  /** Construction allocates no graph resources; retain this owner before calling {@link #open}. */
  public CommandDiskGraphSession(Path parent, long budgetBytes) {
    if (budgetBytes < MINIMUM_BUDGET_BYTES || budgetBytes > (4L << 30)) {
      throw new IllegalArgumentException(
          "Command disk graph declared budget must be between 67108864 and 4294967296 bytes");
    }
    this.parent = parent;
    budget = new ByteBudget(budgetBytes);
  }

  /** A failed open is terminal for installation; the retained session must finish cleanup. */
  public synchronized void open() throws IOException {
    if (openAttempted || closing || closed) {
      throw new IOException("Command disk graph cannot reopen or retry installation");
    }
    openAttempted = true;
    long graphBytes = budget.snapshot().limitBytes() / 2;
    long registryBytes = budget.snapshot().limitBytes() - graphBytes;
    graphCapacity = budget.tryAcquire(graphBytes);
    registryCapacity = budget.tryAcquire(registryBytes);
    codec = new BoundedOpaqueGraphCodec(registryCapacity.subBudget(registryBytes), OPAQUE_LIMITS);
    Files.createDirectories(parent);
    directory = Files.createTempDirectory(parent, "command-opaque-");
    try {
      graph =
          new DiskBackedProcessableGraph(
              directory.resolve("graph.sqlite"),
              codec,
              new DiskBackedProcessableGraph.Limits(graphBytes, 65536, 64),
              new DiskBackedProcessableGraph.GrowthLimits(
                  4096, 65536, 65536, 65536, 65536, 4L << 20));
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
        lastGraphSnapshot);
  }

  /** Called after final observers; resources and reservations survive any failed cleanup. */
  public synchronized void finishCommand() throws IOException {
    if (closed) {
      return;
    }
    if (evaluatorClaimed && !evaluatorReleased) {
      throw new IOException("Command disk graph still has an evaluator owner");
    }
    closing = true;
    if (failedOpen != null) {
      failedOpen.close();
      failedOpen = null;
    }
    if (graph != null) {
      // Raw-values mode has no external reference transport. A failed physical close is retried
      // through this exact graph object; do not clear the registry or refund buffers first.
      graph.discardAndClose();
    }
    if (codec != null) {
      codec.close();
    }
    if (directory != null) {
      for (String name : List.of("graph.sqlite-wal", "graph.sqlite-shm", "graph.sqlite")) {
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
    closed = true;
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
