// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.MutableGeneration;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Pin;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import javax.annotation.Nullable;

/**
 * Bounded live authority for explicitly owned mutable payload generations; not a completed cache.
 *
 * <p>Each exact persisted generation has one canonical resident while any scope or escape owns it.
 * A scope's value is borrowed until scope close. Raw values used beyond that boundary MUST retain
 * an explicit Escape token until their last use. Dropping either token without closing it retains
 * charged debt: this component deliberately has no weak-reference/GC progress mechanism.
 *
 * <p>Cell/identity bookkeeping, each token and declared resident bytes are admitted before their
 * allocation. Codec temporaries must have their own admission. Declared bytes are not measured JVM
 * heap. At most 32 cells and one submitted I/O task per cell are owned; a failed task keeps its
 * exact clear debt for retry. A drained unowned cell is removed, not remembered in a permanent map.
 * Pending readiness/clear and retirement observers each have 32 admitted slots; drain and close
 * each have one reserved slot including bounded failure receipts. Cancellation retains observer
 * credit until its source releases the listener. Caller-held completed futures are outside
 * retained-state accounting.
 *
 * <p>All store I/O, decoding, pin retirement and final authority release run on the caller's
 * asynchronous executor. Retiring cells keep the same slots and credits until their queued cleanup
 * succeeds; the final authority task uses the fixed control reservation after all cells retire. The
 * adapter's physical clear is a nonblocking, idempotent field mutation under the cell monitor,
 * never the registry monitor; it must not call registry APIs. Future callbacks run outside both
 * monitors. Teardown rejects new ownership but preserves existing borrowers, and cannot finish with
 * live escapes. This is a standalone ownership prerequisite, not native graph recovery or a
 * production pager.
 */
public final class MutableGenerationRegistry<V> {
  /**
   * Exact cell capability for a native wrapper's mutation observer and read guard.
   *
   * <p>This does not own the wrapper: every use, including escaped inner values, still needs a live
   * Scope or Escape. A retired capability never follows a replacement generation. Native callers
   * must drop their own monitors before invoking either operation, because physical clearing takes
   * the cell monitor before entering the adapter's native mutation monitor.
   */
  public interface MutationAccess {
    MutableGeneration identity();

    /** Fails synchronously while unready, failed, unowned or retiring; never performs I/O. */
    void checkReadable();

    /**
     * Coalesced mutation with no per-call future or listener. Known failures throw synchronously;
     * asynchronous failures remain owned and are reported by the authority's drain/close fences.
     */
    void clear(ClearState requested);
  }

  public interface Adapter<V> {
    /** Exact candidate codec identity, captured once for this authority. */
    String formatId();

    /** Returns a fresh canonical wrapper; no value may escape this callback before return. */
    V decode(SqliteCompletionStore store, Pin pin) throws Exception;

    /**
     * Proves a still-private materialized value matches the exact pinned immutable payload. Runs on
     * the I/O executor, outside registry/cell monitors, before bind or publication. The producer
     * must keep the value quiescent and owned until the returned scope is ready.
     */
    default void validateMaterialized(V value, SqliteCompletionStore store, Pin pin)
        throws Exception {
      throw new IOException("materialized publication is unsupported by this adapter");
    }

    /**
     * Binds the exact capability before the decoded wrapper becomes readable. Called under only the
     * cell monitor. This must be nonblocking and idempotent for the same wrapper/capability; retry
     * may repeat a partially failed binding. Never expose the wrapper or invoke this access from
     * inside the callback.
     */
    default void bind(V value, MutationAccess access) {}

    /**
     * Nonblocking, idempotent physical field clearing; never perform I/O or invoke user callbacks.
     */
    void clear(V value, ClearState state);

    /** Capability-aware physical bypass for native observers; never call access.clear here. */
    default void clear(V value, ClearState state, MutationAccess access) {
      clear(value, state);
    }
  }

  private static final long TOKEN_BYTES = 128;
  private static final int MAX_OBSERVERS = 32;
  private static final long OBSERVER_BYTES = 256;
  // One drain and one close observer remain available even when ordinary admission is full.
  private static final long CONTROL_BYTES = 2 * (OBSERVER_BYTES + 128 + 32 * 48);
  private final SqliteCompletionStore store;
  private final SqliteCompletionStore.MutableAuthority authority;
  private final Adapter<V> adapter;
  private final String formatId;
  private final Executor executor;
  private final ByteBudget budget;
  private final int maximumCells;
  private final ByteBudget.Lease controlReservation;
  private final Map<MutableGeneration, Cell> cells = new HashMap<>();
  private SettableFuture<Void> quiet = completedSignal();
  private SettableFuture<Void> closedSignal = SettableFuture.create();
  private int tasks;
  private int retirements;
  private int observers;
  private int retirementObservers;
  private int peakObservers;
  private boolean drainObserver;
  private boolean closeObserver;
  private boolean controlReleased;
  private boolean controlReleasing;
  @Nullable private IOException authorityFailure;
  @Nullable private IOException unreportedAuthorityFailure;
  private long authorityFailureSerial;
  private long decodes;
  private long peakCells;
  private boolean closing;
  private boolean closed;
  private boolean finishingClose;

  public MutableGenerationRegistry(
      SqliteCompletionStore store,
      Adapter<V> adapter,
      Executor executor,
      ByteBudget budget,
      int maximumCells)
      throws IOException {
    this.store = Objects.requireNonNull(store);
    this.adapter = Objects.requireNonNull(adapter);
    this.executor = Objects.requireNonNull(executor);
    this.budget = Objects.requireNonNull(budget);
    if (maximumCells < 1 || maximumCells > 32) {
      throw new IllegalArgumentException("mutable authority must admit 1..32 cells");
    }
    this.maximumCells = maximumCells;
    formatId = Objects.requireNonNull(adapter.formatId());
    if (formatId.isEmpty() || formatId.length() > 256) {
      throw new IllegalArgumentException("mutable adapter identity must contain 1..256 characters");
    }
    controlReservation = reserve(CONTROL_BYTES);
    try {
      authority = store.claimMutableAuthority();
    } catch (IOException | RuntimeException e) {
      controlReservation.close();
      throw e;
    }
  }

  /** Nonblocking admission. The returned scope is usable only after whenReady succeeds. */
  public Scope admit(MutableGeneration identity, long declaredResidentBytes) throws IOException {
    return admit(identity, declaredResidentBytes, null);
  }

  /** A transient exact-generation retirement; retry only after its admitted notification. */
  public static final class RetirementPendingException extends IOException {
    private RetirementPendingException() {
      super("exact mutable generation is still retiring");
    }
  }

  /**
   * Waits only for this generation's current retirement, never unrelated hydration or mutation.
   *
   * <p>This notification is not a reservation: admission may race another retirement and must
   * retry. At most 32 separately charged retirement observers are retained. Their domain is
   * separate from payload readiness, because a notification's callback can immediately request a
   * new payload. Cancellation cannot cancel retirement or refund an observer before its source
   * detaches it.
   */
  public ListenableFuture<Void> whenRetirementAllowsAdmission(MutableGeneration identity) {
    ListenableFuture<Void> signal;
    synchronized (this) {
      if (closing) {
        return Futures.immediateFailedFuture(new IOException("mutable authority is retiring"));
      }
      Cell cell = cells.get(Objects.requireNonNull(identity));
      if (cell == null) {
        return Futures.immediateVoidFuture();
      }
      synchronized (cell) {
        if (!cell.retiring) {
          return Futures.immediateVoidFuture();
        }
        if (cell.failure != null || cell.unreportedFailure != null) {
          return Futures.immediateFailedFuture(
              cell.failure != null ? cell.failure : cell.unreportedFailure);
        }
        signal = cell.retired;
      }
    }
    return observe(signal, ObserverKind.RETIREMENT);
  }

  public enum Residency {
    RESIDENT,
    NONRESIDENT,
    UNAVAILABLE
  }

  /** Pure observation: never admits a cell/token, exposes a value, or schedules work. */
  public synchronized Residency residency(MutableGeneration identity) {
    if (closing) {
      return Residency.UNAVAILABLE;
    }
    Cell cell = cells.get(Objects.requireNonNull(identity));
    if (cell == null) {
      return Residency.NONRESIDENT;
    }
    synchronized (cell) {
      if (cell.failure != null || cell.retiring || cell.removed || cell.owners == 0) {
        return Residency.UNAVAILABLE;
      }
      return cell.readable && cell.bound && cell.value != null
          ? Residency.RESIDENT
          : Residency.NONRESIDENT;
    }
  }

  /**
   * Transfers a private, already materialized wrapper into a new exact-generation cell.
   *
   * <p>The producer's own admission must cover the value before this call; this method does not
   * retroactively account for its construction or any prior escapes. The exact candidate must
   * already be durable. Validation and native binding precede readiness, and no second wrapper is
   * decoded. Existing cells reject this transfer; subsequent aliases use ordinary admit.
   */
  public Scope admitMaterialized(MutableGeneration identity, long declaredResidentBytes, V value)
      throws IOException {
    return admit(identity, declaredResidentBytes, Objects.requireNonNull(value));
  }

  private Scope admit(
      MutableGeneration identity, long declaredResidentBytes, @Nullable V materialized)
      throws IOException {
    Objects.requireNonNull(identity);
    if (declaredResidentBytes <= 0 || !identity.candidate().key().codec().equals(formatId)) {
      throw new IOException("mutable generation adapter identity or declared bound differs");
    }
    ByteBudget.Lease token = reserve(TOKEN_BYTES);
    Scope scope;
    boolean installed = false;
    try {
      synchronized (this) {
        if (closing) {
          throw new IOException("mutable generation authority is retiring");
        }
        Cell cell = cells.get(identity);
        if (cell != null && materialized != null) {
          throw new IOException("mutable generation already has a canonical publication");
        }
        if (cell == null) {
          if (cells.size() >= maximumCells) {
            throw new IOException("mutable generation cell capacity exhausted");
          }
          ByteBudget.Lease charge = reserve(cellCharge(identity, declaredResidentBytes));
          cell = new Cell(identity, declaredResidentBytes, charge);
          cell.materialized = materialized;
          cells.put(identity, cell);
          peakCells = Math.max(peakCells, cells.size());
        }
        synchronized (cell) {
          if (cell.retiring) {
            throw new RetirementPendingException();
          }
          if (cell.declaredResidentBytes != declaredResidentBytes) {
            throw new IOException("same mutable generation has inconsistent declared bounds");
          }
          scope = new Scope(cell, token);
          cell.owners++;
        }
        installed = true;
      }
    } finally {
      if (!installed) {
        token.close();
      }
    }
    schedule(scope.cell);
    return scope;
  }

  public final class Scope implements AutoCloseable {
    private final Cell cell;
    private final ByteBudget.Lease token;
    private boolean released;

    private Scope(Cell cell, ByteBudget.Lease token) {
      this.cell = cell;
      this.token = token;
    }

    public ListenableFuture<Void> whenReady() {
      ListenableFuture<Void> source;
      synchronized (cell) {
        requireOpen();
        source = cell.failure != null ? Futures.immediateFailedFuture(cell.failure) : cell.ready;
      }
      return observe(source, ObserverKind.REGULAR);
    }

    /** Borrowed value: an Escape token must cover any use after this scope closes. */
    public V value() {
      synchronized (cell) {
        requireOpen();
        return cell.readableValue();
      }
    }

    /** Borrowed nonblocking read; null means pending readiness, never a failed generation. */
    @Nullable
    public V valueIfReady() {
      synchronized (cell) {
        requireOpen();
        if (cell.failure != null) {
          throw new IllegalStateException("mutable generation needs repair", cell.failure);
        }
        return cell.readable ? cell.readableValue() : null;
      }
    }

    public Escape escape() throws IOException {
      ByteBudget.Lease charge = reserve(TOKEN_BYTES);
      boolean installed = false;
      try {
        synchronized (MutableGenerationRegistry.this) {
          synchronized (cell) {
            requireOpen();
            if (closing) {
              throw new IOException("mutable generation authority is retiring");
            }
            cell.readableValue();
            Escape result = new Escape(cell, charge);
            cell.owners++;
            cell.escapes++;
            installed = true;
            return result;
          }
        }
      } finally {
        if (!installed) {
          charge.close();
        }
      }
    }

    /**
     * Requests monotone clearing. Observer-capacity failure does not undo the request; an admitted
     * drain fence can still confirm durability without allocating another per-cell observer.
     */
    public ListenableFuture<Void> clear(ClearState requested) {
      return requestClear(cell, requested, () -> requireOpen());
    }

    private void requireOpen() {
      if (released) {
        throw new IllegalStateException("mutable scope is closed");
      }
    }

    @Override
    public void close() {
      synchronized (cell) {
        if (released) {
          return;
        }
        released = true;
      }
      // Keep ownership visible through the refund and any budget notification callbacks.
      token.close();
      synchronized (cell) {
        cell.owners--;
      }
      collect(cell);
    }
  }

  /** Explicit ownership of a raw wrapper that may outlive its originating scope. */
  public final class Escape implements AutoCloseable {
    private final Cell cell;
    private final ByteBudget.Lease token;
    private boolean released;

    private Escape(Cell cell, ByteBudget.Lease token) {
      this.cell = cell;
      this.token = token;
    }

    public V value() {
      synchronized (cell) {
        requireOpen();
        return cell.readableValue();
      }
    }

    public ListenableFuture<Void> clear(ClearState requested) {
      return requestClear(cell, requested, () -> requireOpen());
    }

    private void requireOpen() {
      if (released) {
        throw new IllegalStateException("mutable escape is closed");
      }
    }

    @Override
    public void close() {
      synchronized (cell) {
        if (released) {
          return;
        }
        released = true;
      }
      // A concurrent terminal fence must still see this owner until the refund returns.
      token.close();
      synchronized (cell) {
        cell.owners--;
        cell.escapes--;
      }
      collect(cell);
    }
  }

  private ListenableFuture<Void> requestClear(Cell cell, ClearState requested, Runnable checkOpen) {
    Objects.requireNonNull(requested);
    IOException failure = null;
    ListenableFuture<Void> result;
    synchronized (cell) {
      checkOpen.run();
      if (cell.failure != null) {
        return Futures.immediateFailedFuture(cell.failure);
      }
      failure = applyClear(cell, requested, true);
      result = cell.failure != null ? Futures.immediateFailedFuture(cell.failure) : cell.clearReady;
    }
    if (failure != null) {
      fail(cell, failure);
    } else {
      schedule(cell);
    }
    return observe(result, ObserverKind.REGULAR);
  }

  /** Caller holds only the cell monitor; native void mutations do not allocate acknowledgement. */
  @Nullable
  private IOException applyClear(Cell cell, ClearState requested, boolean needsAcknowledgement) {
    cell.current = stronger(cell.current, requested);
    if (needsAcknowledgement && cell.clearReady.isDone() && cell.current != cell.durable) {
      cell.clearReady = SettableFuture.create();
    }
    if (cell.value != null && cell.bound) {
      try {
        adapter.clear(cell.value, cell.current, cell);
      } catch (RuntimeException e) {
        IOException failure = new IOException("could not physically clear mutable generation", e);
        cell.failure = failure;
        cell.readable = false;
        return failure;
      }
    }
    return null;
  }

  // The admitted cell itself is its capability; binding allocates no separate owner/map entry.
  private final class Cell implements MutationAccess {
    private final MutableGeneration identity;
    private final long declaredResidentBytes;
    private final ByteBudget.Lease charge;
    private SettableFuture<Void> ready = SettableFuture.create();
    private SettableFuture<Void> clearReady = completedSignal();
    private SettableFuture<Void> retired = SettableFuture.create();
    @Nullable private Pin pin;
    @Nullable private V value;
    @Nullable private V materialized;
    @Nullable private IOException failure;
    @Nullable private IOException unreportedFailure;
    private long failureSerial;
    private ClearState current = ClearState.NONE;
    @Nullable private ClearState durable;
    private long owners;
    private long escapes;
    private boolean running;
    private boolean removed;
    private boolean readable;
    private boolean validated;
    private boolean retiring;
    private boolean retirementReady;
    private boolean bound;

    private Cell(MutableGeneration identity, long declaredResidentBytes, ByteBudget.Lease charge) {
      this.identity = identity;
      this.declaredResidentBytes = declaredResidentBytes;
      this.charge = charge;
    }

    @Override
    public MutableGeneration identity() {
      return identity;
    }

    @Override
    public void checkReadable() {
      synchronized (this) {
        requireMutationOwner();
        readableValue();
      }
    }

    @Override
    public void clear(ClearState requested) {
      Objects.requireNonNull(requested);
      IOException error;
      synchronized (this) {
        requireMutationOwner();
        error = applyClear(this, requested, false);
      }
      if (error != null) {
        fail(this, error);
      } else {
        schedule(this);
      }
      // Submission can reject synchronously. The same exact debt also remains at the drain fence.
      synchronized (this) {
        if (failure != null) {
          throw new IllegalStateException("mutable generation mutation needs repair", failure);
        }
      }
    }

    private void requireMutationOwner() {
      if (!bound || removed || retiring || owners == 0 || failure != null) {
        throw new IllegalStateException("mutable generation capability is unavailable", failure);
      }
    }

    private V readableValue() {
      if (!readable || failure != null || value == null) {
        throw new IllegalStateException("mutable generation is not ready or needs repair", failure);
      }
      return value;
    }
  }

  private void schedule(Cell cell) {
    synchronized (this) {
      synchronized (cell) {
        if (cell.removed || cell.running || cell.failure != null) {
          return;
        }
        if (!cell.retiring && cell.value != null && cell.current == cell.durable && cell.readable) {
          return;
        }
        cell.running = true;
        if (tasks++ == 0) {
          quiet = SettableFuture.create();
        }
      }
    }
    submit(cell);
  }

  private void submit(Cell cell) {
    boolean retiring;
    synchronized (cell) {
      retiring = cell.retiring;
    }
    try {
      executor.execute(retiring ? () -> retire(cell) : () -> run(cell));
    } catch (RuntimeException e) {
      fail(cell, new IOException("mutable generation executor rejected owned work", e));
      finished(cell);
    }
  }

  private void run(Cell cell) {
    try {
      load(cell);
      while (true) {
        ClearState requested;
        SettableFuture<Void> ready = null;
        SettableFuture<Void> clear = null;
        synchronized (cell) {
          if (cell.failure != null) {
            break;
          }
          V value = Objects.requireNonNull(cell.value);
          if (!cell.bound) {
            adapter.bind(value, cell);
            cell.bound = true;
          }
          adapter.clear(value, cell.current, cell);
          if (cell.current == cell.durable) {
            cell.readable = true;
            ready = cell.ready;
            clear = cell.clearReady;
            // Seal this acknowledgement before unlocking. A raced stronger request must own a
            // fresh future, not one which this worker is about to complete for the old mask.
            cell.clearReady = completedSignal();
          }
          requested = cell.current;
        }
        if (ready != null) {
          ready.set(null);
          clear.set(null);
          break;
        }
        ClearState persisted = authority.advance(cell.identity, requested);
        synchronized (cell) {
          cell.durable = persisted;
          cell.current = stronger(cell.current, persisted);
        }
      }
    } catch (Throwable e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      fail(cell, new IOException("mutable generation load/clear operation failed", e));
    } finally {
      finished(cell);
    }
  }

  private void load(Cell cell) throws Exception {
    Pin pin;
    synchronized (cell) {
      if (cell.value != null || cell.failure != null) {
        return;
      }
      pin = cell.pin;
    }
    if (pin == null) {
      pin =
          store
              .lookup(cell.identity.candidate().key())
              .orElseThrow(() -> new IOException("mutable generation candidate is missing"));
      if (!pin.candidate().equals(cell.identity.candidate())) {
        pin.close();
        throw new IOException("mutable generation candidate was replaced");
      }
      synchronized (cell) {
        cell.pin = pin;
      }
    }
    ClearState observed = store.readClearState(cell.identity);
    synchronized (cell) {
      cell.validated = true;
      cell.durable = observed;
      cell.current = stronger(cell.current, observed);
    }
    V decoded;
    V materialized;
    synchronized (cell) {
      materialized = cell.materialized;
    }
    if (materialized == null) {
      decoded = Objects.requireNonNull(adapter.decode(store, pin));
      synchronized (this) {
        decodes++;
      }
    } else {
      adapter.validateMaterialized(materialized, store, pin);
      decoded = materialized;
    }
    synchronized (cell) {
      cell.value = decoded;
      cell.materialized = null;
      cell.durable = observed;
      cell.current = stronger(cell.current, observed);
    }
  }

  private void fail(Cell cell, IOException failure) {
    SettableFuture<Void> ready;
    SettableFuture<Void> clear;
    SettableFuture<Void> retired;
    synchronized (cell) {
      if (cell.failure == null) {
        cell.failure = failure;
      }
      failure = cell.failure;
      if (cell.unreportedFailure == null) {
        cell.unreportedFailure = failure;
      }
      cell.failureSerial++;
      cell.readable = false;
      ready = cell.ready;
      clear = cell.clearReady;
      retired = cell.retiring ? cell.retired : null;
    }
    SettableFuture<Void> close = null;
    synchronized (this) {
      if (closing) {
        close = closedSignal;
      }
    }
    ready.setException(failure);
    clear.setException(failure);
    if (retired != null) {
      retired.setException(failure);
    }
    if (close != null) {
      close.setException(failure);
    }
  }

  private void finished(Cell cell) {
    SettableFuture<Void> notify = null;
    boolean again;
    synchronized (this) {
      synchronized (cell) {
        // Keep the same task credit and idle fence across a raced stronger clear. There is no
        // quiescence gap in which a fence could report an already requested update as drained.
        again =
            cell.failure == null
                && (cell.retiring
                    || cell.value == null
                    || cell.current != cell.durable
                    || !cell.readable);
        if (!again && eligibleForRetirement(cell)) {
          beginRetirement(cell);
          again = true;
        }
        cell.running = again;
      }
      if (!again && --tasks == 0) {
        notify = quiet;
      }
    }
    if (again) {
      submit(cell);
    } else {
      collect(cell);
    }
    if (notify != null) {
      notify.set(null);
    }
  }

  private void collect(Cell cell) {
    boolean submit = false;
    synchronized (this) {
      synchronized (cell) {
        if (!cell.running
            && (eligibleForRetirement(cell)
                || (cell.retiring
                    && cell.retirementReady
                    && cell.failure == null
                    && cell.unreportedFailure == null))) {
          if (!cell.retiring) {
            beginRetirement(cell);
          }
          cell.running = true;
          if (tasks++ == 0) {
            quiet = SettableFuture.create();
          }
          submit = true;
        }
      }
    }
    if (submit) {
      submit(cell);
    }
    finishCloseIfDrained();
  }

  private boolean eligibleForRetirement(Cell cell) {
    return !cell.removed
        && !cell.retiring
        && cell.owners == 0
        && cell.unreportedFailure == null
        && ((cell.failure == null && cell.current == cell.durable)
            || cell.current == ClearState.NONE
            || !cell.validated);
  }

  /** Called only with registry and cell monitors held; actual store retirement is always queued. */
  private void beginRetirement(Cell cell) {
    cell.retiring = true;
    cell.failure = null;
    cell.readable = false;
    cell.value = null;
    cell.materialized = null;
    retirements++;
  }

  private void retire(Cell cell) {
    try {
      Pin pin;
      synchronized (cell) {
        pin = cell.pin;
      }
      if (pin != null) {
        pin.close();
        synchronized (cell) {
          cell.pin = null;
        }
      }
    } catch (Throwable e) {
      fail(cell, new IOException("mutable generation pin retirement failed", e));
      finished(cell);
      return;
    }
    SettableFuture<Void> receiptWait = null;
    boolean deferred;
    synchronized (this) {
      synchronized (cell) {
        cell.retirementReady = true;
        deferred = cell.unreportedFailure != null;
        if (deferred) {
          cell.running = false;
          if (--tasks == 0) {
            receiptWait = quiet;
          }
        }
      }
    }
    if (deferred) {
      if (receiptWait != null) {
        receiptWait.set(null);
      }
      return;
    }
    try {
      cell.charge.close();
    } catch (Throwable e) {
      fail(cell, new IOException("mutable generation retirement credit release failed", e));
      finished(cell);
      return;
    }
    SettableFuture<Void> notify = null;
    synchronized (this) {
      synchronized (cell) {
        cells.remove(cell.identity);
        cell.removed = true;
        cell.running = false;
      }
      retirements--;
      if (--tasks == 0) {
        notify = quiet;
      }
    }
    cell.retired.set(null);
    if (notify != null) {
      notify.set(null);
    }
    finishCloseIfDrained();
  }

  private void finishCloseIfDrained() {
    synchronized (this) {
      if (!closing
          || closed
          || finishingClose
          || !cells.isEmpty()
          || tasks != 0
          || retirements != 0
          || observers != 0
          || retirementObservers != 0
          || drainObserver
          || authorityFailure != null) {
        return;
      }
      finishingClose = true;
      tasks++;
      quiet = SettableFuture.create();
    }
    try {
      executor.execute(this::retireAuthority);
    } catch (RuntimeException e) {
      failAuthority(new IOException("mutable authority retirement executor rejected work", e));
    }
  }

  private void retireAuthority() {
    try {
      authority.close();
    } catch (Throwable e) {
      failAuthority(new IOException("mutable authority retirement failed", e));
      return;
    }
    SettableFuture<Void> terminal;
    SettableFuture<Void> notify;
    synchronized (this) {
      closed = true;
      finishingClose = false;
      tasks--;
      notify = quiet;
      terminal = closedSignal;
    }
    // Drain observers retire before the successful terminal observer refunds its control slot.
    notify.set(null);
    terminal.set(null);
    releaseControlIfDrained();
  }

  private void failAuthority(IOException failure) {
    SettableFuture<Void> terminal;
    SettableFuture<Void> notify;
    synchronized (this) {
      authorityFailure = failure;
      if (unreportedAuthorityFailure == null) {
        unreportedAuthorityFailure = failure;
      }
      authorityFailureSerial++;
      finishingClose = false;
      tasks--;
      notify = quiet;
      terminal = closedSignal;
    }
    terminal.setException(failure);
    notify.set(null);
  }

  /** Retries only failed cells, retaining their original ownership and admission credits. */
  public void retry() {
    ArrayList<Cell> retry = new ArrayList<>();
    synchronized (this) {
      if (closed || finishingClose) {
        return;
      }
      if (closedSignal.isDone()) {
        closedSignal = SettableFuture.create();
      }
      authorityFailure = null;
      for (Cell cell : cells.values()) {
        synchronized (cell) {
          if (cell.failure != null) {
            cell.failure = null;
            cell.readable = false;
            cell.ready = SettableFuture.create();
            cell.clearReady = SettableFuture.create();
            if (cell.retiring && cell.retired.isDone()) {
              cell.retired = SettableFuture.create();
            }
            if (!cell.running) {
              retry.add(cell);
            }
          }
        }
      }
    }
    for (Cell cell : retry) {
      schedule(cell);
    }
    finishCloseIfDrained();
  }

  /** I/O drain fence; excludes live borrowed/escaped ownership but reports pending failures. */
  public ListenableFuture<Void> whenIdle() {
    ListenableFuture<Void> signal;
    synchronized (this) {
      signal = closed ? completedSignal() : quiet;
    }
    return observe(signal, ObserverKind.DRAIN);
  }

  /**
   * Teardown is retryable and cannot succeed while any scope/escape owns a generation. Success also
   * promises that the terminal observer and all control/ownership byte reservations were refunded.
   */
  public ListenableFuture<Void> closeAsync() {
    ArrayList<Cell> retiring;
    SettableFuture<Void> signal;
    IOException failure;
    synchronized (this) {
      closing = true;
      retiring = new ArrayList<>(cells.values());
      signal = closed ? completedSignal() : closedSignal;
      failure = currentFailure();
    }
    for (Cell cell : retiring) {
      collect(cell);
    }
    finishCloseIfDrained();
    if (failure != null) {
      signal.setException(failure);
    }
    return observe(signal, ObserverKind.CLOSE);
  }

  private enum ObserverKind {
    REGULAR,
    RETIREMENT,
    DRAIN,
    CLOSE
  }

  /** Caller-held completed futures are outside retained observer accounting. */
  private ListenableFuture<Void> observe(ListenableFuture<Void> signal, ObserverKind kind) {
    Observer observer = null;
    if (!signal.isDone()) {
      synchronized (this) {
        ByteBudget.Lease charge = null;
        if (kind == ObserverKind.REGULAR || kind == ObserverKind.RETIREMENT) {
          int used = kind == ObserverKind.REGULAR ? observers : retirementObservers;
          if (used == MAX_OBSERVERS) {
            return observerCapacityFailure();
          }
          charge = budget.tryAcquire(OBSERVER_BYTES);
          if (charge == null) {
            return observerCapacityFailure();
          }
          if (kind == ObserverKind.REGULAR) {
            observers++;
          } else {
            retirementObservers++;
          }
        } else if (kind == ObserverKind.DRAIN) {
          if (drainObserver || controlReleased) {
            return observerCapacityFailure();
          }
          drainObserver = true;
        } else {
          if (closeObserver || controlReleased) {
            return observerCapacityFailure();
          }
          closeObserver = true;
        }
        observer = new Observer(kind, charge);
        peakObservers = Math.max(peakObservers, pendingObservers());
      }
    }
    Observer admitted = observer;
    SettableFuture<Void> result = SettableFuture.create();
    signal.addListener(
        () -> {
          try {
            completeObservation(signal, result, kind, admitted);
          } finally {
            if (admitted != null) {
              admitted.close();
            }
            releaseControlIfDrained();
          }
        },
        MoreExecutors.directExecutor());
    return result;
  }

  private static ListenableFuture<Void> observerCapacityFailure() {
    return Futures.immediateFailedFuture(new IOException("mutable observer capacity exhausted"));
  }

  private final class Observer implements AutoCloseable {
    private final ObserverKind kind;
    @Nullable private final ByteBudget.Lease charge;
    private boolean released;

    private Observer(ObserverKind kind, @Nullable ByteBudget.Lease charge) {
      this.kind = kind;
      this.charge = charge;
    }

    @Override
    public void close() {
      synchronized (MutableGenerationRegistry.this) {
        if (released) {
          return;
        }
        released = true;
      }
      if (charge != null) {
        charge.close();
      }
      // Publishing zero observers before the refund returned would permit premature close.
      synchronized (MutableGenerationRegistry.this) {
        switch (kind) {
          case REGULAR -> observers--;
          case RETIREMENT -> retirementObservers--;
          case DRAIN -> drainObserver = false;
          case CLOSE -> closeObserver = false;
        }
      }
      finishCloseIfDrained();
      releaseControlIfDrained();
    }
  }

  private synchronized int pendingObservers() {
    return observers + retirementObservers + (drainObserver ? 1 : 0) + (closeObserver ? 1 : 0);
  }

  private boolean releaseControlIfDrained() {
    boolean release;
    synchronized (this) {
      release =
          closed
              && pendingObservers() == 0
              && !controlReleased
              && !controlReleasing
              && unreportedAuthorityFailure == null;
      if (release) {
        controlReleasing = true;
      }
    }
    if (release) {
      controlReservation.close();
      synchronized (this) {
        controlReleased = true;
        controlReleasing = false;
      }
    }
    synchronized (this) {
      return controlReleased;
    }
  }

  private void completeObservation(
      ListenableFuture<Void> signal,
      SettableFuture<Void> result,
      ObserverKind kind,
      @Nullable Observer observer) {
    if (result.isCancelled()) {
      return;
    }
    IOException failure = null;
    try {
      Futures.getDone(signal);
    } catch (ExecutionException e) {
      failure = new IOException("mutable generation fence failed", e.getCause());
    }
    if (kind == ObserverKind.REGULAR || kind == ObserverKind.RETIREMENT) {
      if (failure == null) {
        result.set(null);
      } else {
        result.setException(failure);
      }
      return;
    }
    ArrayList<FailureReceipt> receipts = new ArrayList<>(maximumCells);
    long authorityReceipt = -1;
    synchronized (this) {
      if (unreportedAuthorityFailure != null) {
        authorityReceipt = authorityFailureSerial;
        failure =
            new IOException(
                "mutable authority retirement failure requires acknowledgement",
                unreportedAuthorityFailure);
      }
      for (Cell cell : cells.values()) {
        synchronized (cell) {
          if (cell.unreportedFailure != null) {
            receipts.add(new FailureReceipt(cell, cell.failureSerial));
            if (failure == null) {
              failure =
                  new IOException(
                      "mutable generation failure requires acknowledgement",
                      cell.unreportedFailure);
            } else {
              failure.addSuppressed(cell.unreportedFailure);
            }
          }
        }
      }
      if (failure == null) {
        failure = currentFailure();
      }
    }
    if (failure == null) {
      if (kind == ObserverKind.CLOSE) {
        if (observer != null) {
          observer.close();
        }
        if (!releaseControlIfDrained()) {
          result.setException(
              new IOException("mutable terminal observer retirement is still pending"));
          return;
        }
      }
      result.set(null);
    } else if (result.setException(failure)) {
      synchronized (this) {
        if (authorityReceipt == authorityFailureSerial) {
          unreportedAuthorityFailure = null;
        }
      }
      for (FailureReceipt receipt : receipts) {
        synchronized (receipt.cell) {
          if (receipt.cell.failureSerial == receipt.serial) {
            receipt.cell.unreportedFailure = null;
          }
        }
        collect(receipt.cell);
      }
    }
  }

  private final class FailureReceipt {
    private final Cell cell;
    private final long serial;

    private FailureReceipt(Cell cell, long serial) {
      this.cell = cell;
      this.serial = serial;
    }
  }

  @Nullable
  private IOException currentFailure() {
    if (authorityFailure != null) {
      return authorityFailure;
    }
    if (unreportedAuthorityFailure != null) {
      return unreportedAuthorityFailure;
    }
    for (Cell cell : cells.values()) {
      synchronized (cell) {
        if (cell.failure != null) {
          return cell.failure;
        }
        if (cell.unreportedFailure != null) {
          return cell.unreportedFailure;
        }
      }
    }
    return null;
  }

  public synchronized Snapshot snapshot() {
    long owners = 0;
    long escapes = 0;
    for (Cell cell : cells.values()) {
      synchronized (cell) {
        owners += cell.owners;
        escapes += cell.escapes;
      }
    }
    return new Snapshot(
        cells.size(),
        peakCells,
        owners,
        escapes,
        tasks,
        retirements,
        decodes,
        pendingObservers(),
        peakObservers,
        controlReleased ? 0 : CONTROL_BYTES,
        closing,
        finishingClose,
        closed);
  }

  /**
   * closed records authority retirement; an unreported failure can still retain control credits.
   */
  public record Snapshot(
      int cells,
      long peakCells,
      long owners,
      long escapes,
      int tasks,
      int retirements,
      long decodes,
      int observers,
      int peakObservers,
      long controlBytes,
      boolean closing,
      boolean finishingClose,
      boolean closed) {}

  private ByteBudget.Lease reserve(long bytes) throws IOException {
    if (bytes <= 0 || bytes > budget.snapshot().limitBytes()) {
      throw new IOException("mutable generation declared bytes exceed authority budget");
    }
    ByteBudget.Lease result = budget.tryAcquire(bytes);
    if (result == null) {
      throw new IOException("mutable generation ownership budget exhausted");
    }
    return result;
  }

  private static long cellCharge(MutableGeneration identity, long resident) throws IOException {
    var key = identity.candidate().key();
    long chars = (long) key.semanticKey().length() + key.snapshot().length() + key.codec().length();
    try {
      return Math.addExact(resident, Math.addExact(1024, Math.multiplyExact(chars, 2)));
    } catch (ArithmeticException e) {
      throw new IOException("mutable generation declared bound overflow", e);
    }
  }

  private static ClearState stronger(ClearState first, ClearState second) {
    return first.ordinal() >= second.ordinal() ? first : second;
  }

  private static SettableFuture<Void> completedSignal() {
    SettableFuture<Void> result = SettableFuture.create();
    result.set(null);
    return result;
  }
}
