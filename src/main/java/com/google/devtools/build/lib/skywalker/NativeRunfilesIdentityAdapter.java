// Copyright 2026 The Bazel Authors. All Rights Reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.SymlinkEntry;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.annotation.Nullable;

/**
 * Standalone finite raw-alias prerequisite. No pager, evaluator, persistent store or CLI hookup.
 *
 * <p>An authenticated in-process descriptor binds strict codec bytes and their original identity
 * partition. Canonical representatives are weak: live native aliases remain authoritative without
 * caller tokens, and a live representative is never discarded for admission. This follows the
 * bounded weak-wrapper pattern in DiskBackedProcessableGraph. Different but equal native objects
 * receive different partition IDs. Collected representatives refund their own descriptor charge; an
 * authenticated later restore may re-admit that exact ID. IDs are never reused for another
 * partition. Native graph namespace/generation provenance is supplied by the caller, not invented
 * or recovered by this component.
 *
 * <p>The finite identity domain is tree, Runfiles, nonempty nested-set wrapper/backing array,
 * SymlinkEntry, artifact, regular file metadata, rich wrapper and its computed metadata proxy. It
 * excludes arbitrary aliases of immutable lists, roots, options and paths. Original semantic fields
 * must remain immutable throughout their graph generation, and callers must exclude concurrent
 * native mutation during publication and restoration. The one admitted native field with a public
 * mutator, Runfiles conflict policy, is checked against the authenticated decoded state before
 * reuse and before commit; detected changes reject restoration. Derived artifact keys have already
 * passed native one-shot assignment; native regular metadata forbids callers from modifying its
 * digest. Only mapping-cache-disabled trees with an already materialized artifact union are
 * accepted. No whole-tree reclamation is claimed: analysis/actions may retain the original closure
 * indefinitely.
 *
 * <p>Charges are declared structural bounds, not measured heap. Caller-owned encoded byte arrays,
 * returned native values and pre-existing native aliases are outside this component's retained byte
 * domain. Operations reserve bounded codec/reconstruction working space before allocating. There
 * are no internal threads, I/O, blocking permits, callback executions under the authority monitor,
 * or strong original-object caches.
 */
public final class NativeRunfilesIdentityAdapter implements AutoCloseable {
  private static final int MAX_NODES = 64;
  private static final int MAX_EDGES = 256;
  private static final int MAX_FILES = 16;
  private static final int MAX_ATTEMPTS = 4;
  private static final long SLOT_BYTES = 1024;
  private static final long ATTEMPT_BYTES = 256;
  private static final long CONTROL_BYTES = 4096;
  // At most 256 structural edges, 256 path characters, 64 prefix characters and 16
  // segments: the codec's conservative path-work formula is below 32 MiB. The remainder
  // admits finite maps, partition walks, native wrappers and digest work for 16 files.
  private static final long REBUILD_BYTES = 40L << 20;
  private static final long CODEC_WORK_BYTES = 64L << 20;
  private static final Class<?> PROXY_CLASS =
      FileArtifactValue.createSymlinkTreeProxy(new byte[0]).getClass();

  public enum Kind {
    ARTIFACT,
    METADATA,
    SYMLINK,
    ARRAY,
    SET,
    RUNFILES,
    TREE,
    RICH,
    PROXY
  }

  public record Partition(Kind kind, long id, String nativeClass, ImmutableList<Integer> children) {
    public Partition {
      Objects.requireNonNull(kind);
      Objects.requireNonNull(nativeClass);
      Objects.requireNonNull(children);
      if (id <= 0 || nativeClass.length() > 256 || children.size() > MAX_EDGES) {
        throw new IllegalArgumentException("Invalid runfiles identity partition");
      }
    }
  }

  public record Descriptor(
      GraphNamespace namespace,
      GraphOwner owner,
      long pageId,
      String codec,
      Digest candidate,
      Digest certificate,
      int encodedBytes,
      ImmutableList<Partition> partitions) {
    public Descriptor {
      Objects.requireNonNull(namespace);
      Objects.requireNonNull(owner);
      Objects.requireNonNull(codec);
      Objects.requireNonNull(candidate);
      Objects.requireNonNull(certificate);
      Objects.requireNonNull(partitions);
      if (pageId <= 0
          || codec.length() > 256
          || encodedBytes < 1
          || partitions.size() > MAX_NODES) {
        throw new IllegalArgumentException("Invalid runfiles identity descriptor");
      }
    }
  }

  /** Caller-owned encoded bytes; the authority retains only the immutable descriptor. */
  public record Published(Descriptor descriptor, byte[] bytes) {}

  public record Snapshot(
      int pages, int livePartitions, int attempts, long budgetBytes, boolean closed) {}

  private final NativeRunfilesValueCodec codec;
  private final UUID authority = UUID.randomUUID();
  private final GraphNamespace namespace;
  private final ByteBudget budget;
  private final int maximumPartitions;
  private final int maximumPages;
  private final int maximumRecordBytes;
  private final ByteBudget.Lease control;
  private final Map<Long, Slot> slots = new HashMap<>();
  private final Map<Long, Page> pages = new HashMap<>();
  private final List<RestoreAttempt> attempts = new ArrayList<>();
  private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
  private long nextPartition;
  private long nextPage;
  private boolean closed;
  private boolean controlReleased;
  private boolean closeRefundsRunning;
  private int pendingRefunds;
  private volatile Runnable beforeRestoreCommit = () -> {};
  private volatile Runnable beforePublishCommit = () -> {};

  private static final class Slot extends WeakReference<Object> {
    final Partition partition;
    final ByteBudget.Lease charge;

    Slot(Object value, ReferenceQueue<Object> queue, Partition partition, ByteBudget.Lease charge) {
      super(value, queue);
      this.partition = partition;
      this.charge = charge;
    }
  }

  private record Page(Descriptor descriptor, ByteBudget.Lease charge) {}

  public NativeRunfilesIdentityAdapter(
      NativeRunfilesValueCodec codec,
      GraphNamespace namespace,
      ByteBudget budget,
      int maximumPartitions,
      int maximumPages,
      int maximumRecordBytes)
      throws IOException {
    this.codec = Objects.requireNonNull(codec);
    this.namespace = Objects.requireNonNull(namespace);
    this.budget = Objects.requireNonNull(budget);
    if (maximumPartitions < 1
        || maximumPartitions > 256
        || maximumPages < 1
        || maximumPages > 16
        || maximumRecordBytes < 256
        || maximumRecordBytes > (4 << 20)
        || codec.declaredAllocationBytes() > CODEC_WORK_BYTES) {
      throw new IllegalArgumentException("Invalid finite runfiles identity limits");
    }
    this.maximumPartitions = maximumPartitions;
    this.maximumPages = maximumPages;
    this.maximumRecordBytes = maximumRecordBytes;
    control = reserve(CONTROL_BYTES);
  }

  private ByteBudget.Lease reserve(long bytes) throws IOException {
    ByteBudget.Lease result;
    try {
      result = budget.tryAcquire(bytes);
    } catch (IllegalArgumentException insufficientDomain) {
      throw new IOException("Runfiles identity reservation exceeds budget", insufficientDomain);
    }
    if (result == null) {
      throw new IOException("Runfiles identity capacity exhausted");
    }
    return result;
  }

  private long operationBytes() {
    // One decoded codec closure plus one reconstruction workspace. A losing iteration exposes
    // none of its new objects, so its workspace is reclaimable before the next reconstruction.
    // No reconstructed nested set is interned and mapping caching is explicitly disabled.
    return CODEC_WORK_BYTES + REBUILD_BYTES + 3L * maximumRecordBytes;
  }

  private final class BoundedOutput extends OutputStream {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    @Override
    public void write(int value) throws IOException {
      require(bytes.size() < maximumRecordBytes, "Runfiles identity record exceeds limit");
      bytes.write(value);
    }

    @Override
    public void write(byte[] input, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, input.length);
      require(
          length <= maximumRecordBytes - bytes.size(), "Runfiles identity record exceeds limit");
      bytes.write(input, offset, length);
    }

    byte[] toByteArray() {
      return bytes.toByteArray();
    }
  }

  /** Refunds only the exact dead weak representative, never a replacement installed for its ID. */
  public void collect() {
    var refunds = new ArrayList<ByteBudget.Lease>();
    synchronized (this) {
      Slot dead;
      while ((dead = (Slot) collected.poll()) != null) {
        if (slots.remove(dead.partition.id(), dead)) {
          refunds.add(dead.charge);
        }
      }
      var iterator = slots.values().iterator();
      while (iterator.hasNext()) {
        Slot slot = iterator.next();
        if (slot.get() == null) {
          iterator.remove();
          refunds.add(slot.charge);
        }
      }
      pendingRefunds += refunds.size();
    }
    refundTracked(refunds);
  }

  private void refundTracked(List<ByteBudget.Lease> refunds) {
    try {
      refunds.forEach(ByteBudget.Lease::close);
    } finally {
      synchronized (this) {
        pendingRefunds -= refunds.size();
      }
    }
  }

  public Published publish(GraphOwner owner, ActionLookupData key, ActionExecutionValue original)
      throws IOException {
    Objects.requireNonNull(owner);
    require(
        owner.runtimeEpoch().equals(namespace.ownerEpoch()) && owner.valueGeneration() > 0,
        "Wrong runfiles identity owner namespace/generation");
    var attempt = newAttempt();
    begin(attempt);
    try (var work = reserve(operationBytes())) {
      collect();
      var output = new BoundedOutput();
      try {
        codec.write(key, original, output);
      } catch (SerializationException invalid) {
        throw new IOException("Runfiles identity payload is outside the strict codec", invalid);
      }
      byte[] bytes = output.toByteArray();
      require(bytes.length <= maximumRecordBytes, "Runfiles identity record exceeds limit");
      Graph graph = Graph.capture(original);
      // The wire omits the computed proxy. Validate it once against a fresh native computation
      // after finite shape admission, before authenticating any weak identities. This temporary
      // mapping/digest work uses the same reserved REBUILD_BYTES workspace as restoration.
      graph.checkOriginalProxy();
      beforePublishCommit.run();
      var refunds = new ArrayList<ByteBudget.Lease>();
      try {
        synchronized (this) {
          require(!closed && !attempt.cancelled, "Runfiles identity authority is closed");
          require(pages.size() < maximumPages, "Runfiles identity page capacity exhausted");
          for (Page page : pages.values()) {
            require(
                !page.descriptor().owner().equals(owner),
                "Runfiles identity owner already published");
          }
          var ids = new long[graph.nodes.size()];
          int missing = 0;
          for (int i = 0; i < ids.length; i++) {
            Node node = graph.nodes.get(i);
            for (Slot slot : slots.values()) {
              if (slot.get() == node.value) {
                require(
                    slot.partition.kind() == node.kind
                        && slot.partition.nativeClass().equals(node.value.getClass().getName()),
                    "Native identity changed partition kind");
                ids[i] = slot.partition.id();
                break;
              }
            }
            if (ids[i] == 0) {
              ids[i] = Math.incrementExact(nextPartition);
              nextPartition = ids[i];
              missing++;
            }
          }
          require(
              missing <= maximumPartitions - slots.size(),
              "Runfiles identity partition capacity exhausted");
          var partitionList = ImmutableList.<Partition>builderWithExpectedSize(ids.length);
          for (int i = 0; i < ids.length; i++) {
            Node node = graph.nodes.get(i);
            partitionList.add(
                new Partition(node.kind, ids[i], node.value.getClass().getName(), node.children));
          }
          var partitions = partitionList.build();
          long pageId = Math.incrementExact(nextPage);
          nextPage = pageId;
          Digest candidate = digest(bytes);
          Digest certificate = certificate(owner, pageId, candidate, bytes.length, partitions);
          var descriptor =
              new Descriptor(
                  namespace,
                  owner,
                  pageId,
                  codec.formatId(),
                  candidate,
                  certificate,
                  bytes.length,
                  partitions);
          ByteBudget.Lease pageCharge = reserve(1024L + 1024L * partitions.size());
          refunds.add(pageCharge);
          var staged = new ArrayList<Slot>();
          for (int i = 0; i < ids.length; i++) {
            if (!slots.containsKey(ids[i])) {
              ByteBudget.Lease charge = reserve(SLOT_BYTES);
              refunds.add(charge);
              staged.add(new Slot(graph.nodes.get(i).value, collected, partitions.get(i), charge));
            }
          }
          for (Slot slot : staged) {
            slots.put(slot.partition.id(), slot);
          }
          pages.put(pageId, new Page(descriptor, pageCharge));
          refunds.clear();
          return new Published(descriptor, bytes);
        }
      } finally {
        refunds.forEach(ByteBudget.Lease::close);
      }
    } finally {
      finish(attempt);
    }
  }

  public final class RestoreAttempt implements AutoCloseable {
    private final ByteBudget.Lease charge;
    private boolean running;
    private boolean finished;
    private boolean cancelled;

    private RestoreAttempt(ByteBudget.Lease charge) {
      this.charge = charge;
    }

    public void cancel() {
      boolean refund = false;
      synchronized (NativeRunfilesIdentityAdapter.this) {
        cancelled = true;
        if (!running && !finished) {
          finished = true;
          refund = true;
        }
      }
      if (refund) {
        charge.close();
        synchronized (NativeRunfilesIdentityAdapter.this) {
          attempts.remove(this);
        }
      }
    }

    @Override
    public void close() {
      cancel();
    }
  }

  public synchronized RestoreAttempt newAttempt() throws IOException {
    require(
        !closed && attempts.size() < MAX_ATTEMPTS, "Runfiles restore attempt capacity unavailable");
    var attempt = new RestoreAttempt(reserve(ATTEMPT_BYTES));
    attempts.add(attempt);
    return attempt;
  }

  private synchronized void begin(RestoreAttempt attempt) throws IOException {
    require(
        attempts.contains(attempt) && !attempt.running && !attempt.finished && !attempt.cancelled,
        "Runfiles restore attempt is unavailable");
    attempt.running = true;
  }

  private void finish(RestoreAttempt attempt) {
    // Keep the fence registered until its last charge has physically been refunded. Lease
    // completion may invoke caller listeners, so the refund is outside the authority monitor.
    attempt.charge.close();
    synchronized (this) {
      attempt.running = false;
      attempt.finished = true;
      attempts.remove(attempt);
    }
  }

  public ActionExecutionValue restore(
      GraphOwner expectedOwner, ActionLookupData key, Descriptor descriptor, byte[] encoded)
      throws IOException {
    try (var attempt = newAttempt()) {
      return restore(expectedOwner, key, descriptor, encoded, attempt);
    }
  }

  public ActionExecutionValue restore(
      GraphOwner expectedOwner,
      ActionLookupData key,
      Descriptor descriptor,
      byte[] encoded,
      RestoreAttempt attempt)
      throws IOException {
    begin(attempt);
    try (var work = reserve(operationBytes())) {
      synchronized (this) {
        checkRestore(expectedOwner, descriptor, attempt);
      }
      require(
          encoded.length == descriptor.encodedBytes() && encoded.length <= maximumRecordBytes,
          "Runfiles identity payload length mismatch");
      byte[] bytes = encoded.clone();
      require(digest(bytes).equals(descriptor.candidate()), "Runfiles identity candidate mismatch");
      Graph decoded;
      try {
        decoded = Graph.capture(codec.read(key, bytes));
      } catch (SerializationException invalid) {
        throw new IOException("Runfiles identity payload failed strict decoding", invalid);
      }
      decoded.checkShape(descriptor.partitions());
      for (int retry = 0; retry <= MAX_NODES; retry++) {
        collect();
        Object[] observed = new Object[decoded.nodes.size()];
        synchronized (this) {
          checkRestore(expectedOwner, descriptor, attempt);
          for (int i = 0; i < observed.length; i++) {
            Slot slot = slots.get(descriptor.partitions().get(i).id());
            if (slot != null) {
              Partition part = descriptor.partitions().get(i);
              require(
                  slot.partition.kind() == part.kind()
                      && slot.partition.nativeClass().equals(part.nativeClass()),
                  "Runfiles identity canonical partition mismatch");
              observed[i] = slot.get();
            }
          }
        }
        // Native reconstruction and the test pause occur outside the authority monitor.
        decoded.checkMutableFields(observed);
        Object[] canonical = decoded.rebuild(observed);
        ActionExecutionValue result = decoded.envelope(canonical);
        if (retry == 0) {
          beforeRestoreCommit.run();
        }
        decoded.checkMutableFields(observed);
        var refunds = new ArrayList<ByteBudget.Lease>();
        try {
          synchronized (this) {
            checkRestore(expectedOwner, descriptor, attempt);
            boolean raced = false;
            int missing = 0;
            for (int i = 0; i < observed.length; i++) {
              Partition partition = descriptor.partitions().get(i);
              Slot slot = slots.get(partition.id());
              Object current = slot == null ? null : slot.get();
              if (current != null && current != observed[i]) {
                raced = true;
                break;
              }
              if (slot == null) {
                missing++;
              }
            }
            if (raced) {
              continue;
            }
            require(
                missing <= maximumPartitions - slots.size(),
                "Runfiles identity restore capacity exhausted");
            var staged = new ArrayList<Slot>();
            for (int i = 0; i < canonical.length; i++) {
              Partition partition = descriptor.partitions().get(i);
              Slot current = slots.get(partition.id());
              if (current == null || current.get() == null) {
                ByteBudget.Lease charge = reserve(SLOT_BYTES);
                refunds.add(charge);
                staged.add(new Slot(canonical[i], collected, partition, charge));
              }
            }
            for (Slot slot : staged) {
              Slot replaced = slots.put(slot.partition.id(), slot);
              if (replaced != null) {
                refunds.add(replaced.charge);
              }
              refunds.remove(slot.charge);
            }
            return result;
          }
        } finally {
          refunds.forEach(ByteBudget.Lease::close);
        }
      }
      throw new IOException("Runfiles identity restore exceeded finite race bound");
    } finally {
      finish(attempt);
    }
  }

  private void checkRestore(GraphOwner expectedOwner, Descriptor descriptor, RestoreAttempt attempt)
      throws IOException {
    require(
        !closed && !attempt.cancelled && !Thread.currentThread().isInterrupted(),
        "Runfiles identity restore cancelled or retired");
    Page page = pages.get(descriptor.pageId());
    require(
        page != null
            && page.descriptor().equals(descriptor)
            && namespace.equals(descriptor.namespace())
            && expectedOwner.equals(descriptor.owner())
            && codec.formatId().equals(descriptor.codec()),
        "Runfiles identity descriptor binding mismatch or retired page");
  }

  /** Retires only this page; live raw aliases keep their separate weak-partition admission debt. */
  public void retire(Descriptor descriptor) throws IOException {
    Page removed;
    synchronized (this) {
      removed = pages.get(descriptor.pageId());
      require(
          removed != null && removed.descriptor().equals(descriptor),
          "Unknown runfiles identity page");
      pages.remove(descriptor.pageId());
      pendingRefunds++;
    }
    refundTracked(List.of(removed.charge()));
    collect();
  }

  public Snapshot snapshot() {
    collect();
    synchronized (this) {
      return new Snapshot(
          pages.size(), slots.size(), attempts.size(), budget.snapshot().usedBytes(), closed);
    }
  }

  void setBeforeRestoreCommitForTesting(Runnable hook) {
    beforeRestoreCommit = Objects.requireNonNull(hook);
  }

  void setBeforePublishCommitForTesting(Runnable hook) {
    beforePublishCommit = Objects.requireNonNull(hook);
  }

  @Override
  public void close() throws IOException {
    List<RestoreAttempt> pending;
    synchronized (this) {
      closed = true;
      pending = List.copyOf(attempts);
    }
    pending.forEach(RestoreAttempt::cancel);
    var refunds = new ArrayList<ByteBudget.Lease>();
    synchronized (this) {
      require(
          attempts.isEmpty() && pendingRefunds == 0 && !closeRefundsRunning,
          "Runfiles identity operations still retiring; retry close");
      closeRefundsRunning = true;
      for (Page page : pages.values()) {
        refunds.add(page.charge());
      }
      for (Slot slot : slots.values()) {
        refunds.add(slot.charge);
      }
      pages.clear();
      slots.clear();
      while (collected.poll() != null) {
        /* Drop stale notifications; charges are already collected. */
      }
      if (!controlReleased) {
        controlReleased = true;
        refunds.add(control);
      }
    }
    try {
      refunds.forEach(ByteBudget.Lease::close);
    } finally {
      synchronized (this) {
        closeRefundsRunning = false;
      }
    }
  }

  private Digest certificate(
      GraphOwner owner,
      long pageId,
      Digest candidate,
      int bytes,
      ImmutableList<Partition> partitions)
      throws IOException {
    var buffer = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(buffer)) {
      out.writeUTF("runfiles-identity-prerequisite-v2");
      out.writeUTF(authority.toString());
      out.writeUTF(namespace.ownerEpoch().toString());
      out.writeUTF(namespace.graphDatabaseId().toString());
      out.writeUTF(owner.runtimeEpoch().toString());
      out.writeLong(owner.nodeIncarnation());
      out.writeLong(owner.valueGeneration());
      out.writeLong(pageId);
      out.writeUTF(codec.formatId());
      out.writeUTF(candidate.hex());
      out.writeInt(bytes);
      out.writeInt(partitions.size());
      for (Partition part : partitions) {
        out.writeInt(part.kind().ordinal());
        out.writeLong(part.id());
        out.writeUTF(part.nativeClass());
        out.writeInt(part.children().size());
        for (int child : part.children()) {
          out.writeInt(child);
        }
      }
    }
    return digest(buffer.toByteArray());
  }

  private static Digest digest(byte[] bytes) {
    try {
      return new Digest(
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static void require(boolean condition, String message) throws IOException {
    if (!condition) {
      throw new IOException(message);
    }
  }

  private static final class Node {
    final Kind kind;
    final Object value;
    ImmutableList<Integer> children;

    Node(Kind kind, Object value) {
      this.kind = kind;
      this.value = value;
    }
  }

  /** Operation-private bounded native graph; no instance is retained by the adapter. */
  private static final class Graph {
    final List<Node> nodes = new ArrayList<>();
    final IdentityHashMap<Object, Integer> indices = new IdentityHashMap<>();
    int edges;
    int output;
    int rich;

    static Graph capture(ActionExecutionValue value) throws IOException {
      var graph = new Graph();
      graph.output = graph.visit(value.getAllFileValues().keySet().iterator().next(), 0);
      graph.rich = graph.visit(value.getRichArtifactData(), 0);
      return graph;
    }

    int visit(@Nullable Object value, int depth) throws IOException {
      if (value == null || value instanceof NestedSet<?> set && set.isEmpty()) {
        return -1;
      }
      require(depth <= 32, "Runfiles identity graph is too deep");
      Integer prior = indices.get(value);
      if (prior != null) {
        require(nodes.get(prior).children != null, "Cyclic runfiles identity graph");
        return prior;
      }
      require(nodes.size() < MAX_NODES, "Runfiles identity graph has too many partitions");
      Kind kind = kind(value);
      int index = nodes.size();
      var node = new Node(kind, value);
      indices.put(value, index);
      nodes.add(node);
      var childValues = new ArrayList<Object>();
      switch (kind) {
        case ARTIFACT -> checkPath(((Artifact) value).getExecPath().getPathString());
        case METADATA, PROXY -> {}
        case SYMLINK -> {
          var link = (SymlinkEntry) value;
          checkPath(link.getPath().getPathString());
          childValues.add(link.getArtifact());
        }
        case ARRAY -> {
          Object[] array = (Object[]) value;
          require(array.length <= 32, "Runfiles identity array is too wide");
          for (Object child : array) {
            childValues.add(child);
          }
        }
        case SET -> {
          var set = (NestedSet<?>) value;
          require(!set.isFromStorage(), "Stored runfiles identity set unsupported");
          childValues.add(set.getChildren());
        }
        case RUNFILES -> {
          var data = ((Runfiles) value).serializationData();
          require(
              data.cachedAllArtifacts() != null && data.prefix().length() <= 64,
              "Runfiles identity requires a pre-existing artifact union and bounded prefix");
          childValues.add(data.artifacts());
          childValues.add(data.symlinks());
          childValues.add(data.rootSymlinks());
          childValues.add(data.cachedAllArtifacts());
        }
        case TREE -> {
          var data = ((RunfilesTreeImpl) value).serializationData();
          require(
              !data.cacheMapping(), "Cached runfiles mappings require another identity adapter");
          checkPath(data.execPath().getPathString());
          if (data.originatingTargetRoot() != null) {
            checkPath(data.originatingTargetRoot().getExecPath().getPathString());
          }
          childValues.add(data.runfiles());
          childValues.add(data.repoMappingManifest());
        }
        case RICH -> {
          var data = ((RunfilesArtifactValue) value).serializationData();
          require(
              data.files().size() <= MAX_FILES
                  && data.trees().isEmpty()
                  && data.filesets().isEmpty(),
              "Runfiles identity file/tree/fileset shape exceeds finite subset");
          childValues.add(data.runfilesTree());
          childValues.addAll(data.files());
          childValues.addAll(data.fileValues());
          childValues.add(((RunfilesArtifactValue) value).getMetadata());
        }
      }
      require(childValues.size() <= MAX_EDGES - edges, "Runfiles identity edge limit exceeded");
      edges += childValues.size();
      var children = ImmutableList.<Integer>builderWithExpectedSize(childValues.size());
      for (Object child : childValues) {
        children.add(visit(child, depth + 1));
      }
      node.children = children.build();
      return index;
    }

    private static Kind kind(Object value) throws IOException {
      if (value instanceof Artifact) {
        return Kind.ARTIFACT;
      }
      if (value.getClass() == PROXY_CLASS) {
        return Kind.PROXY;
      }
      if (value instanceof FileArtifactValue) {
        return Kind.METADATA;
      }
      if (value instanceof SymlinkEntry) {
        return Kind.SYMLINK;
      }
      if (value instanceof Object[]) {
        return Kind.ARRAY;
      }
      if (value instanceof NestedSet<?>) {
        return Kind.SET;
      }
      if (value.getClass() == Runfiles.class) {
        return Kind.RUNFILES;
      }
      if (value.getClass() == RunfilesTreeImpl.class) {
        return Kind.TREE;
      }
      if (value.getClass() == RunfilesArtifactValue.class) {
        return Kind.RICH;
      }
      throw new IOException("Unsupported runfiles identity partition kind");
    }

    private static void checkPath(String path) throws IOException {
      require(path.length() <= 256, "Runfiles identity path exceeds finite bound");
      int segments = 1;
      for (int i = 0; i < path.length(); i++) {
        if (path.charAt(i) == '/') {
          segments++;
        }
      }
      require(segments <= 16, "Runfiles identity path has too many segments");
    }

    void checkShape(ImmutableList<Partition> expected) throws IOException {
      require(nodes.size() == expected.size(), "Runfiles identity partition count differs");
      for (int i = 0; i < nodes.size(); i++) {
        Node node = nodes.get(i);
        Partition part = expected.get(i);
        require(
            node.kind == part.kind()
                && node.value.getClass().getName().equals(part.nativeClass())
                && node.children.equals(part.children()),
            "Runfiles identity partition shape differs");
      }
    }

    void checkOriginalProxy() throws IOException {
      var original = (RunfilesArtifactValue) nodes.get(rich).value;
      var expected = original.withOverriddenRunfilesTree(original.getRunfilesTree()).getMetadata();
      require(
          original.getMetadata().getClass() == PROXY_CLASS
              && expected.equals(original.getMetadata()),
          "Runfiles identity original metadata proxy is inconsistent with native contents");
    }

    void checkMutableFields(Object[] observed) throws IOException {
      // Validate every partition, even if a live rich/tree shortcut bypasses its reconstruction.
      // Native public policy mutation is legal, but reusing changed state under old bytes is not.
      for (int i = 0; i < nodes.size(); i++) {
        if (nodes.get(i).kind == Kind.RUNFILES && observed[i] != null) {
          require(
              ((Runfiles) observed[i]).serializationData().conflictPolicy()
                  == ((Runfiles) nodes.get(i).value).serializationData().conflictPolicy(),
              "Runfiles identity conflict policy changed within generation");
        }
        if (nodes.get(i).kind == Kind.PROXY && observed[i] != null) {
          // The decoded native proxy is the LEFT operand. Check even when a live rich shortcut
          // would otherwise bypass reconstruction, and repeat after the precommit test seam.
          require(
              observed[i].getClass() == PROXY_CLASS && nodes.get(i).value.equals(observed[i]),
              "Runfiles identity metadata proxy changed within generation");
        }
      }
    }

    Object[] rebuild(Object[] observed) {
      Object[] result = observed.clone();
      for (int i = 0; i < nodes.size(); i++) {
        rebuild(i, result);
      }
      return result;
    }

    @SuppressWarnings("unchecked")
    private Object rebuild(int index, Object[] result) {
      if (result[index] != null) {
        return result[index];
      }
      Node node = nodes.get(index);
      Object[] children = new Object[node.children.size()];
      for (int i = 0; i < children.length; i++) {
        int child = node.children.get(i);
        children[i] = child < 0 ? null : rebuild(child, result);
      }
      result[index] =
          switch (node.kind) {
            case ARTIFACT, METADATA, PROXY -> node.value;
            case ARRAY -> children;
            case SYMLINK ->
                SymlinkEntry.fromSerialization(
                    ((SymlinkEntry) node.value).getPath(), (Artifact) children[0]);
            case SET -> {
              var set = (NestedSet<?>) node.value;
              yield NestedSet.forDeserialization(
                  set.getOrder(),
                  set.getApproxDepth(),
                  children[0],
                  set.getOwner(),
                  set.getIndex());
            }
            case RUNFILES -> {
              var data = ((Runfiles) node.value).serializationData();
              yield Runfiles.fromSerializationData(
                  new Runfiles.SerializationData(
                      data.prefix(),
                      set(children[0], data.artifacts()),
                      set(children[1], data.symlinks()),
                      set(children[2], data.rootSymlinks()),
                      data.conflictPolicy(),
                      set(children[3], data.cachedAllArtifacts())));
            }
            case TREE -> {
              var data = ((RunfilesTreeImpl) node.value).serializationData();
              yield RunfilesTreeImpl.fromSerializationData(
                  new RunfilesTreeImpl.SerializationData(
                      data.execPath(),
                      (Runfiles) children[0],
                      (Artifact) children[1],
                      data.originatingTargetRoot(),
                      data.buildRunfileLinks(),
                      false,
                      data.runfileSymlinksMode()));
            }
            case RICH -> {
              var data = ((RunfilesArtifactValue) node.value).serializationData();
              int count = data.files().size();
              var files = ImmutableList.<Artifact>builderWithExpectedSize(count);
              var values = ImmutableList.<FileArtifactValue>builderWithExpectedSize(count);
              for (int i = 0; i < count; i++) {
                files.add((Artifact) children[1 + i]);
                values.add((FileArtifactValue) children[1 + count + i]);
              }
              yield new RunfilesArtifactValue(
                      (RunfilesTreeImpl) children[0],
                      files.build(),
                      values.build(),
                      ImmutableList.of(),
                      ImmutableList.of(),
                      ImmutableList.of(),
                      ImmutableList.of())
                  .withCanonicalMetadataForSerialization(
                      (FileArtifactValue) children[1 + 2 * count]);
            }
          };
      return result[index];
    }

    @SuppressWarnings("unchecked")
    private static <T> NestedSet<T> set(@Nullable Object canonical, NestedSet<T> original) {
      return canonical == null ? original : (NestedSet<T>) canonical;
    }

    ActionExecutionValue envelope(Object[] canonical) {
      return ActionExecutionValue.create(
          ImmutableMap.of((Artifact) canonical[output], FileArtifactValue.RUNFILES_TREE_MARKER),
          ImmutableMap.of(),
          (RunfilesArtifactValue) canonical[rich],
          NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    }
  }
}
