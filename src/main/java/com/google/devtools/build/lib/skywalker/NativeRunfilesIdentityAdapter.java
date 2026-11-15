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
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl.MappingCache;
import com.google.devtools.build.lib.analysis.SymlinkEntry;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import javax.annotation.Nullable;

/**
 * Finite raw-alias authority, shared by standalone fixtures and the opt-in action pager.
 *
 * <p>An authenticated in-process descriptor binds strict codec bytes and their original identity
 * partition. Canonical representatives are weak: live native aliases remain authoritative without
 * caller tokens, and a live representative is never discarded for admission. This follows the
 * bounded weak-wrapper pattern in DiskBackedProcessableGraph. Different but equal native objects
 * receive different partition IDs. Collected representatives refund their own descriptor charge; an
 * authenticated later restore may re-admit that exact ID. IDs are never reused for another
 * partition. Typed graph or action-publication provenance is supplied by the caller, not invented
 * or recovered by this component. Action owners cannot impersonate graph node incarnations.
 *
 * <p>The finite identity domain is tree, Runfiles, nonempty nested-set wrapper/backing array,
 * SymlinkEntry, artifact, regular file metadata, rich wrapper and its computed metadata proxy. It
 * excludes arbitrary aliases of immutable lists, roots, options and paths. Original semantic fields
 * must remain immutable throughout their publication generation, and callers must exclude
 * concurrent native mutation during publication and restoration. The one admitted native field with
 * a public mutator, Runfiles conflict policy, is checked against the authenticated decoded state
 * before reuse and before commit; detected changes reject restoration. Derived artifact keys have
 * already passed native one-shot assignment; native regular metadata forbids callers from modifying
 * its digest. An admitted page strongly owns only its fixed-size mapping-cache cell, whose map
 * stays weak and whose fields have no native graph backrefs. Live mappings are checked against
 * native semantics and canonical artifact identities. Trees require an already materialized
 * artifact union. No whole-tree reclamation is claimed: analysis/actions may retain the original
 * closure.
 *
 * <p>Charges are declared structural bounds, not measured heap. Caller-owned encoded byte arrays,
 * returned native values and pre-existing native aliases are outside this component's retained byte
 * domain. Operations reserve bounded codec/reconstruction working space before allocating. There
 * are no internal threads, I/O, blocking permits, callback executions under the authority monitor,
 * or strong native-graph caches. The bounded page-owned cache cells contain only weak map refs.
 */
public final class NativeRunfilesIdentityAdapter implements AutoCloseable {
  /** Provenance domains are distinct: an action publication is not a graph node incarnation. */
  public sealed interface IdentityNamespace permits GraphIdentityNamespace, ActionNamespace {
    UUID ownerEpoch();

    UUID identity();
  }

  public record GraphIdentityNamespace(GraphNamespace graph) implements IdentityNamespace {
    public GraphIdentityNamespace {
      Objects.requireNonNull(graph);
    }

    @Override
    public UUID ownerEpoch() {
      return graph.ownerEpoch();
    }

    @Override
    public UUID identity() {
      return graph.graphDatabaseId();
    }
  }

  public record ActionNamespace(UUID ownerEpoch, UUID identity) implements IdentityNamespace {
    public ActionNamespace {
      Objects.requireNonNull(ownerEpoch);
      Objects.requireNonNull(identity);
    }
  }

  public sealed interface PublicationOwner permits GraphPublicationOwner, ActionPublicationOwner {
    UUID runtimeEpoch();
  }

  public record GraphPublicationOwner(GraphOwner graph) implements PublicationOwner {
    public GraphPublicationOwner {
      Objects.requireNonNull(graph);
    }

    @Override
    public UUID runtimeEpoch() {
      return graph.runtimeEpoch();
    }
  }

  /** An exact pager registration, bound to its native key; no graph generation is fabricated. */
  public record ActionPublicationOwner(UUID runtimeEpoch, long generation, Digest nativeKey)
      implements PublicationOwner {
    public ActionPublicationOwner {
      Objects.requireNonNull(runtimeEpoch);
      Objects.requireNonNull(nativeKey);
      if (generation <= 0) {
        throw new IllegalArgumentException("Invalid action publication generation");
      }
    }
  }

  private static final long ATTEMPT_BYTES = 256;
  private static final long CONTROL_BYTES = 4096;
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
    PROXY,
    CACHE_CELL
  }

  public record Partition(Kind kind, long id, String nativeClass, ImmutableList<Integer> children) {
    public Partition {
      Objects.requireNonNull(kind);
      Objects.requireNonNull(nativeClass);
      Objects.requireNonNull(children);
      if (id <= 0
          || nativeClass.length() > 256
          || children.size() > RunfilesAdmissionProfile.WIDE_CENSUS_V1.shape().edges()) {
        throw new IllegalArgumentException("Invalid runfiles identity partition");
      }
    }
  }

  public record Descriptor(
      IdentityNamespace namespace,
      PublicationOwner owner,
      long pageId,
      String codec,
      Digest candidate,
      Digest certificate,
      int encodedBytes,
      ImmutableList<Partition> partitions,
      RunfilesAdmissionProfile profile) {
    public Descriptor(
        IdentityNamespace namespace,
        PublicationOwner owner,
        long pageId,
        String codec,
        Digest candidate,
        Digest certificate,
        int encodedBytes,
        ImmutableList<Partition> partitions) {
      this(
          namespace,
          owner,
          pageId,
          codec,
          candidate,
          certificate,
          encodedBytes,
          partitions,
          RunfilesAdmissionProfile.TINY_V1);
    }

    public Descriptor {
      Objects.requireNonNull(namespace);
      Objects.requireNonNull(owner);
      Objects.requireNonNull(codec);
      Objects.requireNonNull(candidate);
      Objects.requireNonNull(certificate);
      Objects.requireNonNull(partitions);
      Objects.requireNonNull(profile);
      if (pageId <= 0
          || codec.length() > 256
          || encodedBytes < 1
          || partitions.size() > profile.shape().partitions()
          || partitions.stream().mapToLong(part -> part.children().size()).sum()
              > profile.shape().edges()) {
        throw new IllegalArgumentException("Invalid runfiles identity descriptor");
      }
    }
  }

  /** Caller-owned encoded bytes; the authority retains only the immutable descriptor. */
  public record Published(Descriptor descriptor, byte[] bytes) {}

  public record Snapshot(
      int pages, int livePartitions, int attempts, long budgetBytes, boolean closed) {}

  /** Existing bounded publication metadata only; this record cannot retain a native value. */
  public record PageCoverage(
      long pageId,
      PublicationOwner owner,
      Digest candidate,
      int encodedBytes,
      boolean firstRestored) {}

  /** Scalars only; inspection never retains the native graph or installs an identity. */
  public record TraversalStats(
      int nodes,
      int examinedEdges,
      int maximumDepth,
      int pathCharacters,
      int reconstructionPasses,
      int rebuildNodeVisits,
      int rebuildEdgeVisits) {}

  public record OperationMeasurement(
      int encodedBytes,
      NativeRunfilesValueCodec.Measurement serialization,
      TraversalStats traversal) {}

  public record RetainedMeasurement(
      int pages,
      int weakSlots,
      long pagePartitions,
      long pageEdges,
      long slotEdges,
      long pageChargeBytes,
      long slotChargeBytes) {}

  /**
   * One fixed scalar record per last successful operation; no history or native representatives.
   */
  public record Measurement(
      String profileId,
      String profileDigest,
      @Nullable OperationMeasurement lastSuccessfulPublication,
      @Nullable OperationMeasurement lastSuccessfulRestore,
      @Nullable OperationMeasurement successfulOperationComponentMaxima,
      long committedPublications,
      long committedRestores,
      long firstRestoredPages,
      RetainedMeasurement current,
      int peakPages,
      int peakWeakSlots,
      long peakPageEdges,
      long peakSlotEdges) {}

  static TraversalStats inspectGraphForTesting(ActionExecutionValue value) throws IOException {
    return inspectGraphForTesting(value, RunfilesAdmissionProfile.TINY_V1);
  }

  static TraversalStats inspectGraphForTesting(
      ActionExecutionValue value, RunfilesAdmissionProfile profile) throws IOException {
    return Graph.capture(value, new TraversalWork(profile)).work.snapshot();
  }

  /** Scalars only; the exact publication matcher never exposes its temporary native identities. */
  record PublicationMatchStats(
      int slotsExamined, int indexedIdentities, int nodeLookups, int matches) {}

  PublicationMatchStats inspectPublicationMatchesForTesting(ActionExecutionValue value)
      throws IOException {
    Graph graph = Graph.capture(value, new TraversalWork(profile));
    synchronized (this) {
      return matchPublicationPartitions(graph).stats();
    }
  }

  private record PublicationMatch(long[] ids, PublicationMatchStats stats) {}

  /** Operation-private structural work, covered by the existing fixed working-set admission. */
  private static final class TraversalWork {
    final RunfilesAdmissionProfile profile;

    TraversalWork(RunfilesAdmissionProfile profile) {
      this.profile = profile;
    }

    private int nodes;
    private int examinedEdges;
    private int maximumDepth;
    private int pathCharacters;
    private int reconstructionPasses;
    private int rebuildNodeVisits;
    private int rebuildEdgeVisits;

    void edge() throws IOException {
      require(
          examinedEdges < profile.shape().edges(), "Runfiles identity edge work limit exceeded");
      examinedEdges++;
    }

    void path(int characters) throws IOException {
      // This cumulative scalar work bound is independent of the per-path and per-node bounds.
      require(
          characters <= profile.shape().pathCharacterWork() - pathCharacters,
          "Runfiles identity path work limit exceeded");
      pathCharacters += characters;
    }

    void nextReconstructionPass() throws IOException {
      require(
          reconstructionPasses < profile.maximumReconstructionPasses(),
          "Runfiles identity restore exceeded finite race bound");
      reconstructionPasses++;
    }

    void rebuildNode() throws IOException {
      // Lower validation, lower reconstruction and full reconstruction, for each admitted pass.
      require(
          rebuildNodeVisits
              < profile.maximumReconstructionPasses() * 3 * profile.shape().partitions(),
          "Runfiles identity reconstruction node work limit exceeded");
      rebuildNodeVisits++;
    }

    void rebuildEdge() throws IOException {
      require(
          rebuildEdgeVisits < profile.maximumReconstructionPasses() * 3 * profile.shape().edges(),
          "Runfiles identity reconstruction edge work limit exceeded");
      rebuildEdgeVisits++;
    }

    TraversalStats snapshot() {
      return new TraversalStats(
          nodes,
          examinedEdges,
          maximumDepth,
          pathCharacters,
          reconstructionPasses,
          rebuildNodeVisits,
          rebuildEdgeVisits);
    }
  }

  private final NativeRunfilesValueCodec codec;
  private final RunfilesAdmissionProfile profile;
  private final UUID authority = UUID.randomUUID();
  private final IdentityNamespace namespace;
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
  @Nullable private OperationMeasurement lastSuccessfulPublication;
  @Nullable private OperationMeasurement lastSuccessfulRestore;
  @Nullable private OperationMeasurement successfulOperationComponentMaxima;
  private int peakPages;
  private int peakWeakSlots;
  private long peakPageEdges;
  private long peakSlotEdges;
  private long committedPublications;
  private long committedRestores;
  private long firstRestoredPages;
  private volatile boolean failPublicationMeasurementForTesting;
  private volatile boolean failRestoreSlotInstallationForTesting;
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

  private static final class Page {
    private final Descriptor descriptor;
    private final ByteBudget.Lease charge;
    // Guarded by the adapter. Clear these strong references before refunding their ownership.
    private ImmutableMap<Long, MappingCache> caches;
    private boolean restored;

    Page(Descriptor descriptor, ByteBudget.Lease charge, ImmutableMap<Long, MappingCache> caches) {
      this.descriptor = descriptor;
      this.charge = charge;
      this.caches = caches;
    }

    Descriptor descriptor() {
      return descriptor;
    }

    ByteBudget.Lease charge() {
      return charge;
    }

    ImmutableMap<Long, MappingCache> caches() {
      return caches;
    }

    void releaseCacheOwnership() {
      caches = ImmutableMap.of();
    }
  }

  public NativeRunfilesIdentityAdapter(
      NativeRunfilesValueCodec codec,
      GraphNamespace namespace,
      ByteBudget budget,
      int maximumPartitions,
      int maximumPages,
      int maximumRecordBytes)
      throws IOException {
    this(
        codec,
        new GraphIdentityNamespace(namespace),
        budget,
        maximumPartitions,
        maximumPages,
        maximumRecordBytes);
  }

  public NativeRunfilesIdentityAdapter(
      NativeRunfilesValueCodec codec,
      IdentityNamespace namespace,
      ByteBudget budget,
      int maximumPartitions,
      int maximumPages,
      int maximumRecordBytes)
      throws IOException {
    this(
        codec,
        namespace,
        budget,
        maximumPartitions,
        maximumPages,
        maximumRecordBytes,
        RunfilesAdmissionProfile.TINY_V1);
  }

  public NativeRunfilesIdentityAdapter(
      NativeRunfilesValueCodec codec,
      GraphNamespace namespace,
      ByteBudget budget,
      int maximumPartitions,
      int maximumPages,
      int maximumRecordBytes,
      RunfilesAdmissionProfile profile)
      throws IOException {
    this(
        codec,
        new GraphIdentityNamespace(namespace),
        budget,
        maximumPartitions,
        maximumPages,
        maximumRecordBytes,
        profile);
  }

  public NativeRunfilesIdentityAdapter(
      NativeRunfilesValueCodec codec,
      IdentityNamespace namespace,
      ByteBudget budget,
      int maximumPartitions,
      int maximumPages,
      int maximumRecordBytes,
      RunfilesAdmissionProfile profile)
      throws IOException {
    this.profile = Objects.requireNonNull(profile);
    this.codec = Objects.requireNonNull(codec);
    this.namespace = Objects.requireNonNull(namespace);
    this.budget = Objects.requireNonNull(budget);
    if (maximumPartitions < 1
        || maximumPartitions > profile.maximumLivePartitions()
        || maximumPages < 1
        || maximumPages > profile.maximumPages()
        || maximumRecordBytes < 256
        || maximumRecordBytes > profile.maximumRecordBytes()
        || codec.declaredAllocationBytes() > profile.codecWorkBytes()
        || codec.profile() != profile) {
      throw new IllegalArgumentException("Invalid finite runfiles identity limits");
    }
    this.maximumPartitions = maximumPartitions;
    this.maximumPages = maximumPages;
    this.maximumRecordBytes = maximumRecordBytes;
    control = reserve(CONTROL_BYTES);
  }

  private ByteBudget.Lease reserve(long bytes) throws IOException {
    return reserve(budget, bytes);
  }

  private static ByteBudget.Lease reserve(ByteBudget admission, long bytes) throws IOException {
    ByteBudget.Lease result;
    try {
      result = admission.tryAcquire(bytes);
    } catch (IllegalArgumentException insufficientDomain) {
      throw new IOException("Runfiles identity reservation exceeds budget", insufficientDomain);
    }
    if (result == null) {
      throw new IOException("Runfiles identity capacity exhausted");
    }
    return result;
  }

  long operationBytes() {
    // One decoded codec closure plus one reconstruction workspace. Unpublished temporaries from
    // a losing iteration are reclaimable before its retry; admitted canonical lower partitions
    // have separate slot charges, and native callers own any map aliases they acquire.
    // Reconstructed nested sets are not interned; cache cells hold maps only weakly. The finite
    // workspace includes independent semantic-map validation. Separately admitted lower identity
    // slots keep their own charge if a native map exposes them before final result commit.
    return profile.operationBytes(maximumRecordBytes);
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
    return publish(new GraphPublicationOwner(owner), key, original, budget);
  }

  public Published publish(
      PublicationOwner owner, ActionLookupData key, ActionExecutionValue original)
      throws IOException {
    return publish(owner, key, original, budget);
  }

  /** Workspace must borrow an already admitted root lease shared with the retained budget. */
  Published publish(
      PublicationOwner owner,
      ActionLookupData key,
      ActionExecutionValue original,
      ByteBudget workspace)
      throws IOException {
    Objects.requireNonNull(owner);
    require(
        owner.runtimeEpoch().equals(namespace.ownerEpoch())
            && (owner instanceof GraphPublicationOwner)
                == (namespace instanceof GraphIdentityNamespace)
            && (!(owner instanceof GraphPublicationOwner graph)
                || graph.graph().valueGeneration() > 0),
        "Wrong runfiles identity owner namespace/generation");
    require(budget.sharesRoot(workspace), "Runfiles workspace is outside the accounted root");
    var attempt = newAttempt();
    begin(attempt);
    try (var work = reserve(workspace, operationBytes())) {
      collect();
      var output = new BoundedOutput();
      NativeRunfilesValueCodec.Measurement serialization;
      try {
        serialization = codec.writeMeasured(key, original, output);
      } catch (SerializationException invalid) {
        throw new IOException("Runfiles identity payload is outside the strict codec", invalid);
      }
      byte[] bytes = output.toByteArray();
      require(bytes.length <= maximumRecordBytes, "Runfiles identity record exceeds limit");
      Graph graph = Graph.capture(original, attempt.work);
      // The wire omits the computed proxy. Validate it once against a fresh native computation
      // after finite shape admission, before authenticating any weak identities. This temporary
      // mapping/digest work uses the same reserved profile reconstruction workspace as restoration.
      graph.checkOriginalProxy();
      beforePublishCommit.run();
      // Allocate every pending-owner cell before acquiring a lease; later adds cannot grow it.
      var refunds = new ArrayList<ByteBudget.Lease>(profile.shape().partitions() + 1);
      try {
        synchronized (this) {
          require(!closed && !attempt.cancelled, "Runfiles identity authority is closed");
          require(pages.size() < maximumPages, "Runfiles identity page capacity exhausted");
          for (Page page : pages.values()) {
            require(
                !page.descriptor().owner().equals(owner),
                "Runfiles identity owner already published");
          }
          // The helper releases its index before admission/reservations and their failure cleanup.
          // Only primitive IDs cross this frame; unrelated weak aliases are never retained by it.
          long[] ids = matchPublicationPartitions(graph).ids();
          int missing = 0;
          for (int i = 0; i < ids.length; i++) {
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
                  partitions,
                  profile);
          var cacheOwners = ImmutableMap.<Long, MappingCache>builder();
          int cacheCount = 0;
          for (int i = 0; i < ids.length; i++) {
            if (graph.nodes.get(i).kind == Kind.CACHE_CELL) {
              cacheOwners.put(ids[i], (MappingCache) graph.nodes.get(i).value);
              cacheCount++;
            }
          }
          var staged = new ArrayList<Slot>(missing);
          ByteBudget.Lease pageCharge =
              reserve(profile.pageCharge(partitions.size(), graph.edges, cacheCount));
          refunds.add(pageCharge);
          for (int i = 0; i < ids.length; i++) {
            if (!slots.containsKey(ids[i])) {
              ByteBudget.Lease charge =
                  reserve(profile.slotCharge(partitions.get(i).children().size()));
              refunds.add(charge);
              staged.add(new Slot(graph.nodes.get(i).value, collected, partitions.get(i), charge));
            }
          }
          for (int i = 0; i < staged.size(); i++) {
            Slot slot = staged.get(i);
            try {
              slots.put(slot.partition.id(), slot);
            } finally {
              // HashMap may install before a failing resize; inspect actual owner identity.
              if (slots.get(slot.partition.id()) == slot) {
                refunds.set(i + 1, null);
              }
            }
          }
          var page = new Page(descriptor, pageCharge, cacheOwners.buildOrThrow());
          try {
            pages.put(pageId, page);
          } finally {
            if (pages.get(pageId) == page) {
              refunds.set(0, null);
            }
          }
          committedPublications = Math.incrementExact(committedPublications);
          updateRetainedPeaks();
          if (failPublicationMeasurementForTesting) {
            throw new OutOfMemoryError("Injected post-publication diagnostic allocation failure");
          }
          lastSuccessfulPublication =
              new OperationMeasurement(bytes.length, serialization, attempt.work.snapshot());
          updateOperationMaxima(lastSuccessfulPublication);
          return new Published(descriptor, bytes);
        }
      } finally {
        for (ByteBudget.Lease refund : refunds) {
          if (refund != null) {
            refund.close();
          }
        }
      }
    } finally {
      finish(attempt);
    }
  }

  /** Caller holds the authority monitor; neither IDs nor registry ownership change here. */
  private PublicationMatch matchPublicationPartitions(Graph graph) throws IOException {
    var index = new IdentityHashMap<Object, Slot>(maximumPartitions);
    try {
      int examined = 0;
      for (Slot slot : slots.values()) {
        examined++;
        Object live = slot.get();
        if (live != null) {
          // Preserve the old scan's first representative, including its subsequent kind check.
          index.putIfAbsent(live, slot);
        }
      }
      var ids = new long[graph.nodes.size()];
      int matches = 0;
      for (int i = 0; i < ids.length; i++) {
        Node node = graph.nodes.get(i);
        Slot slot = index.get(node.value);
        if (slot != null) {
          require(
              slot.partition.kind() == node.kind
                  && slot.partition.nativeClass().equals(node.value.getClass().getName()),
              "Native identity changed partition kind");
          ids[i] = slot.partition.id();
          matches++;
        }
      }
      return new PublicationMatch(
          ids, new PublicationMatchStats(examined, index.size(), ids.length, matches));
    } finally {
      // Even exceptional matching cannot keep unrelated aliases alive through outer cleanup,
      // whose budget notifications may execute callbacks. There is no persistent strong index.
      index.clear();
    }
  }

  public final class RestoreAttempt implements AutoCloseable {
    private final ByteBudget.Lease charge;
    // Only bounded counters; no native value survives through an escaped completed attempt.
    private final TraversalWork work = new TraversalWork(profile);
    private boolean running;
    private boolean finished;
    private boolean cancelled;

    private RestoreAttempt(ByteBudget.Lease charge) {
      this.charge = charge;
    }

    /** Call only after the operation settles; these counters are not concurrent telemetry. */
    TraversalStats traversalForTesting() {
      return work.snapshot();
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
        !closed && attempts.size() < profile.maximumAttempts(),
        "Runfiles restore attempt capacity unavailable");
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
    return restore(new GraphPublicationOwner(expectedOwner), key, descriptor, encoded);
  }

  public ActionExecutionValue restore(
      PublicationOwner expectedOwner, ActionLookupData key, Descriptor descriptor, byte[] encoded)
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
    return restore(
        new GraphPublicationOwner(expectedOwner), key, descriptor, encoded, attempt, budget);
  }

  public ActionExecutionValue restore(
      PublicationOwner expectedOwner,
      ActionLookupData key,
      Descriptor descriptor,
      byte[] encoded,
      RestoreAttempt attempt)
      throws IOException {
    return restore(expectedOwner, key, descriptor, encoded, attempt, budget);
  }

  ActionExecutionValue restore(
      PublicationOwner expectedOwner,
      ActionLookupData key,
      Descriptor descriptor,
      byte[] encoded,
      RestoreAttempt attempt,
      ByteBudget workspace)
      throws IOException {
    require(budget.sharesRoot(workspace), "Runfiles workspace is outside the accounted root");
    begin(attempt);
    try (var work = reserve(workspace, operationBytes())) {
      synchronized (this) {
        checkRestore(expectedOwner, descriptor, attempt);
      }
      require(
          encoded.length == descriptor.encodedBytes() && encoded.length <= maximumRecordBytes,
          "Runfiles identity payload length mismatch");
      byte[] bytes = encoded.clone();
      require(digest(bytes).equals(descriptor.candidate()), "Runfiles identity candidate mismatch");
      Graph decoded;
      NativeRunfilesValueCodec.Measurement serialization;
      try {
        var value = codec.readMeasured(key, bytes);
        serialization = value.measurement();
        decoded = Graph.capture(value.value(), attempt.work);
      } catch (SerializationException invalid) {
        throw new IOException("Runfiles identity payload failed strict decoding", invalid);
      }
      decoded.checkShape(descriptor.partitions());
      boolean hookVisited = false;
      for (int retry = 0; retry < profile.maximumReconstructionPasses(); retry++) {
        decoded.work.nextReconstructionPass();
        collect();
        Object[] observed = new Object[decoded.nodes.size()];
        synchronized (this) {
          Page page = checkRestore(expectedOwner, descriptor, attempt);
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
            if (descriptor.partitions().get(i).kind() == Kind.CACHE_CELL) {
              MappingCache owned = page.caches().get(descriptor.partitions().get(i).id());
              require(
                  owned != null && observed[i] == owned,
                  "Runfiles identity mapping cache lacks authenticated page ownership");
            }
          }
        }
        // Native reconstruction and the test pause occur outside the authority monitor.
        decoded.checkMutableFields(observed);
        if (decoded.hasMappingCache()) {
          Object[] lower = decoded.rebuildLower(observed);
          try {
            decoded.checkLowerMappingCaches(lower);
          } catch (IOException invalidMap) {
            synchronized (this) {
              checkRestore(expectedOwner, descriptor, attempt);
              // A concurrent lower-identity winner may have just populated the shared cell.
              // Retry with that authenticated winner; do not relax a stable map mismatch.
              if (hasWinner(descriptor, observed)) {
                continue;
              }
            }
            throw invalidMap;
          }
          // The native rich constructor can publish through the original cell before final
          // result commit. Admit its artifact identities first, so cancellation cannot strand an
          // escaped map whose artifacts were never registered. These weak slots remain charged
          // while any escaped alias survives, even if this attempt subsequently fails.
          if (!admitCanonical(expectedOwner, descriptor, attempt, observed, lower, true)) {
            continue;
          }
        }
        Object[] canonical = decoded.rebuild(observed);
        ActionExecutionValue result = decoded.envelope(canonical);
        if (!hookVisited) {
          hookVisited = true;
          beforeRestoreCommit.run();
        }
        decoded.checkMutableFields(observed);
        decoded.checkMappingCaches(canonical);
        if (admitCanonical(expectedOwner, descriptor, attempt, observed, canonical, false)) {
          synchronized (this) {
            lastSuccessfulRestore =
                new OperationMeasurement(bytes.length, serialization, attempt.work.snapshot());
            updateOperationMaxima(lastSuccessfulRestore);
          }
          return result;
        }
      }
      throw new IOException("Runfiles identity restore exceeded finite race bound");
    } finally {
      finish(attempt);
    }
  }

  /** Called under the authority monitor; an observed representative is pinned by its caller. */
  private boolean hasWinner(Descriptor descriptor, Object[] observed) {
    for (int i = 0; i < observed.length; i++) {
      Slot slot = slots.get(descriptor.partitions().get(i).id());
      Object current = slot == null ? null : slot.get();
      if (current != null && current != observed[i]) {
        return true;
      }
    }
    return false;
  }

  private boolean admitCanonical(
      PublicationOwner owner,
      Descriptor descriptor,
      RestoreAttempt attempt,
      Object[] observed,
      Object[] canonical,
      boolean lowerOnly)
      throws IOException {
    // One new lease and at most one replaced lease per finite decoded partition.
    var refunds = new ArrayList<ByteBudget.Lease>(2 * descriptor.partitions().size());
    try {
      synchronized (this) {
        Page page = checkRestore(owner, descriptor, attempt);
        if (hasWinner(descriptor, observed)) {
          return false;
        }
        int missing = 0;
        for (Partition part : descriptor.partitions()) {
          if ((!lowerOnly || isLower(part.kind())) && !slots.containsKey(part.id())) {
            missing++;
          }
        }
        require(
            missing <= maximumPartitions - slots.size(),
            "Runfiles identity restore capacity exhausted");
        var staged = new ArrayList<Slot>(canonical.length);
        for (int i = 0; i < canonical.length; i++) {
          Partition part = descriptor.partitions().get(i);
          if (lowerOnly && !isLower(part.kind())) {
            continue;
          }
          require(canonical[i] != null, "Missing canonical runfiles partition");
          Slot current = slots.get(part.id());
          if (current == null || current.get() == null) {
            ByteBudget.Lease charge = reserve(profile.slotCharge(part.children().size()));
            refunds.add(charge);
            staged.add(new Slot(canonical[i], collected, part, charge));
          }
        }
        for (int i = 0; i < staged.size(); i++) {
          Slot slot = staged.get(i);
          Slot replaced = slots.get(slot.partition.id());
          try {
            slots.put(slot.partition.id(), slot);
            if (failRestoreSlotInstallationForTesting) {
              throw new OutOfMemoryError("Injected post-restore-slot installation failure");
            }
          } finally {
            // A failing HashMap resize can still install the new slot. Transfer its lease and
            // retire the displaced owner only if this exact slot actually became authoritative.
            // The list was pre-sized for both leases, so this cleanup performs no allocation.
            if (slots.get(slot.partition.id()) == slot) {
              refunds.set(i, null);
              if (replaced != null) {
                refunds.add(replaced.charge);
              }
            }
          }
        }
        if (lowerOnly) {
          for (int i = 0; i < canonical.length; i++) {
            if (isLower(descriptor.partitions().get(i).kind())) {
              observed[i] = canonical[i];
            }
          }
        } else {
          committedRestores = Math.incrementExact(committedRestores);
          if (!page.restored) {
            firstRestoredPages = Math.incrementExact(firstRestoredPages);
            page.restored = true;
          }
        }
        updateRetainedPeaks();
        return true;
      }
    } finally {
      for (ByteBudget.Lease refund : refunds) {
        if (refund != null) {
          refund.close();
        }
      }
    }
  }

  private static boolean isLower(Kind kind) {
    return kind != Kind.TREE && kind != Kind.RICH;
  }

  private Page checkRestore(
      PublicationOwner expectedOwner, Descriptor descriptor, RestoreAttempt attempt)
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
            && codec.formatId().equals(descriptor.codec())
            && descriptor.profile() == profile,
        "Runfiles identity descriptor binding mismatch or retired page");
    return page;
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
      removed.releaseCacheOwnership();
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

  /**
   * One observation per admitted page (at most the profile's fixed page cap). Does not inspect or
   * hydrate native values, collect weak representatives, enumerate the action graph, or perform
   * I/O. Owner generation and candidate digest identify the exact retained payload for a later
   * probe.
   */
  public synchronized List<PageCoverage> pageCoverage() {
    var result = new ArrayList<PageCoverage>(pages.size());
    for (var page : pages.values()) {
      var descriptor = page.descriptor();
      result.add(
          new PageCoverage(
              descriptor.pageId(),
              descriptor.owner(),
              descriptor.candidate(),
              descriptor.encodedBytes(),
              page.restored));
    }
    result.sort(Comparator.comparingLong(PageCoverage::pageId));
    return List.copyOf(result);
  }

  /** Scalar diagnostic only; the original Snapshot protocol is unchanged. */
  public Measurement measurement() {
    collect();
    synchronized (this) {
      return new Measurement(
          profile.id(),
          profile.digest(),
          lastSuccessfulPublication,
          lastSuccessfulRestore,
          successfulOperationComponentMaxima,
          committedPublications,
          committedRestores,
          firstRestoredPages,
          retainedMeasurement(),
          peakPages,
          peakWeakSlots,
          peakPageEdges,
          peakSlotEdges);
    }
  }

  /** Component maxima can come from different successful operations; no single-operation claim. */
  private void updateOperationMaxima(OperationMeasurement current) {
    var prior = successfulOperationComponentMaxima;
    if (prior == null) {
      successfulOperationComponentMaxima = current;
      return;
    }
    var a = prior.serialization();
    var b = current.serialization();
    var x = prior.traversal();
    var y = current.traversal();
    successfulOperationComponentMaxima =
        new OperationMeasurement(
            Math.max(prior.encodedBytes(), current.encodedBytes()),
            new NativeRunfilesValueCodec.Measurement(
                Math.max(a.objects(), b.objects()),
                Math.max(a.memoReservations(), b.memoReservations()),
                Math.max(a.collectionEntries(), b.collectionEntries()),
                Math.max(a.allocationBytes(), b.allocationBytes()),
                Math.max(a.peakDepth(), b.peakDepth()),
                Math.max(a.dagArrays(), b.dagArrays()),
                Math.max(a.dagEdges(), b.dagEdges()),
                Math.max(a.dagTypedChecks(), b.dagTypedChecks())),
            new TraversalStats(
                Math.max(x.nodes(), y.nodes()),
                Math.max(x.examinedEdges(), y.examinedEdges()),
                Math.max(x.maximumDepth(), y.maximumDepth()),
                Math.max(x.pathCharacters(), y.pathCharacters()),
                Math.max(x.reconstructionPasses(), y.reconstructionPasses()),
                Math.max(x.rebuildNodeVisits(), y.rebuildNodeVisits()),
                Math.max(x.rebuildEdgeVisits(), y.rebuildEdgeVisits())));
  }

  private RetainedMeasurement retainedMeasurement() {
    long pagePartitions = 0;
    long pageEdges = 0;
    long slotEdges = 0;
    long pageBytes = 0;
    long slotBytes = 0;
    for (Page page : pages.values()) {
      pagePartitions += page.descriptor().partitions().size();
      for (Partition part : page.descriptor().partitions()) {
        pageEdges += part.children().size();
      }
      pageBytes += page.charge().bytes();
    }
    for (Slot slot : slots.values()) {
      slotEdges += slot.partition.children().size();
      slotBytes += slot.charge.bytes();
    }
    return new RetainedMeasurement(
        pages.size(), slots.size(), pagePartitions, pageEdges, slotEdges, pageBytes, slotBytes);
  }

  /** Caller owns the monitor. Include lower slots exposed before final native map publication. */
  private void updateRetainedPeaks() {
    var current = retainedMeasurement();
    peakPages = Math.max(peakPages, current.pages());
    peakWeakSlots = Math.max(peakWeakSlots, current.weakSlots());
    peakPageEdges = Math.max(peakPageEdges, current.pageEdges());
    peakSlotEdges = Math.max(peakSlotEdges, current.slotEdges());
  }

  void setBeforeRestoreCommitForTesting(Runnable hook) {
    beforeRestoreCommit = Objects.requireNonNull(hook);
  }

  void setBeforePublishCommitForTesting(Runnable hook) {
    beforePublishCommit = Objects.requireNonNull(hook);
  }

  void setFailPublicationMeasurementForTesting(boolean fail) {
    failPublicationMeasurementForTesting = fail;
  }

  void setFailRestoreSlotInstallationForTesting(boolean fail) {
    failRestoreSlotInstallationForTesting = fail;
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
        page.releaseCacheOwnership();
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
      PublicationOwner owner,
      long pageId,
      Digest candidate,
      int bytes,
      ImmutableList<Partition> partitions)
      throws IOException {
    var buffer = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(buffer)) {
      out.writeUTF("runfiles-identity-publication-v5");
      out.writeUTF(profile.digest());
      out.writeUTF(authority.toString());
      out.writeUTF(namespace.ownerEpoch().toString());
      out.writeUTF(namespace.identity().toString());
      out.writeUTF(owner.runtimeEpoch().toString());
      switch (owner) {
        case GraphPublicationOwner graph -> {
          out.writeByte(0);
          out.writeLong(graph.graph().nodeIncarnation());
          out.writeLong(graph.graph().valueGeneration());
        }
        case ActionPublicationOwner action -> {
          out.writeByte(1);
          out.writeLong(action.generation());
          out.writeUTF(action.nativeKey().hex());
        }
      }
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
    int height;

    Node(Kind kind, Object value) {
      this.kind = kind;
      this.value = value;
    }
  }

  /** Operation-private bounded native graph; no instance is retained by the adapter. */
  private static final class Graph {
    final List<Node> nodes = new ArrayList<>();
    final IdentityHashMap<Object, Integer> indices = new IdentityHashMap<>();
    final List<Integer> postorder = new ArrayList<>();
    final TraversalWork work;
    final RunfilesAdmissionProfile profile;
    int edges;
    int output;
    int rich;

    private Graph(TraversalWork work) {
      this.work = work;
      this.profile = work.profile;
    }

    static Graph capture(ActionExecutionValue value, TraversalWork work) throws IOException {
      var graph = new Graph(work);
      graph.output = graph.visit(value.getAllFileValues().keySet().iterator().next());
      graph.rich = graph.visit(value.getRichArtifactData());
      return graph;
    }

    /** A frame retains only the already bounded immediate child snapshot. */
    private static final class Frame {
      final int index;
      final int depth;
      final List<Object> childValues;
      final ImmutableList.Builder<Integer> children;
      int nextChild;
      int height;

      Frame(int index, int depth, List<Object> childValues) {
        this.index = index;
        this.depth = depth;
        this.childValues = childValues;
        children = ImmutableList.builderWithExpectedSize(childValues.size());
      }
    }

    int visit(@Nullable Object value) throws IOException {
      var stack = new ArrayDeque<Frame>();
      int root = enter(value, 0, stack);
      while (!stack.isEmpty()) {
        Frame frame = stack.peek();
        if (frame.nextChild == frame.childValues.size()) {
          checkDepth(frame.depth + frame.height);
          Node node = nodes.get(frame.index);
          node.children = frame.children.build();
          node.height = frame.height;
          postorder.add(frame.index);
          stack.pop();
          if (!stack.isEmpty()) {
            stack.peek().height = Math.max(stack.peek().height, frame.height + 1);
          }
          continue;
        }
        work.edge();
        Object child = frame.childValues.get(frame.nextChild++);
        int childIndex = enter(child, frame.depth + 1, stack);
        frame.children.add(childIndex);
        if (childIndex >= 0 && nodes.get(childIndex).children != null) {
          // A black node may have first been visited through a shorter path. Its complete
          // subtree height still contributes at this alias, without revisiting its edges.
          frame.height = Math.max(frame.height, nodes.get(childIndex).height + 1);
          checkDepth(frame.depth + frame.height);
        }
      }
      return root;
    }

    private int enter(@Nullable Object value, int depth, ArrayDeque<Frame> stack)
        throws IOException {
      if (value == null || value instanceof NestedSet<?> set && set.isEmpty()) {
        return -1;
      }
      checkDepth(depth);
      Integer prior = indices.get(value);
      if (prior != null) {
        require(nodes.get(prior).children != null, "Cyclic runfiles identity graph");
        return prior;
      }
      require(
          nodes.size() < profile.shape().partitions(),
          "Runfiles identity graph has too many partitions");
      Kind kind = kind(value);
      int index = nodes.size();
      var node = new Node(kind, value);
      indices.put(value, index);
      nodes.add(node);
      work.nodes++;
      var childValues = new ArrayList<Object>();
      switch (kind) {
        case ARTIFACT -> checkPath(((Artifact) value).getExecPath().getPathString());
        case METADATA, PROXY, CACHE_CELL -> {}
        case SYMLINK -> {
          var link = (SymlinkEntry) value;
          checkPath(link.getPath().getPathString());
          childValues.add(link.getArtifact());
        }
        case ARRAY -> {
          Object[] array = (Object[]) value;
          require(
              array.length <= profile.shape().arrayWidth(), "Runfiles identity array is too wide");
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
              data.cachedAllArtifacts() != null
                  && data.prefix().length() <= profile.shape().prefixCharacters(),
              "Runfiles identity requires a pre-existing artifact union and bounded prefix");
          childValues.add(data.artifacts());
          childValues.add(data.symlinks());
          childValues.add(data.rootSymlinks());
          childValues.add(data.cachedAllArtifacts());
        }
        case TREE -> {
          var data = ((RunfilesTreeImpl) value).serializationData();
          MappingCache cache = ((RunfilesTreeImpl) value).mappingCacheForSerialization();
          require(data.cacheMapping() == (cache != null), "Runfiles mapping cache policy mismatch");
          checkPath(data.execPath().getPathString());
          if (data.originatingTargetRoot() != null) {
            checkPath(data.originatingTargetRoot().getExecPath().getPathString());
          }
          childValues.add(data.runfiles());
          childValues.add(data.repoMappingManifest());
          childValues.add(cache);
        }
        case RICH -> {
          var data = ((RunfilesArtifactValue) value).serializationData();
          require(
              data.files().size() <= profile.shape().files()
                  && data.trees().isEmpty()
                  && data.filesets().isEmpty(),
              "Runfiles identity file/tree/fileset shape exceeds finite subset");
          childValues.add(data.runfilesTree());
          childValues.addAll(data.files());
          childValues.addAll(data.fileValues());
          childValues.add(((RunfilesArtifactValue) value).getMetadata());
        }
      }
      require(
          childValues.size() <= profile.shape().edges() - edges,
          "Runfiles identity edge limit exceeded");
      edges += childValues.size();
      stack.push(new Frame(index, depth, childValues));
      return index;
    }

    private static Kind kind(Object value) throws IOException {
      if (value instanceof Artifact) {
        return Kind.ARTIFACT;
      }
      if (value.getClass() == PROXY_CLASS) {
        return Kind.PROXY;
      }
      if (value.getClass() == MappingCache.class) {
        return Kind.CACHE_CELL;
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

    private void checkPath(String path) throws IOException {
      require(
          path.length() <= profile.shape().pathCharacters(),
          "Runfiles identity path exceeds finite bound");
      work.path(path.length());
      int segments = 1;
      for (int i = 0; i < path.length(); i++) {
        if (path.charAt(i) == '/') {
          segments++;
        }
      }
      require(
          segments <= profile.shape().pathSegments(),
          "Runfiles identity path has too many segments");
    }

    private void checkDepth(int depth) throws IOException {
      require(depth <= profile.shape().depth(), "Runfiles identity graph is too deep");
      work.maximumDepth = Math.max(work.maximumDepth, depth);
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
      var tree = (RunfilesTreeImpl) original.getRunfilesTree();
      var data = tree.serializationData();
      var semanticTree =
          RunfilesTreeImpl.fromSerializationData(
              treeData(data, data.runfiles(), data.repoMappingManifest(), false));
      // Never authenticate cached layout merely because a newly computed proxy agrees with it.
      // The serialized semantic fields, with caching disabled, are the independent authority.
      checkMappingCache(tree.mappingCacheForSerialization(), semanticTree);
      var expected = original.withOverriddenRunfilesTree(semanticTree).getMetadata();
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

    boolean hasMappingCache() {
      for (Node node : nodes) {
        if (node.kind == Kind.CACHE_CELL) {
          return true;
        }
      }
      return false;
    }

    Object[] rebuildLower(Object[] observed) throws IOException {
      Object[] lower = observed.clone();
      for (int i = 0; i < nodes.size(); i++) {
        work.rebuildNode();
        if (isLower(nodes.get(i).kind)) {
          // The strict typed closure has no tree/rich dependency below these partitions.
          for (int child : nodes.get(i).children) {
            work.rebuildEdge();
            require(
                child < 0 || isLower(nodes.get(child).kind),
                "Runfiles lower identity contains a higher dependency");
          }
        }
      }
      // Validate the complete lower graph before reconstructing any descendant.
      for (int i : postorder) {
        if (isLower(nodes.get(i).kind)) {
          rebuild(i, lower);
        }
      }
      return lower;
    }

    void checkLowerMappingCaches(Object[] lower) throws IOException {
      for (Node node : nodes) {
        if (node.kind != Kind.TREE) {
          continue;
        }
        int cacheIndex = node.children.get(2);
        if (cacheIndex < 0) {
          continue;
        }
        var data = ((RunfilesTreeImpl) node.value).serializationData();
        int manifestIndex = node.children.get(1);
        var semantic =
            RunfilesTreeImpl.fromSerializationData(
                treeData(
                    data,
                    (Runfiles) lower[node.children.get(0)],
                    manifestIndex < 0 ? null : (Artifact) lower[manifestIndex],
                    false));
        checkMappingCache((MappingCache) lower[cacheIndex], semantic);
      }
    }

    Object[] rebuild(Object[] observed) throws IOException {
      Object[] result = observed.clone();
      for (int i : postorder) {
        rebuild(i, result);
      }
      return result;
    }

    @SuppressWarnings("unchecked")
    private void rebuild(int index, Object[] result) throws IOException {
      work.rebuildNode();
      Node node = nodes.get(index);
      if (result[index] != null && node.kind != Kind.TREE) {
        // Postorder always validates TREE before a retained RICH can take this shortcut.
        return;
      }
      Object[] children = new Object[node.children.size()];
      for (int i = 0; i < children.length; i++) {
        work.rebuildEdge();
        int child = node.children.get(i);
        children[i] = child < 0 ? null : result[child];
        require(child < 0 || children[i] != null, "Runfiles postorder child is not reconstructed");
      }
      result[index] =
          switch (node.kind) {
            case ARTIFACT, METADATA, PROXY, CACHE_CELL -> node.value;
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
              var tree = rebuildTree(node, children, (RunfilesTreeImpl) result[index]);
              yield tree;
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
    }

    private static RunfilesTreeImpl.SerializationData treeData(
        RunfilesTreeImpl.SerializationData data,
        Runfiles runfiles,
        @Nullable Artifact manifest,
        boolean cache) {
      return new RunfilesTreeImpl.SerializationData(
          data.execPath(),
          runfiles,
          manifest,
          data.originatingTargetRoot(),
          data.buildRunfileLinks(),
          cache,
          data.runfileSymlinksMode());
    }

    private RunfilesTreeImpl rebuildTree(
        Node node, Object[] children, @Nullable RunfilesTreeImpl existing) throws IOException {
      var data = ((RunfilesTreeImpl) node.value).serializationData();
      var cache = (MappingCache) children[2];
      require(data.cacheMapping() == (cache != null), "Runfiles mapping cache policy changed");
      if (existing != null) {
        require(
            existing.mappingCacheForSerialization() == cache,
            "Runfiles tree changed authenticated mapping cache identity");
      }
      if (cache != null) {
        var semanticTree =
            RunfilesTreeImpl.fromSerializationData(
                treeData(data, (Runfiles) children[0], (Artifact) children[1], false));
        checkMappingCache(cache, semanticTree);
      }
      if (existing != null) {
        return existing;
      }
      var canonicalData =
          treeData(data, (Runfiles) children[0], (Artifact) children[1], cache != null);
      return cache == null
          ? RunfilesTreeImpl.fromSerializationData(canonicalData)
          : RunfilesTreeImpl.fromSerializationData(canonicalData, cache);
    }

    void checkMappingCaches(Object[] canonical) throws IOException {
      for (int i = 0; i < nodes.size(); i++) {
        Node node = nodes.get(i);
        if (node.kind != Kind.TREE) {
          continue;
        }
        Object[] children = new Object[node.children.size()];
        for (int j = 0; j < children.length; j++) {
          int child = node.children.get(j);
          children[j] = child < 0 ? null : canonical[child];
        }
        rebuildTree(node, children, (RunfilesTreeImpl) canonical[i]);
      }
    }

    private void checkMappingCache(@Nullable MappingCache cache, RunfilesTreeImpl semanticTree)
        throws IOException {
      if (cache == null) {
        return;
      }
      SortedMap<PathFragment, Artifact> live = cache.peek();
      if (live == null) {
        return;
      } // Native recomputation is permitted only without a live map.
      require(
          live.getClass() == TreeMap.class
              && live.comparator() == null
              && live.size() <= profile.shape().mappingEntries(),
          "Runfiles live mapping exceeds its native finite shape");
      // Check the live map's bound and every key before native mapping work or key comparisons.
      // PathFragment is sealed; no caller-defined key implementation can run here.
      for (Map.Entry<?, ?> entry : live.entrySet()) {
        require(
            entry.getKey() instanceof PathFragment path
                && path.getPathString().length() <= profile.shape().mappingPathCharacters()
                && path.segmentCount() <= profile.shape().mappingPathSegments(),
            "Runfiles live mapping path exceeds its finite bound");
      }
      var expected = semanticTree.getMapping();
      require(
          expected.size() <= profile.shape().mappingEntries() && live.size() == expected.size(),
          "Runfiles live mapping differs from authenticated semantic contents");
      // Native Runfiles.getRunfilesInputs returns a natural TreeMap. Its ordered entries and the
      // already validated live TreeMap can be compared once each, including native null values.
      var expectedEntries = expected.entrySet().iterator();
      for (Map.Entry<?, ?> entry : live.entrySet()) {
        var path = (PathFragment) entry.getKey();
        var expectedEntry = expectedEntries.next();
        require(
            expectedEntry.getKey().compareTo(path) == 0
                && expectedEntry.getValue() == entry.getValue(),
            "Runfiles live mapping differs from canonical artifact identities");
      }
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
