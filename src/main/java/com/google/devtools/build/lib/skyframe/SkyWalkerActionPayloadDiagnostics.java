// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.base.Preconditions.checkState;

import com.google.devtools.build.lib.actions.Action;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionOwner;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import javax.annotation.Nullable;

/**
 * Command-local, bounded descriptions of rejected resident action payloads; never a coverage
 * census.
 */
final class SkyWalkerActionPayloadDiagnostics {
  static final String PREFIX = "SkyWalker action-payload rejection ";
  static final int MAX_RECORDS = 64;
  static final int MAX_SAMPLES = 8;
  static final int MAX_RECORD_CHARS = 4096;
  private static final int RECORD_TAIL_CHARS = 32;
  private static final int INNER_TAIL_CHARS = 96;

  private final EventHandler reporter;
  private int records;
  private long omitted;
  private boolean finished;

  @Nullable
  static SkyWalkerActionPayloadDiagnostics create(boolean enabled, EventHandler reporter) {
    return enabled ? new SkyWalkerActionPayloadDiagnostics(reporter) : null;
  }

  private SkyWalkerActionPayloadDiagnostics(EventHandler reporter) {
    this.reporter = reporter;
  }

  /** Called only after the pager has returned, with no pager or diagnostic monitor held. */
  void rejected(ActionLookupData key, Action action, ActionExecutionValue value) {
    int sequence;
    synchronized (this) {
      if (finished) {
        return;
      }
      if (records == MAX_RECORDS) {
        if (omitted != Long.MAX_VALUE) {
          omitted++;
        }
        return;
      }
      sequence = ++records;
    }

    // Only resident scalar fields and at most eight outer/inner entries are inspected. Never
    // compute mappings, flatten nested sets, format values/keys, or resolve references here.
    ActionOwner owner = action.getOwner();
    var fileValues = value.getAllFileValues();
    var treeValues = value.getAllTreeArtifactValues();
    var richData = value.getRichArtifactData();
    RunfilesArtifactValue runfiles =
        richData != null && richData.getClass() == RunfilesArtifactValue.class
            ? (RunfilesArtifactValue) richData
            : null;
    InnerDescription inner = runfiles == null ? null : describeInner(runfiles);
    int innerReserve = inner == null ? 0 : inner.prefix().length() + INNER_TAIL_CHARS + 12;
    var record = new RecordBuilder(sequence);
    record.field("key_function", key.getActionLookupKey().functionName().getName(), 96);
    record.field("key_class", key.getActionLookupKey().getClass().getName(), 96);
    record.label("key_label", key.getLabel());
    record.label("action_label", owner == null ? null : owner.getLabel());
    record.field("configuration", owner == null ? null : owner.getConfigurationChecksum(), 96);
    record.number("action_index", key.getActionIndex());
    record.field("mnemonic", action.getMnemonic(), 96);
    record.field("value_class", value.getClass().getName(), 128);
    record.field("rich_class", richData == null ? null : richData.getClass().getName(), 128);
    record.number("file_outputs", fileValues.size());
    record.number("tree_outputs", treeValues.size());
    record.text.append(",\"samples\":[");
    int samples = 0;
    int attemptedSamples = 0;
    boolean outerBudgetExhausted = false;
    for (var output : fileValues.entrySet()) {
      if (attemptedSamples == MAX_SAMPLES) {
        break;
      }
      attemptedSamples++;
      if (!record.sample(
          "file",
          output.getKey().getClass(),
          output.getValue().getClass(),
          samples,
          innerReserve)) {
        outerBudgetExhausted = true;
        break;
      }
      samples++;
    }
    for (var output : treeValues.entrySet()) {
      if (attemptedSamples == MAX_SAMPLES || outerBudgetExhausted) {
        break;
      }
      attemptedSamples++;
      if (!record.sample(
          "tree",
          output.getKey().getClass(),
          output.getValue().getClass(),
          samples,
          innerReserve)) {
        break;
      }
      samples++;
    }
    record.text.append(']');
    record.truncated |= (long) fileValues.size() + treeValues.size() > samples;
    if (inner != null) {
      appendInner(record, runfiles, inner, MAX_SAMPLES - attemptedSamples);
    }
    reporter.handle(Event.info(record.finish()));
  }

  /** Contains only encoded text/scalars; no native payload alias can escape through the event. */
  private record InnerDescription(String prefix, long total, boolean truncated) {}

  private static InnerDescription describeInner(RunfilesArtifactValue rich) {
    var data = rich.serializationData();
    var out = new RecordBuilder(",\"inner\":{\"kind\":\"runfiles\"");
    out.number("files", data.files().size());
    out.number("trees", data.trees().size());
    out.number("filesets", data.filesets().size());
    out.bool(
        "parallel_counts_match",
        data.files().size() == data.fileValues().size()
            && data.trees().size() == data.treeValues().size()
            && data.filesets().size() == data.filesetValues().size());
    var tree = data.runfilesTree();
    out.field("tree_class", tree.getClass().getName(), 96);
    boolean nativeTree = tree.getClass() == RunfilesTreeImpl.class;
    out.bool("native_tree", nativeTree);
    if (nativeTree) {
      var state = ((RunfilesTreeImpl) tree).serializationData();
      out.number("exec_path_chars", state.execPath().getPathString().length());
      out.bool("build_links", state.buildRunfileLinks());
      out.bool("mapping_cache_enabled", state.cacheMapping());
      out.field("symlink_mode", state.runfileSymlinksMode().name(), 16);
      out.field(
          "repo_manifest_class",
          state.repoMappingManifest() == null
              ? null
              : state.repoMappingManifest().getClass().getName(),
          96);
      var root = state.originatingTargetRoot();
      out.field("origin_root_type", root == null ? null : root.getRootType().name(), 16);
      if (root == null) {
        out.field("origin_root_exec_chars", null, 0);
      } else {
        out.number("origin_root_exec_chars", root.getExecPath().getPathString().length());
      }
      // Runfiles is final. This accessor only checks supplier identity and reads existing fields.
      Runfiles.SerializationData runfilesState = null;
      try {
        runfilesState = state.runfiles().serializationData();
      } catch (IllegalStateException customSupplier) {
        // Never inspect/format the supplier or the exception; no supplier callback is invoked.
      }
      out.bool("default_supplier", runfilesState != null);
      out.number("workspace_chars", state.runfiles().getPrefix().length());
      if (runfilesState != null) {
        out.field("conflict_policy", runfilesState.conflictPolicy().name(), 8);
        out.text.append(",\"sets\":{");
        out.nestedSet("artifacts", runfilesState.artifacts(), false);
        out.nestedSet("symlinks", runfilesState.symlinks(), true);
        out.nestedSet("root_symlinks", runfilesState.rootSymlinks(), true);
        out.nestedSet("cached", runfilesState.cachedAllArtifacts(), true);
        out.text.append('}');
        out.field(
            "cache_relation",
            runfilesState.cachedAllArtifacts() == null
                ? "absent"
                : runfilesState.cachedAllArtifacts() == runfilesState.artifacts()
                    ? "same_as_artifacts"
                    : "distinct",
            24);
        out.field("cache_union_check", "not_performed", 16);
      }
    }
    // Fixed field quotas and four constant-size set descriptions bound this section independently
    // of graph/list/path sizes. The open object is completed only after shared-budget sampling.
    checkState(out.text.length() <= 2048, "Inner scalar diagnostic exceeded fixed quotas");
    return new InnerDescription(
        out.text.toString(),
        (long) data.files().size() + data.trees().size() + data.filesets().size(),
        out.truncated);
  }

  private static void appendInner(
      RecordBuilder record,
      RunfilesArtifactValue rich,
      InnerDescription description,
      int capacity) {
    checkState(record.canAppend(description.prefix(), INNER_TAIL_CHARS + 12));
    record.text.append(description.prefix()).append(",\"samples\":[");
    var data = rich.serializationData();
    int sampled = 0;
    boolean truncated = description.truncated();
    sampling:
    for (int index = 0; index < MAX_SAMPLES && sampled < capacity; index++) {
      for (int kind = 0; kind < 3 && sampled < capacity; kind++) {
        var artifacts = kind == 0 ? data.files() : kind == 1 ? data.trees() : data.filesets();
        var metadata =
            kind == 0 ? data.fileValues() : kind == 1 ? data.treeValues() : data.filesetValues();
        if (index >= artifacts.size()) {
          continue;
        }
        var sample = new RecordBuilder(sampled == 0 ? "{" : ",{");
        sample.text.append("\"kind\":");
        sample.quoted(kind == 0 ? "file" : kind == 1 ? "tree" : "fileset", 8);
        sample.number("index", index);
        Artifact artifact = artifacts.get(index);
        sample.field("artifact_class", artifact.getClass().getName(), 96);
        sample.field(
            "metadata_class",
            index < metadata.size() ? metadata.get(index).getClass().getName() : "<missing>",
            96);
        Object owner = null;
        String ownerState = "uninspected";
        if (artifact.getClass() == SourceArtifact.class) {
          owner = artifact.getArtifactOwner();
          ownerState = "source";
        } else if (artifact instanceof DerivedArtifact derived) {
          // Guard the native precondition: its failure message would format the entire artifact.
          if (derived.hasGeneratingActionKey()) {
            owner = derived.getGeneratingActionKey().getActionLookupKey();
            ownerState = "generated";
          } else {
            ownerState = "unassigned";
          }
        }
        sample.field("owner_class", owner == null ? null : owner.getClass().getName(), 96);
        sample.field("owner_state", ownerState, 16);
        sample.text.append('}');
        if (!record.canAppend(sample.text, INNER_TAIL_CHARS)) {
          truncated = true;
          break sampling;
        }
        record.text.append(sample.text);
        truncated |= sample.truncated;
        sampled++;
      }
    }
    long unsampled = description.total() - sampled;
    truncated |= unsampled != 0;
    record.text.append(']');
    record.number("sampled", sampled);
    record.number("unsampled", unsampled);
    record.bool("truncated", truncated);
    record.text.append('}');
    record.truncated |= truncated;
  }

  /** The executor calls this after its action workers quiesce; the callback runs outside locks. */
  void finish() {
    int emitted;
    long skipped;
    synchronized (this) {
      if (finished) {
        return;
      }
      finished = true;
      emitted = records;
      skipped = omitted;
    }
    reporter.handle(
        Event.info(
            PREFIX
                + "{\"type\":\"summary\",\"records\":"
                + emitted
                + ",\"omitted\":"
                + skipped
                + ",\"limit\":"
                + MAX_RECORDS
                + "}"));
  }

  /** At most 64 active descriptions use fixed field quotas and bounded temporary builders. */
  static final class RecordBuilder {
    final StringBuilder text = new StringBuilder(MAX_RECORD_CHARS);
    boolean truncated;

    RecordBuilder(int sequence) {
      text.append(PREFIX).append("{\"type\":\"record\",\"sequence\":").append(sequence);
    }

    private RecordBuilder(String initial) {
      text.append(initial);
    }

    void field(String name, @Nullable String value, int maximumEncodedChars) {
      text.append(",\"").append(name).append("\":");
      quoted(value, maximumEncodedChars);
    }

    void label(String name, @Nullable Label label) {
      if (label == null) {
        field(name, null, 192);
        return;
      }
      var repository = label.getRepository();
      labelComponents(
          name,
          repository.getName(),
          label.getPackageName(),
          label.getName(),
          repository.isVisible());
    }

    // Package-private for testing the quota independently of native label validation/interning.
    void labelComponents(
        String name, String repository, String packageName, String target, boolean visible) {
      if (!visible) {
        // A non-visible repository's formatted context/suggestion can itself be arbitrarily long.
        field(name, "<non-visible>", 192);
        truncated = true;
        return;
      }
      text.append(",\"").append(name).append("\":");
      // These are references to existing component strings, never a concatenated canonical label.
      // All six components share one escaped quota, and a truncated component ends the field.
      quotedParts(
          192, repository.isEmpty() ? "" : "@@", repository, "//", packageName, ":", target);
    }

    void number(String name, long value) {
      text.append(",\"").append(name).append("\":").append(value);
    }

    void bool(String name, boolean value) {
      text.append(",\"").append(name).append("\":").append(value);
    }

    private void nestedSet(String name, @Nullable NestedSet<?> set, boolean comma) {
      if (comma) {
        text.append(',');
      }
      text.append('"').append(name).append("\":");
      if (set == null) {
        text.append("null");
        return;
      }
      boolean storage = set.isFromStorage();
      text.append("{\"storage\":").append(storage);
      bool("empty", set.isEmpty());
      bool("singleton", set.isSingleton());
      number("depth", set.getApproxDepth());
      field("order", set.getOrder().name(), 16);
      field("owner_class", set.getOwner() == null ? null : set.getOwner().getClass().getName(), 96);
      number("index", set.getIndex());
      if (storage) {
        // getChildren blocks on storage futures; even isReady would inspect that future.
        field("top_slots", null, 0);
      } else {
        Object children = set.getChildren();
        number("top_slots", children instanceof Object[] array ? array.length : 1);
      }
      text.append('}');
    }

    private boolean canAppend(CharSequence fragment, int reserve) {
      return fragment.length() <= MAX_RECORD_CHARS - text.length() - RECORD_TAIL_CHARS - reserve;
    }

    boolean sample(String kind, Class<?> artifact, Class<?> metadata, int index, int reserve) {
      var sample = new RecordBuilder(index == 0 ? "{" : ",{");
      sample.text.append("\"kind\":\"").append(kind).append('"');
      sample.field("artifact_class", artifact.getName(), 128);
      sample.field("metadata_class", metadata.getName(), 128);
      sample.text.append('}');
      if (!canAppend(sample.text, reserve + 1)) {
        truncated = true;
        return false;
      }
      text.append(sample.text);
      truncated |= sample.truncated;
      return true;
    }

    void quoted(@Nullable String value, int maximumEncodedChars) {
      if (value == null) {
        text.append("null");
        return;
      }
      quotedParts(maximumEncodedChars, value);
    }

    private void quotedParts(int maximumEncodedChars, String... parts) {
      text.append('"');
      int endPosition = text.length() + maximumEncodedChars;
      for (String part : parts) {
        if (!escapedPart(part, endPosition)) {
          truncated = true;
          break;
        }
      }
      text.append('"');
    }

    private boolean escapedPart(String value, int endPosition) {
      int index = 0;
      while (index < value.length()) {
        char character = value.charAt(index);
        int chars =
            character < 32 || character > 126 ? 6 : character == '"' || character == '\\' ? 2 : 1;
        // Avoid truncating a UTF-16 pair between its two JSON escapes.
        boolean pair =
            Character.isHighSurrogate(character)
                && index + 1 < value.length()
                && Character.isLowSurrogate(value.charAt(index + 1));
        if (text.length() + (pair ? 12 : chars) > endPosition) {
          return false;
        }
        escaped(character);
        index++;
        if (pair) {
          escaped(value.charAt(index++));
        }
      }
      return true;
    }

    private void escaped(char character) {
      if (character < 32 || character > 126) {
        text.append("\\u");
        for (int shift = 12; shift >= 0; shift -= 4) {
          text.append(Character.forDigit((character >> shift) & 15, 16));
        }
      } else {
        if (character == '"' || character == '\\') {
          text.append('\\');
        }
        text.append(character);
      }
    }

    String finish() {
      checkState(canAppend("", 0), "Diagnostic tail reservation was lost");
      text.append(",\"truncated\":").append(truncated).append('}');
      checkState(
          text.length() <= MAX_RECORD_CHARS, "Diagnostic record exceeded fixed field quotas");
      return text.toString();
    }
  }
}
