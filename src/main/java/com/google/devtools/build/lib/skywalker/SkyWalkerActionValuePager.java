// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphRecord;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.annotation.Nullable;

/**
 * Payload paging for completed supported actions in an authoritative live native graph.
 *
 * <p>The graph keeps its keys, versions, edges, and invalidation state. Durable records bind an
 * immutable typed payload to this runtime generation; they are not independently reusable build
 * completion certificates. This class never looks up old semantic candidates after restart.
 *
 * <p>Registration and reference access never perform I/O. Encoding, publication and hydration run
 * on the supplied asynchronous executor. Eviction requires durable publication, native graph
 * acknowledgement and no active leases. Optional pressure eviction uses a soft target for the
 * encoded size of resident payloads, not their Java heap size. Pending serialization, unpublished
 * values, active leases and hydration handoffs can keep residency above that target.
 *
 * <p>A hydrated value is protected until its first acquisition transfers that protection into a
 * lease. The readiness-only reference API does not identify individual consumers, so this provides
 * progress for the first acquisition in each hydration round, not fairness between all waiters.
 * Abandoned readiness can leave protected pressure debt until acquisition or handle retirement.
 *
 * <p>Buffer accounting reserves three maximum-sized byte arrays plus a 16 KiB allowance per
 * operation. This covers the fixed encoder, its returned copy and the store's staged copy, or the
 * store read buffer and decoder copy. Publication borrows its staging allowance from that admitted
 * reservation. It does not measure native graph memory, codec memo tables, decoded objects,
 * JDBC/native caches, executor queues, or caller-retained values. The separately enabled finite
 * runfiles strategy additionally reserves its declared codec/reconstruction workspace from this
 * same root, plus a fixed retained authority allowance. Its original result stays private until
 * admission and durable publication succeed; live native producer aliases remain caller-owned.
 */
public final class SkyWalkerActionValuePager implements AutoCloseable {
  private static final Cleaner CLEANER = Cleaner.create();
  private static final AtomicLong NEXT_GENERATION = new AtomicLong();
  private static final int MAX_NATIVE_KEY_BYTES = 4096;
  private final Services services;
  private final String commandId;
  private final FileSystem fileSystem;
  private final UUID runtimeEpoch = UUID.randomUUID();
  @Nullable private UUID graphDatabaseId;
  private final Map<ActionLookupData, Handle> current = new HashMap<>();

  public SkyWalkerActionValuePager(
      SqliteCompletionStore store,
      FileSystem fileSystem,
      Executor ioExecutor,
      String commandId,
      int maxPayloadBytes,
      long bufferBudgetBytes) {
    this(
        store,
        fileSystem,
        ioExecutor,
        commandId,
        maxPayloadBytes,
        new ByteBudget(bufferBudgetBytes));
  }

  /** Shares one buffer ledger with other native pagers using the same graph lifetime. */
  public SkyWalkerActionValuePager(
      SqliteCompletionStore store,
      FileSystem fileSystem,
      Executor ioExecutor,
      String commandId,
      int maxPayloadBytes,
      ByteBudget bufferBudget) {
    if (commandId.isEmpty() || commandId.getBytes(StandardCharsets.UTF_8).length > 1024) {
      throw new IllegalArgumentException("command identity must contain 1..1024 UTF-8 bytes");
    }
    if (maxPayloadBytes < 1024 || maxPayloadBytes > 32 * 1024 * 1024) {
      throw new IllegalArgumentException("action page limit must be between 1 KiB and 32 MiB");
    }
    if (bufferBudget.snapshot().limitBytes() < operationCharge(maxPayloadBytes)) {
      throw new IllegalArgumentException("buffer budget cannot admit one action page operation");
    }
    this.commandId = commandId;
    this.fileSystem = fileSystem;
    services =
        new Services(
            store,
            new ActionExecutionValuePageCodec(fileSystem),
            ioExecutor,
            maxPayloadBytes,
            bufferBudget);
  }

  /**
   * Returns null for an explicitly unsupported value; otherwise returns the canonical live handle.
   */
  @Nullable
  public Handle register(ActionLookupData key, ActionExecutionValue value) {
    Handle handle;
    IOException admissionFailure = null;
    synchronized (this) {
      if (services.closed) {
        throw new IllegalStateException("action pager is closed");
      }
      String reason = services.codec.unsupportedReason(key, value);
      boolean rich =
          services.registerRunfiles
              && value.getRichArtifactData() instanceof RunfilesArtifactValue runfiles
              && runfiles.serializationData().files().size()
                  <= java.util.Objects.requireNonNull(services.runfiles).profile().shape().files()
              && runfiles.serializationData().trees().isEmpty()
              && runfiles.serializationData().filesets().isEmpty();
      if (reason != null && !rich) {
        services.unsupported.incrementAndGet();
        synchronized (services.unsupportedReasons) {
          services.unsupportedReasons.merge(reason, 1L, Long::sum);
        }
        return null;
      }
      Handle existing = current.get(key);
      if (existing != null && existing.hasResidentIdentity(value)) {
        return existing;
      }
      long generation = NEXT_GENERATION.updateAndGet(Math::incrementExact);
      ActionRunfilesPaging.Ticket ticket = null;
      if (rich) {
        try {
          ticket = java.util.Objects.requireNonNull(services.runfiles).admit(generation);
        } catch (IOException failure) {
          admissionFailure = failure;
        }
      }
      handle = new Handle(services, key, value, commandId, generation, rich, ticket);
      current.put(key, handle);
      synchronized (services.handles) {
        services.handles.put(handle, Boolean.TRUE);
      }
    }
    if (admissionFailure != null) {
      handle.failed(false, admissionFailure);
    } else {
      services.submit(handle, false);
    }
    return handle;
  }

  /** Enabling requires explicit root capacity; disabling only stops new rich registrations. */
  public synchronized void configureRunfilesPaging(
      boolean enabled, Iterable<Class<? extends FragmentOptions>> optionClasses)
      throws IOException {
    configureRunfilesPaging(enabled, optionClasses, RunfilesAdmissionProfile.TINY_V1);
  }

  public synchronized void configureRunfilesPaging(
      boolean enabled,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      RunfilesAdmissionProfile profile)
      throws IOException {
    if (services.closed) {
      throw new IOException("Action pager is closed");
    }
    java.util.Objects.requireNonNull(profile);
    if (enabled && services.runfiles != null && services.runfiles.profile() != profile) {
      throw new IOException("Cannot change runfiles admission profile while its authority is live");
    }
    if (enabled && services.runfiles == null) {
      services.runfiles =
          new ActionRunfilesPaging(
              fileSystem, optionClasses, commandId, runtimeEpoch, services.buffers, profile);
    }
    services.registerRunfiles = enabled;
  }

  public synchronized boolean hasRunfilesAuthority() {
    return services.runfiles != null;
  }

  @Nullable
  public RunfilesAdmissionProfile runfilesProfile() {
    var runfiles = services.runfiles;
    return runfiles == null ? null : runfiles.profile();
  }

  /** A finite declared domain, not a measurement of native graph or decoded heap. */
  @Nullable
  public NativeRunfilesIdentityAdapter.Snapshot runfilesSnapshot() {
    var runfiles = services.runfiles;
    return runfiles == null ? null : runfiles.snapshot();
  }

  /** Bounded scalar observations; counts describe separate admission domains, not native heap. */
  @Nullable
  public NativeRunfilesIdentityAdapter.Measurement runfilesMeasurement() {
    var runfiles = services.runfiles;
    return runfiles == null ? null : runfiles.measurement();
  }

  /**
   * Fixed-page-cap metadata inspection; never requests a native value or scans ordinary handles.
   */
  public List<NativeRunfilesIdentityAdapter.PageCoverage> runfilesPageCoverage() {
    var runfiles = services.runfiles;
    return runfiles == null ? List.of() : runfiles.pageCoverage();
  }

  public record RunfilesTicketSnapshot(int current, int peak) {}

  @Nullable
  public RunfilesTicketSnapshot runfilesTicketSnapshot() {
    var runfiles = services.runfiles;
    return runfiles == null ? null : runfiles.ticketSnapshot();
  }

  /** Must follow graph discard and executor drain; failure keeps the authority owned for retry. */
  public void finishRetirement() throws IOException {
    var runfiles = services.runfiles;
    if (runfiles != null) {
      runfiles.close();
    }
  }

  /** Finds the current registration without triggering hydration. */
  @Nullable
  public synchronized Handle find(ActionLookupData key) {
    return current.get(key);
  }

  /** One pager belongs to exactly one graph database/runtime session; reopen is not reuse proof. */
  public UUID runtimeEpoch() {
    return runtimeEpoch;
  }

  /**
   * Binds this runtime to one durable graph identity. Independent adapters cannot allocate
   * colliding node incarnations through the same pager; reopening the same database preserves this
   * binding.
   */
  public synchronized void bindGraphDatabase(UUID graphDatabaseId) {
    java.util.Objects.requireNonNull(graphDatabaseId);
    if (services.closed) {
      throw new IllegalStateException("action pager is closed");
    }
    if (this.graphDatabaseId != null && !this.graphDatabaseId.equals(graphDatabaseId)) {
      throw new IllegalStateException("action pager is already bound to another graph database");
    }
    this.graphDatabaseId = graphDatabaseId;
  }

  public GraphOwner graphOwner(long nodeIncarnation, long valueGeneration) {
    return new GraphOwner(runtimeEpoch, nodeIncarnation, valueGeneration);
  }

  /**
   * Drops only the named registration generation; delayed retirement cannot remove a replacement.
   */
  public synchronized boolean detachRegistration(ActionLookupData key, long expectedGeneration) {
    Handle handle = current.get(key);
    if (handle == null || handle.generation() != expectedGeneration) {
      return false;
    }
    current.remove(key);
    return true;
  }

  /**
   * Commits payload ownership independently of its live handle. Publish the returned descriptor in
   * the graph only after this future succeeds; retire it explicitly when that graph value is
   * deleted.
   */
  public ListenableFuture<GraphRecord> retainForGraph(Handle handle, GraphOwner owner) {
    if (handle.rich) {
      return Futures.immediateFailedFuture(
          new IOException("Finite runfiles paging does not support disk-graph transport"));
    }
    if (handle.services != services || !runtimeEpoch.equals(owner.runtimeEpoch())) {
      return Futures.immediateFailedFuture(new IOException("foreign action graph runtime"));
    }
    final GraphNamespace namespace;
    synchronized (this) {
      if (graphDatabaseId == null) {
        return Futures.immediateFailedFuture(
            new IOException("graph ownership requires an explicit database binding"));
      }
      namespace = new GraphNamespace(runtimeEpoch, graphDatabaseId);
    }
    return services.graphOperation(
        handle.durableReady(),
        () -> {
          GraphRecord record;
          synchronized (handle) {
            if (handle.closed || handle.candidate == null || handle.nativeKey == null) {
              throw new IOException("action page retired before graph ownership");
            }
            record =
                new GraphRecord(
                    owner,
                    handle.candidate,
                    handle.nativeKey,
                    Math.toIntExact(handle.encodedBytes));
          }
          // bindGraphDatabase itself is nonblocking. Persist the exact original binding here,
          // on the I/O worker, before any durable owner can become an orphan after a crash.
          services.store.registerGraphNamespace(namespace);
          services.store.retainGraphOwner(record);
          return record;
        });
  }

  /** Reconstitutes a cold handle after exact same-runtime graph identity and key validation. */
  public ListenableFuture<Handle> restoreFromGraph(
      ActionLookupData key, GraphOwner expectedOwner, GraphRecord descriptor) {
    if (!runtimeEpoch.equals(expectedOwner.runtimeEpoch())
        || !expectedOwner.equals(descriptor.owner())
        || !commandId.equals(descriptor.candidate().key().snapshot())
        || !services.codec.identity().equals(descriptor.candidate().key().codec())
        || descriptor.encodedBytes() > services.maximumBytes) {
      return Futures.immediateFailedFuture(
          new IOException("action graph descriptor identity mismatch"));
    }
    return services.graphOperation(
        Futures.immediateVoidFuture(),
        () -> {
          Digest nativeKey = nativeKeyBinding(services, key);
          if (!nativeKey.equals(descriptor.nativeKey())) {
            throw new IOException("action graph descriptor native key mismatch");
          }
          Candidate candidate = descriptor.candidate();
          String semantic = candidate.key().semanticKey();
          if (!semantic.startsWith("action-page:")) {
            throw new IOException("invalid action graph payload generation");
          }
          long generation = Long.parseLong(semantic.substring("action-page:".length()));
          if (generation <= 0 || !semantic.equals("action-page:" + generation)) {
            throw new IOException("invalid action graph payload generation");
          }
          var pin = services.store.lookupGraphOwner(descriptor);
          Handle restored = null;
          try {
            restored = new Handle(services, key, null, commandId, generation);
            restored.nativeKey = nativeKey;
            restored.binding = binding(candidate.key(), generation, nativeKey);
            restored.validateBinding(candidate);
            restored.candidate = candidate;
            restored.encodedBytes = descriptor.encodedBytes();
            restored.serializationPending = false;
            restored.publishedToGraph = true;
            restored.retention.attach(candidate.key(), pin::close);
            synchronized (services.handles) {
              // close() marks the service closed before taking this monitor for its snapshot.
              // A racing restoration is either in that snapshot or fails without leaking a pin.
              if (services.closed) {
                throw new IOException("action pager closed during graph restoration");
              }
              services.handles.put(restored, Boolean.TRUE);
            }
            restored.durable.set(null);
            return restored;
          } catch (IOException | RuntimeException e) {
            pin.close();
            if (restored != null) {
              restored.close();
            }
            throw e;
          }
        });
  }

  /** Graph deletion releases only its exact descriptor; active handle/reader pins remain valid. */
  public ListenableFuture<Boolean> releaseFromGraph(GraphRecord descriptor) {
    if (!runtimeEpoch.equals(descriptor.owner().runtimeEpoch())) {
      return Futures.immediateFailedFuture(new IOException("foreign action graph runtime"));
    }
    return services.graphOperation(
        Futures.immediateVoidFuture(),
        () -> {
          boolean removed = services.store.releaseGraphOwner(descriptor);
          // A previous attempt may have deleted the owner before candidate retirement failed.
          // Exact identity plus the store's pin/owner checks protect replacement publications.
          services.store.remove(descriptor.candidate());
          return removed;
        });
  }

  /**
   * Cleans an unpublished prepare after its retain future has settled, including a failure after
   * SQL COMMIT. The original handle carries the exact binding even when no descriptor was returned.
   */
  public ListenableFuture<Void> discardForGraph(Handle handle, GraphOwner owner) {
    if (handle.services != services || !runtimeEpoch.equals(owner.runtimeEpoch())) {
      return Futures.immediateFailedFuture(new IOException("foreign action graph runtime"));
    }
    return services.graphOperation(
        Futures.immediateVoidFuture(),
        () -> {
          GraphRecord record;
          synchronized (handle) {
            if (handle.candidate == null || handle.nativeKey == null) {
              // Payload publication failed before graph ownership could be attempted.
              return null;
            }
            record =
                new GraphRecord(
                    owner,
                    handle.candidate,
                    handle.nativeKey,
                    Math.toIntExact(handle.encodedBytes));
          }
          services.store.releaseGraphOwner(record);
          services.store.remove(record.candidate());
          return null;
        });
  }

  private static Digest nativeKeyBinding(Services services, ActionLookupData key)
      throws IOException {
    return SqliteCompletionStore.digest(
        services.codec.encodeKey(key, MAX_NATIVE_KEY_BYTES), List.of());
  }

  private static byte[] binding(CandidateKey key, long generation, Digest nativeKey) {
    return ("SkyWalkerActionPayloadBindingV2\n"
            + key.snapshot()
            + "\n"
            + generation
            + "\n"
            + key.codec()
            + "\n"
            + nativeKey.hex())
        .getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Releases command-registration ownership, not graph ownership. Handles still retained by the
   * native graph or shared-action state remain usable, including in later commands with paging off.
   */
  public synchronized void detachRegistrationIndex() {
    current.clear();
  }

  /**
   * Sets the soft encoded-residency target. Zero is valid; {@link Long#MAX_VALUE} disables
   * automatic eviction (the default). Changing the target schedules bounded maintenance without
   * doing I/O.
   */
  public void setEncodedResidentTargetBytes(long targetBytes) {
    if (targetBytes < 0) {
      throw new IllegalArgumentException("encoded resident target must be nonnegative");
    }
    services.encodedResidentTargetBytes = targetBytes;
    services.schedulePressure();
  }

  public Snapshot snapshot() {
    long registered = 0;
    long resident = 0;
    long encodedResident = 0;
    long leasedEncodedResident = 0;
    long handoffEncodedResident = 0;
    long unpublishedEncodedResident = 0;
    long pendingSerialization = 0;
    long unmeasuredResident = 0;
    synchronized (services.handles) {
      for (Handle handle : services.handles.keySet()) {
        synchronized (handle) {
          registered++;
          if (handle.resident != null) {
            resident++;
            encodedResident += handle.encodedBytes;
            if (handle.readers != 0) {
              leasedEncodedResident += handle.encodedBytes;
            }
            if (handle.hydrationHandoff) {
              handoffEncodedResident += handle.encodedBytes;
            }
            if (handle.candidate == null || !handle.publishedToGraph) {
              unpublishedEncodedResident += handle.encodedBytes;
            }
            if (handle.serializationPending) {
              pendingSerialization++;
            }
            if (handle.encodedBytes == 0) {
              unmeasuredResident++;
            }
          }
        }
      }
    }
    return new Snapshot(
        services.serializations.get(),
        services.deserializations.get(),
        services.publications.get(),
        services.evictions.get(),
        resident,
        registered,
        services.unsupported.get(),
        services.failures.get(),
        encodedResident,
        services.buffers.snapshot().peakBytes(),
        services.synchronousColdReads.get(),
        services.encodedResidentTargetBytes,
        Math.max(0, encodedResident - services.encodedResidentTargetBytes),
        services.peakEncodedResidentBytes.get(),
        leasedEncodedResident,
        handoffEncodedResident,
        unpublishedEncodedResident,
        pendingSerialization,
        unmeasuredResident,
        services.pressureSweeps.get(),
        services.pressureCandidatesExamined.get(),
        services.pressureEvictions.get(),
        services.pressureSchedulingFailures.get(),
        services.queuedCandidates(),
        services.pendingCleanupKeys(),
        services.cleanupTasks.get(),
        services.cleanupRemovals.get(),
        services.cleanupDroppedKeys.get(),
        services.cleanupFailures.get(),
        services.cleanupSchedulingFailures.get());
  }

  public Map<String, Long> unsupportedReasons() {
    synchronized (services.unsupportedReasons) {
      return Map.copyOf(services.unsupportedReasons);
    }
  }

  /**
   * Cumulative operations plus current weakly tracked residency; encoded bytes are not heap size.
   * Residency categories can overlap. Values awaiting or failing serialization have unknown size
   * and are counted separately, not assigned an invented byte weight. Like other live metrics,
   * fields can reflect slightly different instants under concurrent access. Pending cleanup counts
   * queued keys plus an in-flight removal. Dropped cleanup keys are cumulative conservative disk
   * retention debt (including queue overflow, rejection, or an unconfirmed removal), not lost live
   * payloads; successful root removal does not itself collect orphaned chunks.
   */
  public record Snapshot(
      long serializations,
      long deserializations,
      long publications,
      long evictions,
      long residentHandles,
      long registeredHandles,
      long unsupportedValues,
      long failures,
      long encodedResidentBytes,
      long peakBufferBytes,
      long synchronousColdReads,
      long encodedResidentTargetBytes,
      long encodedResidentPressureDebtBytes,
      long peakEncodedResidentBytes,
      long leasedEncodedResidentBytes,
      long handoffProtectedEncodedResidentBytes,
      long unpublishedEncodedResidentBytes,
      long pendingSerializationHandles,
      long unmeasuredResidentHandles,
      long pressureSweeps,
      long pressureCandidatesExamined,
      long pressureEvictions,
      long pressureSchedulingFailures,
      long queuedEvictionCandidates,
      long pendingCleanupKeys,
      long cleanupTasks,
      long cleanupRemovals,
      long cleanupDroppedKeys,
      long cleanupFailures,
      long cleanupSchedulingFailures) {}

  /**
   * Only for graph discard/server shutdown, not command completion. The caller owns the store and
   * executor and must drain its executor before closing the store. This does not shut either down.
   */
  @Override
  public void close() {
    services.closed = true;
    detachRegistrationIndex();
    List<Handle> handles;
    synchronized (services.handles) {
      handles = new ArrayList<>(services.handles.keySet());
    }
    for (Handle handle : handles) {
      handle.close();
    }
    // Synchronizes with cleanup submission before the owner shuts down the supplied executor.
    services.scheduleCleanup();
  }

  private static long operationCharge(int maximumBytes) {
    return 3L * maximumBytes + 16384;
  }

  /**
   * A single native value generation. Static so a graph-retained handle cannot retain another
   * command's registration index. Completed futures carry no decoded value.
   */
  public static final class Handle implements SkyValueReference, AutoCloseable {
    private final Services services;
    private final ActionLookupData key;
    private final long generation;
    private final CandidateKey candidateKey;
    private final boolean rich;
    @Nullable private final ActionRunfilesPaging.Ticket runfilesTicket;
    @Nullable private byte[] binding;
    @Nullable private Digest nativeKey;
    private final Retention retention;
    private final WeakReference<Handle> pressureReference;
    private final Cleaner.Cleanable cleanable;
    private final SettableFuture<Void> durable = SettableFuture.create();
    @Nullable private ActionExecutionValue resident;
    @Nullable private Candidate candidate;
    @Nullable private SettableFuture<Void> loading;
    @Nullable private IOException loadFailure;
    private boolean publishedToGraph;
    private boolean hydrationHandoff;
    private boolean serializationPending = true;
    private boolean closed;
    private int readers;
    private long encodedBytes;

    private Handle(
        Services services,
        ActionLookupData key,
        @Nullable ActionExecutionValue value,
        String commandId,
        long generation) {
      this(services, key, value, commandId, generation, false, null);
    }

    private Handle(
        Services services,
        ActionLookupData key,
        @Nullable ActionExecutionValue value,
        String commandId,
        long generation,
        boolean rich,
        @Nullable ActionRunfilesPaging.Ticket runfilesTicket) {
      this.services = services;
      this.key = key;
      this.generation = generation;
      this.resident = value;
      this.rich = rich;
      this.runfilesTicket = runfilesTicket;
      candidateKey =
          new CandidateKey(
              "action-page:" + generation,
              commandId,
              rich
                  ? java.util.Objects.requireNonNull(services.runfiles).codecIdentity()
                  : services.codec.identity());
      pressureReference = new WeakReference<>(this, services.collectedHandles);
      retention = new Retention(services, pressureReference, runfilesTicket);
      cleanable = CLEANER.register(this, retention);
    }

    public ActionLookupData key() {
      return key;
    }

    public long generation() {
      return generation;
    }

    public synchronized boolean isResident() {
      return resident != null;
    }

    @Override
    public synchronized Residency residencyForDiagnostics() {
      if (closed || loadFailure != null) {
        return Residency.UNAVAILABLE;
      }
      return resident == null ? Residency.NONRESIDENT : Residency.RESIDENT;
    }

    private synchronized boolean hasResidentIdentity(ActionExecutionValue value) {
      return !closed && resident == value;
    }

    public ListenableFuture<Void> durableReady() {
      return Futures.nonCancellationPropagating(durable);
    }

    @Override
    @Nullable
    public synchronized ResidentLease acquireResident() {
      if (closed) {
        throw new UnavailableException("action page generation is closed", null);
      }
      if (loadFailure != null) {
        throw new UnavailableException("action page hydration failed", loadFailure);
      }
      if (resident == null || (rich && !durable.isDone())) {
        return null;
      }
      readers++;
      hydrationHandoff = false;
      return new ResidentLease(this, resident);
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      ListenableFuture<Void> result;
      synchronized (this) {
        if (closed) {
          return Futures.immediateFailedFuture(new IOException("action page generation is closed"));
        }
        if (loadFailure != null) {
          return Futures.immediateFailedFuture(loadFailure);
        }
        if (rich && !durable.isDone()) {
          return durableReady();
        }
        if (resident != null) {
          // Covers a hydration/eviction race between a caller's failed acquisition and request.
          hydrationHandoff = true;
          return Futures.immediateVoidFuture();
        }
        if (loading != null) {
          return Futures.nonCancellationPropagating(loading);
        }
        loading = SettableFuture.create();
        result = Futures.nonCancellationPropagating(loading);
      }
      services.submit(this, true);
      return result;
    }

    /** Counts a cold compatibility-path observation, not necessarily physical I/O. */
    @Override
    public ActionExecutionValue readBlocking() {
      synchronized (this) {
        if (resident == null) {
          services.synchronousColdReads.incrementAndGet();
        }
      }
      return (ActionExecutionValue) SkyValueReference.super.readBlocking();
    }

    @Override
    public void graphPublished(SkyKey publishedKey, Version version) {
      if (!key.equals(publishedKey)) {
        throw new IllegalArgumentException("action page published under a different native key");
      }
      java.util.Objects.requireNonNull(version);
      synchronized (this) {
        if (rich && (candidate == null || !durable.isDone() || loadFailure != null)) {
          throw new IllegalStateException("Runfiles value published before durable admission");
        }
        if (!closed) {
          publishedToGraph = true;
        }
      }
      services.eligibilityChanged(this);
    }

    /** No hidden decoding, disk access, action reexecution, or graph mutation. */
    public boolean tryEvict() {
      return evict(false);
    }

    // Called with this handle's monitor held. The pressure queue rechecks this at removal time.
    private boolean canEvict() {
      return !closed
          && publishedToGraph
          && candidate != null
          && readers == 0
          && !hydrationHandoff
          && resident != null;
    }

    private boolean evict(boolean pressure) {
      boolean evicted = false;
      synchronized (this) {
        if (canEvict() && (!pressure || services.hasPressure())) {
          resident = null;
          retention.setResidentBytes(0);
          services.evictions.incrementAndGet();
          if (pressure) {
            services.pressureEvictions.incrementAndGet();
          }
          evicted = true;
        }
      }
      services.eligibilityChanged(this);
      return evicted;
    }

    private synchronized ResidentLease acquireForPublication() throws IOException {
      if (closed || resident == null) {
        throw new IOException("Action publication is retired");
      }
      readers++;
      return new ResidentLease(this, resident);
    }

    private int maximumBytes() {
      return rich ? ActionRunfilesPaging.MAX_RECORD_BYTES : services.maximumBytes;
    }

    private byte[] bindingFor(Digest encodedKey) throws IOException {
      byte[] ordinary = binding(candidateKey, generation, encodedKey);
      if (!rich) {
        return ordinary;
      }
      var page = java.util.Objects.requireNonNull(runfilesTicket).descriptor();
      return (new String(ordinary, StandardCharsets.UTF_8)
              + "\nRunfilesPublicationV1\n"
              + page.pageId()
              + "\n"
              + page.candidate().hex()
              + "\n"
              + page.certificate().hex())
          .getBytes(StandardCharsets.UTF_8);
    }

    private void publish(ByteBudget stagingBudget, @Nullable ByteBudget workspace)
        throws IOException {
      try (ResidentLease lease = acquireForPublication()) {
        if (lease == null) {
          throw new IOException("action payload was removed before durable publication");
        }
        Digest encodedKey = nativeKeyBinding(services, key);
        byte[] bytes =
            rich
                ? java.util.Objects.requireNonNull(runfilesTicket)
                    .publish(
                        encodedKey, key, lease.value(), java.util.Objects.requireNonNull(workspace))
                    .bytes()
                : services.codec.encode(key, lease.value(), services.maximumBytes);
        byte[] bindingBytes = bindingFor(encodedKey);
        services.serializations.incrementAndGet();
        synchronized (this) {
          if (closed) {
            throw new IOException("action page retired during encoding");
          }
          serializationPending = false;
          encodedBytes = bytes.length;
          nativeKey = encodedKey;
          binding = bindingBytes;
          retention.setResidentBytes(encodedBytes);
        }
        try (var batch = services.store.newBatch(stagingBudget)) {
          var valueDigest = batch.put(bytes, List.of());
          // The store's chunk digest includes its typed framing; the adapter's candidate hashes
          // raw codec bytes. The binding records the latter and links the former as its child.
          var bindingDigest = batch.put(binding, List.of(valueDigest));
          var ready = batch.complete(candidateKey, valueDigest, bindingDigest);
          batch.commit();
          if (!retention.attach(ready.semanticReady().key(), ready::close)) {
            throw new IOException("action page retired during publication");
          }
          synchronized (this) {
            if (closed) {
              throw new IOException("action page retired during publication");
            }
            candidate = ready.semanticReady();
          }
        }
      }
      services.publications.incrementAndGet();
      durable.set(null);
      services.eligibilityChanged(this);
    }

    private void hydrate(
        @Nullable ByteBudget workspace,
        @Nullable ByteBudget readBudget,
        @Nullable ByteBudget bindingBudget)
        throws IOException {
      Candidate retained;
      synchronized (this) {
        if (closed || candidate == null) {
          throw new IOException("action page has no retained durable payload");
        }
        retained = candidate;
      }
      // These per-read guards reject oversized records before JDBC fetches their payload. The
      // operation's shared reservation separately covers the actual arrays and decoder copy.
      validateBinding(retained, bindingBudget);
      ActionExecutionValue decoded;
      try (var chunk =
          services.store.read(
              retained.value(),
              readBudget == null ? new ByteBudget(maximumBytes() + 128L) : readBudget)) {
        if (!chunk.children().isEmpty()) {
          throw new IOException("native action payload unexpectedly references other chunks");
        }
        byte[] bytes = new byte[chunk.bytes().remaining()];
        chunk.bytes().get(bytes);
        decoded =
            rich
                ? java.util.Objects.requireNonNull(runfilesTicket)
                    .restore(key, bytes, java.util.Objects.requireNonNull(workspace))
                : services.codec.decode(key, bytes);
      }
      SettableFuture<Void> completed;
      synchronized (this) {
        if (closed) {
          throw new IOException("action page retired during hydration");
        }
        resident = decoded;
        hydrationHandoff = true;
        retention.setResidentBytes(encodedBytes);
        completed = loading;
        loading = null;
      }
      services.deserializations.incrementAndGet();
      services.eligibilityChanged(this);
      completed.set(null);
    }

    private void validateBinding(Candidate retained) throws IOException {
      validateBinding(retained, null);
    }

    private synchronized long bindingReadAllowance() throws IOException {
      long bytes = java.util.Objects.requireNonNull(binding).length + 192L;
      if (bytes > 8192) {
        throw new IOException("Action binding exceeds fixed read allowance");
      }
      return bytes;
    }

    private void validateBinding(Candidate retained, @Nullable ByteBudget readBudget)
        throws IOException {
      byte[] expected = java.util.Objects.requireNonNull(binding);
      try (var certificate =
          services.store.read(
              retained.certificate(),
              readBudget == null ? new ByteBudget(expected.length + 192L) : readBudget)) {
        byte[] actual = new byte[certificate.bytes().remaining()];
        certificate.bytes().get(actual);
        if (!Arrays.equals(expected, actual)
            || !certificate.children().equals(List.of(retained.value()))) {
          throw new IOException("native action page binding mismatch");
        }
      }
    }

    private void failed(boolean hydration, IOException failure) {
      services.failures.incrementAndGet();
      SettableFuture<Void> completion;
      synchronized (this) {
        if (hydration) {
          loadFailure = failure;
          completion = loading;
          loading = null;
        } else {
          serializationPending = false;
          if (rich) {
            loadFailure = failure;
            resident = null;
            retention.setResidentBytes(0);
          }
          completion = durable;
        }
      }
      if (completion != null) {
        completion.setException(failure);
      }
      if (rich && !hydration) {
        cleanable.clean();
        // COMMIT may have succeeded before its confirmation failed. This exact session/generation
        // cannot name a replacement, and no graph can publish the failed gated reference.
        services.enqueueCleanup(candidateKey);
      }
    }

    @Override
    public void close() {
      SettableFuture<Void> pending;
      synchronized (this) {
        if (closed) {
          return;
        }
        closed = true;
        resident = null;
        retention.setResidentBytes(0);
        pending = loading;
        loading = null;
      }
      var failure = new IOException("action page generation retired");
      durable.setException(failure);
      if (pending != null) {
        pending.setException(failure);
      }
      boolean clean;
      synchronized (this) {
        clean = readers == 0;
      }
      if (clean) {
        cleanable.clean();
      }
      services.eligibilityChanged(this);
      services.forgetIfClosed(this);
    }
  }

  /** A short pin on the actual typed value, with no reference retained after close. */
  public static final class ResidentLease implements SkyValueReference.Lease {
    private final Handle handle;
    @Nullable private ActionExecutionValue value;

    private ResidentLease(Handle handle, ActionExecutionValue value) {
      this.handle = handle;
      this.value = value;
    }

    @Override
    public synchronized ActionExecutionValue value() {
      if (value == null) {
        throw new IllegalStateException("action value lease is closed");
      }
      return value;
    }

    @Override
    public void close() {
      synchronized (this) {
        if (value == null) {
          return;
        }
        value = null;
      }
      boolean clean;
      synchronized (handle) {
        handle.readers--;
        clean = handle.closed && handle.readers == 0;
      }
      if (clean) {
        handle.cleanable.clean();
      }
      handle.services.eligibilityChanged(handle);
      handle.services.forgetIfClosed(handle);
    }
  }

  /** Shared services contain only weak handle tracking, never an outer pager/registration index. */
  private static final class Services {
    private static final int PRESSURE_SWEEP_LIMIT = 32;
    private static final int CLEANUP_BATCH_LIMIT = 32;
    private static final int CLEANUP_QUEUE_LIMIT = 4096;
    private static final int GRAPH_OPERATION_LIMIT = 32;
    final SqliteCompletionStore store;
    final ActionExecutionValuePageCodec codec;
    final Executor executor;
    final int maximumBytes;
    final ByteBudget buffers;
    // Byte admission and executor admission are independent. A wide root can admit hundreds of
    // ordinary 1MiB pages, exceeding the production executor's 64 slots. Keep at most 32 admitted
    // operations queued/running, leaving room for the two coalesced maintenance tasks. Waiting
    // operations already own their full byte reservation (including fixed bookkeeping allowance).
    // This bounds submitted work, not the pre-existing graph/byte-waiter population.
    private final ByteBudget operationSlots = new ByteBudget(32);
    // Slot refunds can notify other admissions synchronously, including after executor rejection.
    // Trampoline these bounded, already byte-admitted callbacks instead of recursive resubmission.
    private final Executor admissionCallbacks =
        MoreExecutors.newSequentialExecutor(MoreExecutors.directExecutor());
    @Nullable volatile ActionRunfilesPaging runfiles;
    volatile boolean registerRunfiles;
    final Map<Handle, Boolean> handles = new WeakHashMap<>();
    final ReferenceQueue<Handle> collectedHandles = new ReferenceQueue<>();
    // At most one entry per handle. Neither the queue nor a queued sweep owns a decoded value.
    final LinkedHashSet<WeakReference<Handle>> candidates = new LinkedHashSet<>();
    final Map<String, Long> unsupportedReasons = new HashMap<>();
    final AtomicLong serializations = new AtomicLong();
    final AtomicLong deserializations = new AtomicLong();
    final AtomicLong publications = new AtomicLong();
    final AtomicLong evictions = new AtomicLong();
    final AtomicLong unsupported = new AtomicLong();
    final AtomicLong failures = new AtomicLong();
    final AtomicLong synchronousColdReads = new AtomicLong();
    final AtomicLong encodedResidentBytes = new AtomicLong();
    final AtomicLong peakEncodedResidentBytes = new AtomicLong();
    final AtomicLong pressureSweeps = new AtomicLong();
    final AtomicLong pressureCandidatesExamined = new AtomicLong();
    final AtomicLong pressureEvictions = new AtomicLong();
    final AtomicLong pressureSchedulingFailures = new AtomicLong();
    final AtomicLong cleanupTasks = new AtomicLong();
    final AtomicLong cleanupRemovals = new AtomicLong();
    final AtomicLong cleanupDroppedKeys = new AtomicLong();
    final AtomicLong cleanupFailures = new AtomicLong();
    final AtomicLong cleanupSchedulingFailures = new AtomicLong();
    final AtomicInteger graphOperations = new AtomicInteger();
    private final ArrayDeque<CandidateKey> cleanupKeys = new ArrayDeque<>();
    // Guarded by cleanupKeys. This shares at most one executor slot with paging/pressure work.
    private boolean cleanupScheduled;
    private int cleanupInFlight;
    private final ThreadLocal<InlineDispatch> cleanupDispatch = new ThreadLocal<>();
    volatile long encodedResidentTargetBytes = Long.MAX_VALUE;
    volatile boolean closed;
    // Guarded by candidates. There is at most one queued/running maintenance task.
    private boolean pressureScheduled;
    private final ThreadLocal<InlineDispatch> pressureDispatch = new ThreadLocal<>();

    Services(
        SqliteCompletionStore store,
        ActionExecutionValuePageCodec codec,
        Executor executor,
        int maximumBytes,
        ByteBudget buffers) {
      this.store = store;
      this.codec = codec;
      this.executor = executor;
      this.maximumBytes = maximumBytes;
      this.buffers = buffers;
    }

    <T> ListenableFuture<T> graphOperation(
        ListenableFuture<Void> prerequisite, Callable<T> operation) {
      if (closed) {
        return Futures.immediateFailedFuture(new IOException("action pager is closed"));
      }
      if (graphOperations.incrementAndGet() > GRAPH_OPERATION_LIMIT) {
        graphOperations.decrementAndGet();
        return Futures.immediateFailedFuture(
            new IOException("action graph operation capacity unavailable"));
      }
      SettableFuture<T> result = SettableFuture.create();
      prerequisite.addListener(
          () -> {
            try {
              Futures.getDone(prerequisite);
              submitGraphOperation(operation, result);
            } catch (ExecutionException | RuntimeException e) {
              graphOperations.decrementAndGet();
              result.setException(e);
            }
          },
          MoreExecutors.directExecutor());
      return Futures.nonCancellationPropagating(result);
    }

    private <T> void submitGraphOperation(Callable<T> operation, SettableFuture<T> result) {
      if (closed) {
        graphOperations.decrementAndGet();
        result.setException(new IOException("action pager is closed"));
        return;
      }
      long charge = operationCharge(maximumBytes);
      var reservation = buffers.tryAcquire(charge);
      if (reservation == null) {
        buffers
            .whenAvailable(charge)
            .addListener(
                () -> submitGraphOperation(operation, result), MoreExecutors.directExecutor());
        return;
      }
      executeAdmitted(
          () -> {
            try (reservation) {
              if (closed) {
                throw new IOException("action pager is closed");
              }
              result.set(operation.call());
            } catch (Exception e) {
              result.setException(e);
            } finally {
              graphOperations.decrementAndGet();
            }
          },
          e -> {
            reservation.close();
            graphOperations.decrementAndGet();
            result.setException(new IOException("action graph executor rejected work", e));
          });
    }

    private void executeAdmitted(Runnable operation, Consumer<RuntimeException> rejected) {
      var slot = operationSlots.tryAcquire(1);
      if (slot == null) {
        operationSlots
            .whenAvailable(1)
            .addListener(() -> executeAdmitted(operation, rejected), admissionCallbacks);
        return;
      }
      try {
        executor.execute(
            () -> {
              try (slot) {
                operation.run();
              }
            });
      } catch (RuntimeException failure) {
        try {
          rejected.accept(failure);
        } finally {
          slot.close();
        }
      }
    }

    boolean hasPressure() {
      return encodedResidentBytes.get() > encodedResidentTargetBytes;
    }

    void forgetIfClosed(Handle handle) {
      synchronized (handles) {
        synchronized (handle) {
          if (handle.closed && handle.readers == 0) {
            handles.remove(handle);
          }
        }
      }
    }

    void eligibilityChanged(Handle handle) {
      // Never hold candidates while acquiring a handle monitor: a sweep pops before inspecting it.
      synchronized (handle) {
        synchronized (candidates) {
          reapCandidates();
          if (handle.canEvict() && !closed) {
            candidates.add(handle.pressureReference);
          } else {
            candidates.remove(handle.pressureReference);
          }
        }
      }
      schedulePressure();
    }

    void removeCandidate(WeakReference<Handle> reference) {
      synchronized (candidates) {
        candidates.remove(reference);
        reapCandidates();
      }
    }

    long queuedCandidates() {
      synchronized (candidates) {
        reapCandidates();
        return candidates.size();
      }
    }

    // Guarded by candidates. Bounded cleanup also runs when automatic eviction is disabled.
    private void reapCandidates() {
      for (int i = 0; i < PRESSURE_SWEEP_LIMIT; i++) {
        var collected = collectedHandles.poll();
        if (collected == null) {
          break;
        }
        candidates.remove(collected);
      }
    }

    void schedulePressure() {
      synchronized (candidates) {
        reapCandidates();
        if (closed || pressureScheduled || !hasPressure() || candidates.isEmpty()) {
          return;
        }
        pressureScheduled = true;
      }
      // An asynchronous executor queues each continuation normally. If an inline executor is used,
      // trampoline continuations rather than growing the stack once per 32 candidates. Such an
      // executor still cannot provide this class's nonblocking publication/hydration contract.
      InlineDispatch dispatch = pressureDispatch.get();
      if (dispatch != null) {
        dispatch.resubmit = true;
        return;
      }
      dispatch = new InlineDispatch();
      pressureDispatch.set(dispatch);
      try {
        do {
          dispatch.resubmit = false;
          try {
            executor.execute(this::sweepPressure);
          } catch (RuntimeException rejected) {
            synchronized (candidates) {
              pressureScheduled = false;
            }
            // A later event retries. Neither resident nor durable values become invalid.
            pressureSchedulingFailures.incrementAndGet();
            return;
          }
        } while (dispatch.resubmit);
      } finally {
        pressureDispatch.remove();
      }
    }

    private static final class InlineDispatch {
      boolean resubmit;
    }

    private void sweepPressure() {
      pressureSweeps.incrementAndGet();
      try {
        for (int i = 0; i < PRESSURE_SWEEP_LIMIT && !closed && hasPressure(); i++) {
          WeakReference<Handle> reference;
          synchronized (candidates) {
            var iterator = candidates.iterator();
            if (!iterator.hasNext()) {
              break;
            }
            reference = iterator.next();
            iterator.remove();
          }
          pressureCandidatesExamined.incrementAndGet();
          Handle handle = reference.get();
          if (handle != null) {
            handle.evict(true);
          }
        }
      } finally {
        synchronized (candidates) {
          pressureScheduled = false;
        }
        // Leased, unpublished and handoff-protected handles are absent, so pressure debt alone
        // cannot cause a busy loop. Their next state transition can make them candidates again.
        schedulePressure();
      }
    }

    /**
     * Best-effort removal of retired generation roots, never a value or an Artifact. Queue overflow
     * or a rejected task leaves the durable row intact and counts the lost cleanup as
     * disk-retention debt. No valid live generation is removed. Orphan chunk collection remains
     * separate.
     */
    void enqueueCleanup(CandidateKey key) {
      synchronized (cleanupKeys) {
        if (cleanupKeys.size() == CLEANUP_QUEUE_LIMIT) {
          cleanupDroppedKeys.incrementAndGet();
          return;
        }
        cleanupKeys.add(key);
      }
      scheduleCleanup();
    }

    long pendingCleanupKeys() {
      synchronized (cleanupKeys) {
        return cleanupKeys.size() + cleanupInFlight;
      }
    }

    private void scheduleCleanup() {
      synchronized (cleanupKeys) {
        if (cleanupScheduled || cleanupKeys.isEmpty()) {
          return;
        }
        cleanupScheduled = true;
        // Submission stays under this monitor, so close() cannot return while a task is marked
        // scheduled but has not yet been accepted by the executor it is about to shut down.
        InlineDispatch dispatch = cleanupDispatch.get();
        if (dispatch != null) {
          dispatch.resubmit = true;
          return;
        }
        dispatch = new InlineDispatch();
        cleanupDispatch.set(dispatch);
        try {
          do {
            dispatch.resubmit = false;
            try {
              executor.execute(this::drainCleanup);
            } catch (RuntimeException rejected) {
              cleanupScheduled = false;
              cleanupDroppedKeys.addAndGet(cleanupKeys.size());
              cleanupKeys.clear();
              cleanupSchedulingFailures.incrementAndGet();
              return;
            }
          } while (dispatch.resubmit);
        } finally {
          cleanupDispatch.remove();
        }
      }
    }

    private void drainCleanup() {
      cleanupTasks.incrementAndGet();
      for (int removed = 0; ; removed++) {
        CandidateKey key;
        synchronized (cleanupKeys) {
          // Closing precedes executor.shutdown(). An already accepted task drains all remaining
          // keys during shutdown, without submitting continuations to a stopped executor.
          if (!closed && removed == CLEANUP_BATCH_LIMIT) {
            cleanupScheduled = false;
            scheduleCleanup();
            return;
          }
          key = cleanupKeys.poll();
          if (key == null) {
            cleanupScheduled = false;
            return;
          }
          cleanupInFlight++;
        }
        try {
          if (store.remove(key)) {
            cleanupRemovals.incrementAndGet();
          } else {
            // A false result can also mean it was already removed: conservative cleanup debt.
            cleanupDroppedKeys.incrementAndGet();
          }
        } catch (IOException | RuntimeException failure) {
          cleanupFailures.incrementAndGet();
          cleanupDroppedKeys.incrementAndGet();
        } finally {
          synchronized (cleanupKeys) {
            cleanupInFlight--;
          }
        }
      }
    }

    void submit(Handle handle, boolean hydration) {
      if (closed) {
        handle.failed(hydration, new IOException("action pager is closed"));
        return;
      }
      long workspaceBytes =
          handle.rich ? java.util.Objects.requireNonNull(runfiles).workspaceBytes() : 0;
      long charge = operationCharge(handle.maximumBytes()) + workspaceBytes;
      var lease = buffers.tryAcquire(charge);
      if (lease == null) {
        buffers
            .whenAvailable(charge)
            .addListener(() -> submit(handle, hydration), MoreExecutors.directExecutor());
        return;
      }
      executeAdmitted(
          () -> {
            try (lease) {
              if (closed) {
                throw new IOException("action pager is closed");
              }
              ByteBudget workspace = workspaceBytes == 0 ? null : lease.subBudget(workspaceBytes);
              if (hydration) {
                handle.hydrate(
                    workspace,
                    handle.rich ? lease.subBudget(handle.maximumBytes() + 128L) : null,
                    handle.rich ? lease.subBudget(handle.bindingReadAllowance()) : null);
              } else {
                handle.publish(lease.subBudget(handle.maximumBytes() + 8192L), workspace);
              }
            } catch (IOException | RuntimeException e) {
              handle.failed(
                  hydration,
                  e instanceof IOException io ? io : new IOException("action paging failed", e));
            }
          },
          e -> {
            lease.close();
            handle.failed(hydration, new IOException("action paging executor rejected work", e));
          });
    }
  }

  /** Cleaner state contains no Handle, Artifact or decoded value, so it cannot defeat eviction. */
  private static final class Retention implements Runnable {
    private final Services services;
    private final WeakReference<Handle> pressureReference;
    @Nullable private final ActionRunfilesPaging.Ticket runfilesTicket;
    @Nullable private CandidateKey retainedKey;
    @Nullable private Runnable retained;
    private boolean released;
    private long residentBytes;

    Retention(
        Services services,
        WeakReference<Handle> pressureReference,
        @Nullable ActionRunfilesPaging.Ticket runfilesTicket) {
      this.services = services;
      this.pressureReference = pressureReference;
      this.runfilesTicket = runfilesTicket;
    }

    synchronized void setResidentBytes(long bytes) {
      long total = services.encodedResidentBytes.addAndGet(bytes - residentBytes);
      residentBytes = bytes;
      services.peakEncodedResidentBytes.accumulateAndGet(total, Math::max);
    }

    synchronized boolean attach(CandidateKey key, Runnable releasePin) {
      if (released) {
        releasePin.run();
        services.enqueueCleanup(key);
        return false;
      }
      retainedKey = key;
      retained = releasePin;
      return true;
    }

    @Override
    public void run() {
      Runnable releasePin;
      CandidateKey key;
      synchronized (this) {
        released = true;
        releasePin = retained;
        key = retainedKey;
        retained = null;
        retainedKey = null;
        setResidentBytes(0);
      }
      services.removeCandidate(pressureReference);
      if (runfilesTicket != null) {
        runfilesTicket.close();
      }
      if (releasePin != null) {
        releasePin.run();
        services.enqueueCleanup(java.util.Objects.requireNonNull(key));
      }
    }
  }
}
