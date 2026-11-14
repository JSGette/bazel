// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skywalker.MutableGenerationRegistry.MutationAccess;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphSequence;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.MutableGeneration;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Pin;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ReadyResult;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.skyframe.MutableValueReadBridge;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import javax.annotation.Nullable;

/**
 * Opt-in, one-evaluator native-filegroup publication. Native graph validity remains authoritative.
 *
 * <p>A ticket is reserved before the rule factory runs. It covers a declared original-value bound,
 * bounded encoder buffers, codec temporary allowance, and the store's staged copy. This does not
 * account for preceding dependency analysis, all native factory allocations, native interners,
 * graph descriptors, or escaped values outside owned consumers. The finite codec rejects
 * unsupported providers and records; there is no ordinary-value fallback after a ticket is
 * admitted.
 *
 * <p>The caller owns the I/O executor and must discard the isolated graph before closing this
 * publisher. Final command observers must retain their result leases until finished. Close is
 * asynchronous and retryable; failed or unfinished tickets and store cleanup stay owned here.
 */
public final class NativeConfiguredTargetPublisher {
  private static final int IDENTITY_CHARACTERS = 512;
  private static final int MAX_KEY_CHARACTERS = 4096;
  private static final int CERTIFICATE_BYTES = 140;
  private static final int GENERATIONS = 4096;
  private static final int CERTIFICATE_MAGIC = 0x53574350;

  public record Limits(
      int maximumTickets,
      int maximumRecordBytes,
      long declaredResidentBytes,
      SerializationLimits serialization,
      long publicationBytes,
      long residentBytes,
      long readBytes,
      long readOwnerBytes) {
    public Limits {
      Objects.requireNonNull(serialization);
      if (maximumTickets < 1
          || maximumTickets > 16
          || maximumRecordBytes < 256
          || maximumRecordBytes > (16 << 20)
          || declaredResidentBytes < serialization.maxAllocationBytes()
          || declaredResidentBytes <= 0
          || publicationBytes
              < publicationCharge(maximumRecordBytes, declaredResidentBytes, serialization)
          || residentBytes < declaredResidentBytes + 16384
          || readBytes < 3L * maximumRecordBytes + 16384
          || readOwnerBytes < 65536) {
        throw new IllegalArgumentException("Invalid finite configured-target publication limits");
      }
    }
  }

  public static Limits defaultLimits() {
    return new Limits(
        4,
        1 << 20,
        8L << 20,
        new SerializationLimits(100000, 100000, 128, 16384, 100000, 8L << 20),
        96L << 20,
        96L << 20,
        16L << 20,
        1L << 20);
  }

  private static long publicationCharge(int record, long resident, SerializationLimits limits) {
    // Fixed output array + exact input copy + staged copy, with bounded certificate/key overhead.
    return Math.addExact(Math.addExact(resident, limits.maxAllocationBytes()), 3L * record + 65536);
  }

  private final SqliteCompletionStore store;
  private final Executor io;
  private final Limits limits;
  private final NativeConfiguredTargetValueCodec codec;
  private final ByteBudget publications;
  private final ByteBudget resident;
  private final ByteBudget reads;
  private final ByteBudget readOwners;
  private final MutableGenerationRegistry<RuleConfiguredTargetValue> generations;
  private final MutableValueReadBridge<RuleConfiguredTargetValue> bridge;
  private final GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
  private final String snapshot = namespace.ownerEpoch() + "/" + namespace.graphDatabaseId();
  private final Set<Ticket> tickets = new HashSet<>();
  private final long firstGeneration;
  private final long lastGeneration;
  private long nextGeneration;
  private long admitted;
  private long published;
  private long rejected;
  private boolean closing;
  private boolean closeRunning;
  private boolean storeClosed;
  @Nullable private IOException firstFailure;
  private boolean failureReported;
  private SettableFuture<Void> closed = SettableFuture.create();
  @Nullable private volatile BiConsumer<ConfiguredTargetKey, RuleConfiguredTargetValue> beforeWrite;

  /** Test-only I/O gate, installed before admission; never changes a producer's returned value. */
  @VisibleForTesting
  public synchronized void setBeforeWriteForTesting(
      BiConsumer<ConfiguredTargetKey, RuleConfiguredTargetValue> observer) {
    if (admitted != 0 || closing) {
      throw new IllegalStateException(
          "Install the writer gate before native publication admission");
    }
    beforeWrite = Objects.requireNonNull(observer);
  }

  /** Opens no threads; initialization performs store I/O and belongs on the command coordinator. */
  public NativeConfiguredTargetPublisher(
      SqliteCompletionStore store,
      Executor io,
      FileSystem fs,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String runtimeIdentity,
      Limits limits)
      throws IOException {
    this.store = Objects.requireNonNull(store);
    this.io = Objects.requireNonNull(io);
    this.limits = Objects.requireNonNull(limits);
    codec =
        new NativeConfiguredTargetValueCodec(
            fs,
            optionClasses,
            runtimeIdentity,
            limits.serialization(),
            limits.maximumRecordBytes());
    publications = new ByteBudget(limits.publicationBytes());
    resident = new ByteBudget(limits.residentBytes());
    reads = new ByteBudget(limits.readBytes());
    readOwners = new ByteBudget(limits.readOwnerBytes());
    store.registerGraphNamespace(namespace);
    var range =
        store.reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, GENERATIONS);
    firstGeneration = nextGeneration = range.firstInclusive();
    lastGeneration = range.lastInclusive();
    var adapter = new NativeConfiguredTargetGenerationAdapter(codec, reads);
    generations =
        new MutableGenerationRegistry<>(
            store,
            new MutableGenerationRegistry.Adapter<RuleConfiguredTargetValue>() {
              @Override
              public String formatId() {
                return codec.formatId();
              }

              @Override
              public RuleConfiguredTargetValue decode(SqliteCompletionStore backing, Pin pin)
                  throws Exception {
                var value = adapter.decode(backing, pin);
                validateBinding(value, pin);
                return value;
              }

              @Override
              public void validateMaterialized(
                  RuleConfiguredTargetValue value, SqliteCompletionStore backing, Pin pin)
                  throws Exception {
                validateBinding(value, pin);
                adapter.validateMaterialized(value, backing, pin);
              }

              @Override
              public void bind(RuleConfiguredTargetValue value, MutationAccess access) {
                adapter.bind(value, access);
              }

              @Override
              public void clear(RuleConfiguredTargetValue value, ClearState state) {
                adapter.clear(value, state);
              }

              @Override
              public void clear(
                  RuleConfiguredTargetValue value, ClearState state, MutationAccess access) {
                adapter.clear(value, state, access);
              }
            },
            io,
            resident,
            32);
    bridge = new MutableValueReadBridge<>(generations, readOwners);
  }

  /**
   * Nonblocking, fail-fast admission before the native rule factory, never a retroactive charge.
   */
  public synchronized Ticket begin(ConfiguredTargetKey key) throws IOException {
    if (closing) {
      throw new IOException("Finite configured-target publisher is retiring");
    }
    if (firstFailure != null) {
      throw new IOException(
          "Finite configured-target publisher has an unreported failure", firstFailure);
    }
    long charge =
        publicationCharge(
            limits.maximumRecordBytes(), limits.declaredResidentBytes(), limits.serialization());
    if (tickets.size() >= limits.maximumTickets() || nextGeneration > lastGeneration) {
      rejected++;
      throw new IOException(
          "Finite configured-target publication ticket/generation capacity exhausted");
    }
    ByteBudget.Lease reservation = publications.tryAcquire(charge);
    if (reservation == null) {
      rejected++;
      throw new IOException(
          "Native filegroup publication requires "
              + charge
              + " declared working-set bytes; available publication capacity is insufficient");
    }
    try {
      var ticket = new Ticket(key, nativeKey(key), nextGeneration++, reservation);
      tickets.add(ticket);
      admitted++;
      return ticket;
    } catch (IOException | RuntimeException | Error failure) {
      reservation.close();
      throw failure;
    }
  }

  public record Snapshot(
      long admitted,
      long published,
      long rejected,
      int pendingTickets,
      long publicationBytes,
      long residentBytes,
      long readBytes,
      long readOwnerBytes,
      long decodes,
      boolean closing,
      boolean storeClosed) {}

  public synchronized Snapshot snapshot() {
    return new Snapshot(
        admitted,
        published,
        rejected,
        tickets.size(),
        publications.snapshot().usedBytes(),
        resident.snapshot().usedBytes(),
        reads.snapshot().usedBytes(),
        readOwners.snapshot().usedBytes(),
        generations.snapshot().decodes(),
        closing,
        storeClosed);
  }

  private void recordFailure(Throwable failure) {
    SettableFuture<Void> report;
    IOException recorded;
    synchronized (this) {
      if (firstFailure == null) {
        firstFailure =
            new IOException("Finite native configured-target publication failed", failure);
      }
      recorded = firstFailure;
      report = closing ? closed : null;
    }
    if (report != null) {
      report.setException(recorded);
    }
  }

  private void retired(Ticket ticket) {
    synchronized (this) {
      tickets.remove(ticket);
    }
    finishCloseIfReady();
  }

  /** Fences new publication/reads, owns late writers, and closes the store only after every pin. */
  public ListenableFuture<Void> closeAsync() {
    List<Ticket> pending;
    synchronized (this) {
      closing = true;
      if (closed.isDone() && !storeClosed && !closeRunning) {
        closed = SettableFuture.create();
      } else if (storeClosed) {
        if (firstFailure != null && !failureReported) {
          failureReported = true;
          return Futures.immediateFailedFuture(firstFailure);
        }
        return Futures.immediateVoidFuture();
      }
      pending = List.copyOf(tickets);
    }
    for (Ticket ticket : pending) {
      ticket.close();
    }
    var unused = bridge.closeAsync();
    bridge.retry();
    generations.retry();
    finishCloseIfReady();
    synchronized (this) {
      return Futures.nonCancellationPropagating(closed);
    }
  }

  private void finishCloseIfReady() {
    SettableFuture<Void> result;
    synchronized (this) {
      if (!closing || closeRunning || !tickets.isEmpty() || storeClosed) {
        return;
      }
      closeRunning = true;
      result = closed;
    }
    try {
      var readFence = bridge.closeAsync();
      var generationFence = generations.closeAsync();
      var finished =
          Futures.whenAllComplete(readFence, generationFence)
              .call(
                  () -> {
                    Futures.getDone(readFence);
                    Futures.getDone(generationFence);
                    store.close();
                    synchronized (NativeConfiguredTargetPublisher.this) {
                      storeClosed = true;
                    }
                    return null;
                  },
                  io);
      finished.addListener(
          () -> {
            Throwable failure = null;
            try {
              Futures.getDone(finished);
            } catch (ExecutionException e) {
              failure = e.getCause();
            } catch (RuntimeException | Error e) {
              failure = e;
            }
            synchronized (NativeConfiguredTargetPublisher.this) {
              closeRunning = false;
              if (failure == null && firstFailure != null && !failureReported) {
                failureReported = true;
                failure = firstFailure;
              }
            }
            if (failure == null) {
              result.set(null);
            } else {
              result.setException(failure);
            }
          },
          MoreExecutors.directExecutor());
    } catch (RuntimeException | Error failure) {
      synchronized (this) {
        closeRunning = false;
      }
      result.setException(failure);
    }
  }

  public final class Ticket implements AutoCloseable {
    private final ConfiguredTargetKey key;
    private final Digest nativeBinding;
    private final long sequence;
    private final SettableFuture<MutableGeneration> ready = SettableFuture.create();
    private final SkyValueReference readsReference;
    @Nullable private ByteBudget.Lease reservation;
    @Nullable private RuleConfiguredTargetValue original;
    @Nullable private ReadyResult completion;
    @Nullable private MutableGenerationRegistry<RuleConfiguredTargetValue>.Scope producer;
    private boolean started;
    private boolean ioFinished;
    private boolean abandoned;
    private boolean graphPublished;
    private boolean cleaning;
    private boolean retired;

    private Ticket(
        ConfiguredTargetKey key,
        Digest nativeBinding,
        long sequence,
        ByteBudget.Lease reservation) {
      this.key = key;
      this.nativeBinding = nativeBinding;
      this.sequence = sequence;
      this.reservation = reservation;
      readsReference =
          bridge.referenceWhenPublished(ready, limits.declaredResidentBytes(), IDENTITY_CHARACTERS);
    }

    /**
     * Transfers a still-private result. Any failure after this call remains owned by this ticket.
     */
    public SkyValueReference publish(ConfiguredTargetValue value) throws IOException {
      synchronized (this) {
        if (started
            || abandoned
            || !(value instanceof RuleConfiguredTargetValue rule)
            || rule.getConfiguredTarget() == null
            || !key.equals(rule.getConfiguredTarget().getLookupKey())) {
          throw new IOException("Unsupported or differently keyed native filegroup publication");
        }
        original = rule;
        started = true;
      }
      try {
        io.execute(this::write);
      } catch (RuntimeException | Error failure) {
        fail(failure);
      }
      return new PublishedReference();
    }

    private void write() {
      try {
        MutableGeneration identity = encodeAndAdmit();
        if (identity == null) {
          synchronized (this) {
            ioFinished = true;
          }
          cleanup();
          return;
        }
        ListenableFuture<Void> bound;
        synchronized (this) {
          bound = Objects.requireNonNull(producer).whenReady();
        }
        bound.addListener(
            () -> {
              try {
                Futures.getDone(bound);
                ReadyResult completed;
                synchronized (Ticket.this) {
                  completed = completion;
                }
                Objects.requireNonNull(completed).close();
                synchronized (Ticket.this) {
                  completion = null;
                  ioFinished = true;
                }
                // Encoding stack/buffers are gone before this readiness can wake native
                // publication.
                ready.set(identity);
                cleanup();
              } catch (ExecutionException e) {
                fail(e.getCause());
              } catch (RuntimeException | Error e) {
                fail(e);
              }
            },
            MoreExecutors.directExecutor());
      } catch (Exception | Error failure) {
        fail(failure);
      }
    }

    @Nullable
    private MutableGeneration encodeAndAdmit() throws Exception {
      RuleConfiguredTargetValue value;
      ByteBudget.Lease charge;
      synchronized (this) {
        if (abandoned) {
          return null;
        }
        value = Objects.requireNonNull(original);
        charge = Objects.requireNonNull(reservation);
      }
      var observer = beforeWrite;
      if (observer != null) {
        observer.accept(key, value);
      }
      var output = new FixedOutput(limits.maximumRecordBytes());
      codec.write(value, output); // Unsupported native providers/conditions fail; never fall back.
      byte[] bytes = output.copy();
      ByteBudget staging = charge.subBudget(limits.maximumRecordBytes() + 16384L);
      MutableGeneration identity;
      try (var batch = store.newBatch(staging)) {
        Digest payload = batch.put(bytes, List.of());
        var candidateKey =
            new CandidateKey(
                "ct:" + sequence + ":" + nativeBinding.hex(), snapshot, codec.formatId());
        Digest certificate = batch.put(certificate(candidateKey, payload), List.of(payload));
        var candidate = new Candidate(candidateKey, payload, certificate);
        identity = new MutableGeneration(namespace, sequence, nativeBinding, candidate);
        // Cleanup cannot run until ioFinished. Do not hold the ticket monitor across store work:
        // closeAsync must be able to fence a writer while another store operation is delayed.
        synchronized (this) {
          if (abandoned) {
            return null;
          }
        }
        ReadyResult completed = batch.completeMutable(identity, ClearState.NONE);
        synchronized (this) {
          completion = completed;
        }
        batch.commit();
        Futures.getDone(Objects.requireNonNull(completion).durableReady());
      }
      synchronized (this) {
        if (abandoned) {
          return null;
        }
      }
      var admitted = generations.admitMaterialized(identity, limits.declaredResidentBytes(), value);
      synchronized (this) {
        producer = admitted;
      }
      return identity;
    }

    private void fail(Throwable failure) {
      recordFailure(failure);
      synchronized (this) {
        abandoned = true;
        ioFinished = true;
      }
      ready.setException(failure);
      cleanup();
    }

    @Override
    public void close() {
      synchronized (this) {
        abandoned = true;
        if (!started) {
          ioFinished = true;
        }
      }
      ready.setException(new IOException("Native configured-target publication was abandoned"));
      cleanup();
    }

    private void cleanup() {
      synchronized (this) {
        if (!ioFinished || (!abandoned && !graphPublished) || cleaning || retired) {
          return;
        }
        cleaning = true;
      }
      try {
        io.execute(this::cleanupOwned);
      } catch (RuntimeException | Error failure) {
        synchronized (this) {
          cleaning = false;
        }
        recordFailure(failure);
      }
    }

    private void cleanupOwned() {
      boolean finished = false;
      try {
        // Store pin operations stay on the I/O executor. Graph publication only releases a Scope
        // after the writer already closed the completion pin.
        ReadyResult pin;
        synchronized (this) {
          pin = completion;
        }
        if (pin != null) {
          pin.close();
          synchronized (this) {
            completion = null;
          }
        }
        MutableGenerationRegistry<RuleConfiguredTargetValue>.Scope scope;
        synchronized (this) {
          scope = producer;
        }
        if (scope != null) {
          scope.close();
          synchronized (this) {
            producer = null;
          }
        }
        ByteBudget.Lease charge;
        synchronized (this) {
          original = null;
          charge = reservation;
        }
        if (charge != null) {
          charge.close();
          synchronized (this) {
            reservation = null;
          }
        }
        synchronized (this) {
          retired = true;
        }
        finished = true;
      } catch (RuntimeException | Error failure) {
        recordFailure(failure);
      } finally {
        synchronized (this) {
          cleaning = false;
        }
        if (finished) {
          retired(this);
        }
      }
    }

    private final class PublishedReference implements SkyValueReference {
      @Override
      public boolean usesReadScopes() {
        return true;
      }

      @Override
      public ReadScope openReadScope() {
        return readsReference.openReadScope();
      }

      @Override
      public Residency residencyForDiagnostics() {
        return readsReference.residencyForDiagnostics();
      }

      @Override
      public Lease acquireResident() {
        return readsReference.acquireResident();
      }

      @Override
      public ListenableFuture<Void> requestResident() {
        return readsReference.requestResident();
      }

      @Override
      public SkyValue readBlocking() {
        return readsReference.readBlocking();
      }

      @Override
      public void graphPublished(SkyKey publishedKey, Version version) {
        if (!key.equals(publishedKey)) {
          throw new IllegalArgumentException("Native filegroup published under a different key");
        }
        Objects.requireNonNull(version);
        synchronized (Ticket.this) {
          if (graphPublished) {
            return;
          }
          if (!ioFinished || abandoned || producer == null || !ready.isDone()) {
            throw new IllegalStateException("Native filegroup published before durable ownership");
          }
          if (!graphPublished) {
            graphPublished = true;
            synchronized (NativeConfiguredTargetPublisher.this) {
              published++;
            }
          }
        }
        cleanup();
      }
    }
  }

  private void validateBinding(RuleConfiguredTargetValue value, Pin pin) throws IOException {
    var target = Objects.requireNonNull(value.getConfiguredTarget());
    if (!(target.getLookupKey() instanceof ConfiguredTargetKey key)) {
      throw new IOException("Native filegroup payload has no configured-target identity");
    }
    Candidate candidate = pin.candidate();
    String semantic = candidate.key().semanticKey();
    if (!semantic.endsWith(":" + nativeKey(key).hex())) {
      throw new IOException("Native filegroup payload key differs from its durable binding");
    }
    byte[] expected = certificate(candidate.key(), candidate.value());
    try (var record = store.read(candidate.certificate(), reads)) {
      if (!record.bytes().equals(ByteBuffer.wrap(expected))) {
        throw new IOException("Native filegroup certificate differs from its exact generation");
      }
    }
  }

  private byte[] certificate(CandidateKey key, Digest payload) throws IOException {
    if (!snapshot.equals(key.snapshot()) || !codec.formatId().equals(key.codec())) {
      throw new IOException("Native filegroup certificate runtime/namespace differs");
    }
    String[] parts = key.semanticKey().split(":", -1);
    if (parts.length != 3 || !parts[0].equals("ct") || parts[2].length() != 64) {
      throw new IOException("Malformed native filegroup candidate identity");
    }
    try {
      long sequence = Long.parseLong(parts[1]);
      if (sequence < firstGeneration || sequence > lastGeneration) {
        throw new IOException("Native filegroup generation was not reserved by this publisher");
      }
      return ByteBuffer.allocate(CERTIFICATE_BYTES)
          .putInt(CERTIFICATE_MAGIC)
          .putLong(namespace.ownerEpoch().getMostSignificantBits())
          .putLong(namespace.ownerEpoch().getLeastSignificantBits())
          .putLong(namespace.graphDatabaseId().getMostSignificantBits())
          .putLong(namespace.graphDatabaseId().getLeastSignificantBits())
          .putLong(sequence)
          .put(HexFormat.of().parseHex(parts[2]))
          .put(HexFormat.of().parseHex(payload.hex()))
          .put(sha256().digest(codec.formatId().getBytes(StandardCharsets.UTF_8)))
          .array();
    } catch (IllegalArgumentException failure) {
      throw new IOException("Malformed native filegroup generation binding", failure);
    }
  }

  private static Digest nativeKey(ConfiguredTargetKey key) throws IOException {
    MessageDigest digest = sha256();
    for (String field :
        List.of(
            boundedLabel(key.getLabel()),
            key.getConfigurationKey() == null
                ? "null"
                : key.getConfigurationKey().getOptionsChecksum(),
            key.getExecutionPlatformLabel() == null
                ? "null"
                : boundedLabel(key.getExecutionPlatformLabel()),
            Boolean.toString(key.shouldApplyRuleTransition()))) {
      if (field.length() > MAX_KEY_CHARACTERS) {
        throw new IOException("Native filegroup key exceeds declared identity working set");
      }
      byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
      digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
      digest.update(bytes);
    }
    return new Digest(HexFormat.of().formatHex(digest.digest()));
  }

  private static String boundedLabel(Label label) throws IOException {
    if (!label.getRepository().isVisible()) {
      throw new IOException("Native filegroup publication requires a visible repository label");
    }
    long length =
        (long) label.getRepository().getName().length()
            + label.getPackageName().length()
            + label.getName().length()
            + 5;
    if (length > MAX_KEY_CHARACTERS) {
      throw new IOException("Native filegroup label exceeds declared identity working set");
    }
    return label.getCanonicalForm();
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static final class FixedOutput extends OutputStream {
    private final byte[] bytes;
    private int used;

    FixedOutput(int maximum) {
      bytes = new byte[maximum];
    }

    @Override
    public void write(int value) throws IOException {
      if (used == bytes.length) {
        throw new IOException("Native filegroup record exceeds working set");
      }
      bytes[used++] = (byte) value;
    }

    @Override
    public void write(byte[] value, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, value.length);
      if (length > bytes.length - used) {
        throw new IOException("Native filegroup record exceeds working set");
      }
      System.arraycopy(value, offset, bytes, used, length);
      used += length;
    }

    byte[] copy() {
      return Arrays.copyOf(bytes, used);
    }
  }
}
