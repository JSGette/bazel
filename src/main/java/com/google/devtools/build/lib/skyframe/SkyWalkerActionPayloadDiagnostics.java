// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.base.Preconditions.checkState;

import com.google.devtools.build.lib.actions.Action;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionOwner;
import com.google.devtools.build.lib.cmdline.Label;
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

    // Only already resident scalars, class names and the first eight map entries are inspected.
    // In particular, do not format values/keys, walk runfiles/modules, or resolve references here.
    ActionOwner owner = action.getOwner();
    var fileValues = value.getAllFileValues();
    var treeValues = value.getAllTreeArtifactValues();
    var richData = value.getRichArtifactData();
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
    for (var output : fileValues.entrySet()) {
      if (samples == MAX_SAMPLES) {
        break;
      }
      record.sample("file", output.getKey().getClass(), output.getValue().getClass(), samples++);
    }
    for (var output : treeValues.entrySet()) {
      if (samples == MAX_SAMPLES) {
        break;
      }
      record.sample("tree", output.getKey().getClass(), output.getValue().getClass(), samples++);
    }
    record.text.append(']');
    record.truncated |= (long) fileValues.size() + treeValues.size() > samples;
    reporter.handle(Event.info(record.finish()));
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

  /** Fixed field quotas also bound escaped JSON; at most 64 such builders can be live at once. */
  static final class RecordBuilder {
    final StringBuilder text = new StringBuilder(MAX_RECORD_CHARS);
    boolean truncated;

    RecordBuilder(int sequence) {
      text.append(PREFIX).append("{\"type\":\"record\",\"sequence\":").append(sequence);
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

    void sample(String kind, Class<?> artifact, Class<?> metadata, int index) {
      if (index != 0) {
        text.append(',');
      }
      text.append("{\"kind\":\"").append(kind).append('"');
      field("artifact_class", artifact.getName(), 128);
      field("metadata_class", metadata.getName(), 128);
      text.append('}');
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
      text.append(",\"truncated\":").append(truncated).append('}');
      checkState(
          text.length() <= MAX_RECORD_CHARS, "Diagnostic record exceeded fixed field quotas");
      return text.toString();
    }
  }
}
