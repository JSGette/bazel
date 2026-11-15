// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl.MappingCache;
import com.google.devtools.build.lib.analysis.SymlinkEntry;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * Independent v3 survey of resident runfiles structure. Survey quotas never change paging
 * admission.
 *
 * <p>Only the declared typed object graph is counted, uniquely within each completion observation.
 * The exact native resolved-wrapper delegate edge is included; other native metadata interiors,
 * owners, roots, path objects and arbitrary provider closure are not traversed. Existing mapping
 * cells may be read, never populated. No payload/native alias survives an observation, and the
 * shared reservation is released only after traversal frames are cleared. The reservation is a
 * declared workspace allowance, not a measured Java heap bound. Native semantic fields and existing
 * mappings must be quiescent during observation; detected iterator races produce truncation, not an
 * atomic snapshot or concurrent-mutation proof.
 */
final class SkyWalkerRunfilesShapeSurvey implements AutoCloseable {
  static final String PREFIX = "SkyWalker runfiles-shape survey v3 ";
  static final int MAX_RECORDS = 64;
  static final int MAX_CONCURRENT = 4;
  static final SurveyLimits LIMITS =
      new SurveyLimits(16384, 131072, 256, 8192, 2 << 20, 64, 16384, 8L << 20);
  static final long RESERVED_WORKSPACE_BYTES = MAX_CONCURRENT * LIMITS.workspaceBytes();

  record SurveyLimits(
      int objects,
      int edges,
      int depth,
      int entries,
      int pathCharacters,
      int classes,
      int recordCharacters,
      long workspaceBytes) {
    SurveyLimits {
      if (objects < 1
          || objects > 16384
          || edges < 1
          || edges > 131072
          || depth < 1
          || depth > 256
          || entries < 1
          || entries > 8192
          || pathCharacters < 1
          || pathCharacters > (2 << 20)
          || classes < 1
          || classes > 64
          || recordCharacters < 16384
          || recordCharacters > 16384
          || workspaceBytes != (8L << 20)) {
        throw new IllegalArgumentException("Invalid fixed runfiles survey quota");
      }
    }
  }

  private final EventHandler reporter;
  @Nullable private final ByteBudget.Lease workspaceReservation;
  @Nullable private final ByteBudget workspace;
  private final SurveyLimits limits;
  private int active;
  private long eligible;
  private int records;
  private int complete;
  private int truncated;
  private long budgetSkipped;
  private long concurrencySkipped;
  private long recordLimitSkipped;
  private boolean finished;

  @Nullable
  static SkyWalkerRunfilesShapeSurvey create(
      boolean enabled, EventHandler reporter, ByteBudget budget) {
    return enabled ? new SkyWalkerRunfilesShapeSurvey(reporter, budget, LIMITS) : null;
  }

  SkyWalkerRunfilesShapeSurvey(EventHandler reporter, ByteBudget budget, SurveyLimits limits) {
    this.reporter = Objects.requireNonNull(reporter);
    this.limits = Objects.requireNonNull(limits);
    // Reserve all four existing workspaces before workers start. Pager traffic may consume the
    // remaining root capacity, but cannot steal an already admitted survey's workspace.
    workspaceReservation =
        budget.snapshot().limitBytes() < RESERVED_WORKSPACE_BYTES
            ? null
            : budget.tryAcquire(RESERVED_WORKSPACE_BYTES);
    try {
      workspace =
          workspaceReservation == null
              ? null
              : workspaceReservation.subBudget(RESERVED_WORKSPACE_BYTES);
    } catch (RuntimeException | Error failure) {
      if (workspaceReservation != null) {
        workspaceReservation.close();
      }
      throw failure;
    }
  }

  /** Called synchronously with a resident result, before optional pager publication. */
  void observe(ActionLookupData key, ActionExecutionValue value) {
    var rich = value.getRichArtifactData();
    if (rich == null || rich.getClass() != RunfilesArtifactValue.class) {
      return;
    }
    int sequence;
    ByteBudget.Lease reservation;
    synchronized (this) {
      if (finished) {
        return;
      }
      eligible = increment(eligible);
      if (records == MAX_RECORDS) {
        recordLimitSkipped = increment(recordLimitSkipped);
        return;
      }
      if (active == MAX_CONCURRENT) {
        concurrencySkipped = increment(concurrencySkipped);
        return;
      }
      // A failed command admission stays explicit for the whole observation lifetime. Never
      // race later pager releases or queue a native payload waiting for global capacity.
      reservation = workspace == null ? null : workspace.tryAcquire(limits.workspaceBytes());
      if (reservation == null) {
        budgetSkipped = increment(budgetSkipped);
        return;
      }
      active++;
      sequence = ++records;
    }
    try {
      boolean wasComplete = inspectAndReport(sequence, key, (RunfilesArtifactValue) rich);
      synchronized (this) {
        if (wasComplete) {
          complete++;
        } else {
          truncated++;
        }
      }
    } finally {
      try {
        reservation.close();
      } finally {
        synchronized (this) {
          active--;
        }
      }
    }
  }

  private boolean inspectAndReport(int sequence, ActionLookupData key, RunfilesArtifactValue rich) {
    // Both helper frames end before the shared reservation is refunded: native traversal refs
    // are cleared by inspect(), and the bounded result/builders are not retained by this owner.
    Result result = inspect(rich, limits);
    Encoded record = record(sequence, key, result, limits);
    // Neither a survey nor a pager monitor is held while external reporter code runs. The event
    // transfers bounded text only (at most 64 * 16 KiB per command) to the normal reporter owner.
    reporter.handle(Event.info(record.text()));
    return record.complete();
  }

  /** Only after action workers quiesce. Repeated finish is harmless. */
  void finish() {
    String summary;
    synchronized (this) {
      if (finished) {
        return;
      }
      if (active != 0) {
        throw new IllegalStateException("Runfiles survey finalized before workers quiesced");
      }
      finished = true;
      summary =
          PREFIX
              + "{\"type\":\"summary\",\"eligible\":"
              + eligible
              + ",\"records\":"
              + records
              + ",\"complete\":"
              + complete
              + ",\"truncated\":"
              + truncated
              + ",\"budget_skipped\":"
              + budgetSkipped
              + ",\"concurrency_skipped\":"
              + concurrencySkipped
              + ",\"record_limit_skipped\":"
              + recordLimitSkipped
              + ",\"record_limit\":"
              + MAX_RECORDS
              + ",\"scope\":\"Completion observations only; no cross-record identity, admission,"
              + " heap or M3 qualification\"}";
    }
    try {
      reporter.handle(Event.info(summary));
    } finally {
      close();
    }
  }

  /**
   * Abandons future observations; active borrowed workspaces retain the root credit until clear.
   */
  @Override
  public void close() {
    synchronized (this) {
      finished = true;
    }
    // Closing the backing lease fences future sub-budget admission and defers its refund until
    // every active observation releases its cleared traversal/reporting frame. Budget callbacks
    // may reenter this observer, so no observer monitor is held across the refund.
    if (workspaceReservation != null) {
      workspaceReservation.close();
    }
  }

  private static long increment(long value) {
    return value == Long.MAX_VALUE ? value : value + 1;
  }

  record ClassCount(String name, boolean nativeLoader, int uniqueObjects, int metadataEntries) {}

  record Result(
      long filesTotal,
      long treesTotal,
      long filesetsTotal,
      int filesVisited,
      int treesVisited,
      int filesetsVisited,
      int uniqueObjects,
      int examinedEdges,
      int maximumDepth,
      int maximumArrayWidth,
      int maximumMappingEntries,
      int pathCount,
      int pathCharacters,
      int maximumPathCharacters,
      int maximumPathSegments,
      int opaqueBoundaries,
      int storedSets,
      int customSuppliers,
      int cycles,
      boolean entryCensusComplete,
      boolean topologyComplete,
      boolean pathsComplete,
      boolean classCensusComplete,
      String stop,
      List<ClassCount> classes) {
    boolean complete() {
      return entryCensusComplete && topologyComplete && pathsComplete && classCensusComplete;
    }
  }

  private enum Kind {
    ARTIFACT,
    METADATA,
    LINK,
    ARRAY,
    SET,
    RUNFILES,
    TREE,
    RICH,
    CACHE,
    MAP,
    OPAQUE
  }

  private static final class Node {
    boolean done;
    int height;
  }

  private static final class Counts {
    int objects;
    int metadata;
  }

  /** Cursor frames retain existing lists/arrays, never a copy proportional to fan-out. */
  private static final class Frame {
    final Object value;
    final Kind kind;
    final Node node;
    final int depth;
    @Nullable Object data;
    @Nullable Iterator<? extends Map.Entry<?, ?>> mapping;
    long next;
    long size;
    int height;

    Frame(Object value, Kind kind, Node node, int depth) {
      this.value = value;
      this.kind = kind;
      this.node = node;
      this.depth = depth;
    }
  }

  static Result inspect(RunfilesArtifactValue rich, SurveyLimits limits) {
    var walker = new Walker(limits, rich.serializationData());
    try {
      walker.walk(rich);
      return walker.result();
    } finally {
      walker.clear();
    }
  }

  private static final class Walker {
    final SurveyLimits limits;
    final IdentityHashMap<Object, Node> seen = new IdentityHashMap<>();
    final IdentityHashMap<Class<?>, Counts> classes = new IdentityHashMap<>();
    final ArrayList<Class<?>> classOrder = new ArrayList<>();
    final ArrayDeque<Frame> stack = new ArrayDeque<>();
    final long filesTotal;
    final long treesTotal;
    final long filesetsTotal;
    final boolean parallelCounts;
    int filesVisited;
    int treesVisited;
    int filesetsVisited;
    int edges;
    int maximumDepth;
    int maximumWidth;
    int maximumMapping;
    int pathCount;
    int pathCharacters;
    int maximumPathCharacters;
    int maximumPathSegments;
    int opaque;
    int stored;
    int suppliers;
    int cycles;
    boolean topology = true;
    boolean paths = true;
    boolean classCensus = true;
    boolean halted;
    String stop = "none";

    Walker(SurveyLimits limits, RunfilesArtifactValue.SerializationData data) {
      this.limits = limits;
      filesTotal = data.files().size();
      treesTotal = data.trees().size();
      filesetsTotal = data.filesets().size();
      parallelCounts =
          filesTotal == data.fileValues().size()
              && treesTotal == data.treeValues().size()
              && filesetsTotal == data.filesetValues().size();
    }

    void walk(Object root) {
      enter(root, 0);
      while (!stack.isEmpty() && !halted) {
        if (Thread.currentThread().isInterrupted()) {
          halt("interrupted");
          break;
        }
        Frame frame = stack.peek();
        if (frame.next == frame.size) {
          frame.node.height = frame.height;
          frame.node.done = true;
          maximumDepth = Math.max(maximumDepth, frame.depth + frame.height);
          stack.pop();
          if (!stack.isEmpty()) {
            stack.peek().height = Math.max(stack.peek().height, frame.height + 1);
          }
          continue;
        }
        if (edges == limits.edges()) {
          halt("edges");
          break;
        }
        edges++;
        Object child;
        try {
          child = child(frame);
        } catch (ConcurrentModificationException | NoSuchElementException changedMapping) {
          halt("mapping_changed");
          break;
        }
        if (halted) {
          break;
        }
        Node prior = enter(child, frame.depth + 1);
        if (prior != null && prior.done) {
          frame.height = Math.max(frame.height, prior.height + 1);
          maximumDepth = Math.max(maximumDepth, frame.depth + prior.height + 1);
          if (maximumDepth > limits.depth()) {
            halt("depth");
          }
        }
      }
    }

    @Nullable
    Node enter(@Nullable Object value, int depth) {
      if (value == null || halted) {
        return null;
      }
      if (depth > limits.depth()) {
        halt("depth");
        return null;
      }
      maximumDepth = Math.max(maximumDepth, depth);
      Node prior = seen.get(value);
      if (prior != null) {
        if (!prior.done) {
          cycles++;
          halt("cycle");
        }
        return prior;
      }
      if (seen.size() == limits.objects()) {
        halt("objects");
        return null;
      }
      Counts count = counts(value.getClass());
      if (count != null) {
        count.objects++;
      }
      var node = new Node();
      seen.put(value, node);
      Kind kind = kind(value);
      var frame = new Frame(value, kind, node, depth);
      switch (kind) {
        case ARTIFACT -> path(((Artifact) value).getExecPath().getPathString());
        case METADATA -> metadata((FileArtifactValue) value, frame);
        case LINK -> {
          path(((SymlinkEntry) value).getPath().getPathString());
          frame.size = 1;
        }
        case ARRAY -> {
          frame.size = ((Object[]) value).length;
          maximumWidth = Math.max(maximumWidth, ((Object[]) value).length);
        }
        case SET -> {
          var set = (NestedSet<?>) value;
          if (set.isFromStorage()) {
            stored++;
            boundary();
          } else if (!set.isEmpty()) {
            frame.data = set.getChildren();
            frame.size = 1;
          }
        }
        case RUNFILES -> {
          try {
            var data = ((Runfiles) value).serializationData();
            frame.data = data;
            path(data.prefix());
            frame.size = 4;
          } catch (IllegalStateException customSupplier) {
            suppliers++;
            boundary();
          }
        }
        case TREE -> {
          var data = ((RunfilesTreeImpl) value).serializationData();
          frame.data = data;
          path(data.execPath().getPathString());
          if (data.originatingTargetRoot() != null) {
            path(data.originatingTargetRoot().getExecPath().getPathString());
          }
          frame.size = 3;
        }
        case RICH -> {
          var data = ((RunfilesArtifactValue) value).serializationData();
          frame.data = data;
          if (!parallelCounts) {
            halt("parallel_counts");
          } else {
            frame.size = 2L * (filesTotal + treesTotal + filesetsTotal) + 2;
          }
        }
        case CACHE -> {
          frame.data = ((MappingCache) value).peek();
          frame.size = 1;
        }
        case MAP -> {
          var map = (TreeMap<?, ?>) value;
          if (map.comparator() != null) {
            boundary();
          } else {
            maximumMapping = Math.max(maximumMapping, map.size());
            frame.mapping = map.entrySet().iterator();
            frame.size = map.size();
          }
        }
        case OPAQUE -> boundary();
      }
      stack.push(frame);
      return node;
    }

    @Nullable
    Object child(Frame frame) {
      long index = frame.next++;
      return switch (frame.kind) {
        case ARRAY -> ((Object[]) frame.value)[(int) index];
        case LINK -> ((SymlinkEntry) frame.value).getArtifact();
        case SET, CACHE, METADATA -> frame.data;
        case RUNFILES -> {
          var data = (Runfiles.SerializationData) frame.data;
          yield switch ((int) index) {
            case 0 -> data.artifacts();
            case 1 -> data.symlinks();
            case 2 -> data.rootSymlinks();
            default -> data.cachedAllArtifacts();
          };
        }
        case TREE -> {
          var data = (RunfilesTreeImpl.SerializationData) frame.data;
          yield switch ((int) index) {
            case 0 -> data.runfiles();
            case 1 -> data.repoMappingManifest();
            default -> ((RunfilesTreeImpl) frame.value).mappingCacheForSerialization();
          };
        }
        case RICH ->
            richChild((RunfilesArtifactValue.SerializationData) frame.data, index, frame.value);
        case MAP -> {
          Map.Entry<?, ?> entry = frame.mapping.next();
          if (!(entry.getKey() instanceof PathFragment key)
              || entry.getValue() != null && !(entry.getValue() instanceof Artifact)) {
            boundary();
            yield null;
          }
          path(key.getPathString());
          yield entry.getValue();
        }
        default -> throw new IllegalStateException("Leaf survey frame has children");
      };
    }

    @Nullable
    Object richChild(RunfilesArtifactValue.SerializationData data, long index, Object rich) {
      long total = filesTotal + treesTotal + filesetsTotal;
      if (index == 2 * total) {
        return data.runfilesTree();
      }
      if (index == 2 * total + 1) {
        return ((RunfilesArtifactValue) rich).getMetadata();
      }
      long pair = index / 2;
      if (pair >= limits.entries()) {
        halt("entries");
        return null;
      }
      int group = pair < filesTotal ? 0 : pair < filesTotal + treesTotal ? 1 : 2;
      int offset =
          (int) (pair - (group == 0 ? 0 : group == 1 ? filesTotal : filesTotal + treesTotal));
      if (index % 2 == 0) {
        return (group == 0 ? data.files() : group == 1 ? data.trees() : data.filesets())
            .get(offset);
      }
      Object metadata =
          (group == 0 ? data.fileValues() : group == 1 ? data.treeValues() : data.filesetValues())
              .get(offset);
      Counts count = counts(metadata.getClass());
      if (count != null) {
        count.metadata++;
      }
      switch (group) {
        case 0 -> filesVisited++;
        case 1 -> treesVisited++;
        default -> filesetsVisited++;
      }
      return metadata;
    }

    @Nullable
    Counts counts(Class<?> type) {
      Counts count = classes.get(type);
      if (count == null) {
        if (classes.size() == limits.classes()) {
          classCensus = false;
          return null;
        }
        count = new Counts();
        classes.put(type, count);
        classOrder.add(type);
      }
      return count;
    }

    void metadata(FileArtifactValue value, Frame frame) {
      // Exact private native classes are identified by BOTH binary name and native classloader.
      // In particular, a resolved wrapper's type/digest/size delegate to arbitrary metadata: never
      // call them. Read its own final path and delegate fields, then classify the delegate as a
      // separately charged child. Unknown delegates remain opaque without any getter invocation.
      Class<?> type = value.getClass();
      if (type.getClassLoader() != FileArtifactValue.class.getClassLoader()) {
        boundary();
        paths = false;
        return;
      }
      switch (type.getName()) {
        case "com.google.devtools.build.lib.actions.FileArtifactValue$RegularFileArtifactValue",
            "com.google.devtools.build.lib.actions.FileArtifactValue$SymlinkTreeProxyArtifactValue" -> {}
        case "com.google.devtools.build.lib.actions.FileArtifactValue$ResolvedSymlinkArtifactValue" -> {
          PathFragment resolved = value.getResolvedPath();
          if (resolved != null) {
            path(resolved.getPathString());
          }
          frame.data = value.getResolvedSymlinkDelegateForSerialization();
          frame.size = 1;
        }
        case "com.google.devtools.build.lib.actions.FileArtifactValue$UnresolvedSymlinkArtifactValue" ->
            path(value.getUnresolvedSymlinkTarget());
        default -> {
          boundary();
          paths = false;
        }
      }
    }

    void path(String value) {
      maximumPathCharacters = Math.max(maximumPathCharacters, value.length());
      if (value.length() > limits.pathCharacters() - pathCharacters) {
        paths = false;
        if (stop.equals("none")) {
          stop = "path_characters";
        }
        return;
      }
      int start =
          value.startsWith("/")
              ? 1
              : value.length() >= 3 && value.charAt(1) == ':' && value.charAt(2) == '/' ? 3 : 0;
      int segments = value.length() > start ? 1 : 0;
      for (int i = 0; i < value.length(); i++) {
        if (i >= start && value.charAt(i) == '/') {
          segments++;
        }
      }
      maximumPathSegments = Math.max(maximumPathSegments, segments);
      pathCharacters += value.length();
      pathCount++;
    }

    void boundary() {
      opaque++;
      topology = false;
      paths = false;
    }

    void halt(String reason) {
      halted = true;
      topology = false;
      paths = false;
      // A terminal structural stop supersedes an earlier nonfatal path-character truncation.
      // In particular, a proved over-limit shared-DAG height must report the depth stop explicitly.
      stop = reason;
    }

    Result result() {
      var descriptions = new ArrayList<ClassCount>(classOrder.size());
      for (Class<?> type : classOrder) {
        Counts count = classes.get(type);
        descriptions.add(
            new ClassCount(
                type.getName(),
                type.getClassLoader() == FileArtifactValue.class.getClassLoader(),
                count.objects,
                count.metadata));
      }
      return new Result(
          filesTotal,
          treesTotal,
          filesetsTotal,
          filesVisited,
          treesVisited,
          filesetsVisited,
          seen.size(),
          edges,
          maximumDepth,
          maximumWidth,
          maximumMapping,
          pathCount,
          pathCharacters,
          maximumPathCharacters,
          maximumPathSegments,
          opaque,
          stored,
          suppliers,
          cycles,
          parallelCounts
              && filesVisited == filesTotal
              && treesVisited == treesTotal
              && filesetsVisited == filesetsTotal,
          topology && !halted,
          paths,
          classCensus,
          stop,
          List.copyOf(descriptions));
    }

    void clear() {
      stack.clear();
      seen.clear();
      classes.clear();
      classOrder.clear();
    }
  }

  private static Kind kind(Object value) {
    // Artifact.getExecPath is final. SymlinkEntry is final. NestedSet is sealed and all three
    // inspected accessors (isFromStorage/isEmpty/getChildren) are final; stored children are never
    // requested. PathFragment is likewise sealed with private native constructors. Subclassable
    // RunfilesTree and FileArtifactValue require the separate exact-native gates below/above.
    if (value instanceof Artifact) {
      return Kind.ARTIFACT;
    }
    if (value instanceof FileArtifactValue) {
      return Kind.METADATA;
    }
    if (value instanceof SymlinkEntry) {
      return Kind.LINK;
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
    if (value.getClass() == MappingCache.class) {
      return Kind.CACHE;
    }
    if (value.getClass() == TreeMap.class) {
      return Kind.MAP;
    }
    return Kind.OPAQUE;
  }

  private record Encoded(String text, boolean complete) {}

  private static Encoded record(
      int sequence, ActionLookupData key, Result result, SurveyLimits limits) {
    var json = new Json(limits.recordCharacters());
    json.text.append(PREFIX).append("{\"type\":\"record\"");
    json.number("sequence", sequence);
    json.number("action_index", key.getActionIndex());
    Label label = key.getLabel();
    json.field("repository", label == null ? null : label.getRepository().getName(), 96);
    json.field("package", label == null ? null : label.getPackageName(), 192);
    json.field("target", label == null ? null : label.getName(), 192);
    json.number("files_total", result.filesTotal());
    json.number("files_visited", result.filesVisited());
    json.number("trees_total", result.treesTotal());
    json.number("trees_visited", result.treesVisited());
    json.number("filesets_total", result.filesetsTotal());
    json.number("filesets_visited", result.filesetsVisited());
    json.number("unique_objects", result.uniqueObjects());
    json.number("examined_edges", result.examinedEdges());
    json.number("maximum_depth", result.maximumDepth());
    json.number("maximum_array_width", result.maximumArrayWidth());
    json.number("maximum_mapping_entries", result.maximumMappingEntries());
    json.number("paths_visited", result.pathCount());
    json.number("path_characters_examined", result.pathCharacters());
    json.number("maximum_path_characters", result.maximumPathCharacters());
    json.number("maximum_path_segments", result.maximumPathSegments());
    json.number("opaque_boundaries", result.opaqueBoundaries());
    json.number("stored_sets", result.storedSets());
    json.number("custom_suppliers", result.customSuppliers());
    json.number("cycles", result.cycles());
    json.bool("entry_census_complete", result.entryCensusComplete());
    json.bool("topology_complete", result.topologyComplete());
    json.bool("paths_complete", result.pathsComplete());
    json.bool("class_census_complete", result.classCensusComplete());
    json.field("stop", result.stop(), 32);
    json.number("object_limit", limits.objects());
    json.number("edge_limit", limits.edges());
    json.number("depth_limit", limits.depth());
    json.number("entry_limit", limits.entries());
    json.number("path_character_limit", limits.pathCharacters());
    json.number("class_limit", limits.classes());
    json.number("declared_workspace_bytes", limits.workspaceBytes());
    json.text.append(",\"classes\":[");
    for (int i = 0; i < result.classes().size(); i++) {
      if (i != 0) {
        json.text.append(',');
      }
      var count = result.classes().get(i);
      json.text.append("{\"index\":").append(i);
      json.field("name", count.name(), 128);
      json.bool("native_loader", count.nativeLoader());
      json.number("unique", count.uniqueObjects());
      json.number("metadata_entries", count.metadataEntries());
      json.text.append('}');
    }
    json.text.append(']');
    json.bool("text_truncated", json.truncated);
    json.bool("truncated", !result.complete() || json.truncated);
    json.field(
        "scope",
        "Typed structure, resolved-wrapper delegate edges and outer metadata classes/paths; no"
            + " other metadata interiors, cross-record identity, admission or heap qualification",
        192);
    json.text.append('}');
    if (json.text.length() > limits.recordCharacters()) {
      throw new IllegalStateException("Runfiles survey exceeded its fixed JSON quotas");
    }
    return new Encoded(json.text.toString(), result.complete() && !json.truncated);
  }

  /** All values have fixed escaped quotas; raw native paths and object formatting are forbidden. */
  private static final class Json {
    final StringBuilder text;
    boolean truncated;

    Json(int capacity) {
      text = new StringBuilder(capacity);
    }

    void number(String key, long value) {
      text.append(",\"").append(key).append("\":").append(value);
    }

    void bool(String key, boolean value) {
      text.append(",\"").append(key).append("\":").append(value);
    }

    void field(String key, @Nullable String value, int quota) {
      text.append(",\"").append(key).append("\":");
      if (value == null) {
        text.append("null");
        return;
      }
      text.append('"');
      int end = text.length() + quota;
      for (int i = 0; i < value.length(); i++) {
        char ch = value.charAt(i);
        boolean unicode = ch < 32 || ch > 126;
        int size = unicode ? 6 : ch == '"' || ch == '\\' ? 2 : 1;
        boolean pair =
            Character.isHighSurrogate(ch)
                && i + 1 < value.length()
                && Character.isLowSurrogate(value.charAt(i + 1));
        if (text.length() + (pair ? 12 : size) > end) {
          truncated = true;
          break;
        }
        if (unicode) {
          text.append("\\u");
          for (int shift = 12; shift >= 0; shift -= 4) {
            text.append(Character.forDigit((ch >> shift) & 15, 16));
          }
          if (pair) {
            ch = value.charAt(++i);
            text.append("\\u");
            for (int shift = 12; shift >= 0; shift -= 4) {
              text.append(Character.forDigit((ch >> shift) & 15, 16));
            }
          }
        } else {
          if (size == 2) {
            text.append('\\');
          }
          text.append(ch);
        }
      }
      text.append('"');
    }
  }
}
