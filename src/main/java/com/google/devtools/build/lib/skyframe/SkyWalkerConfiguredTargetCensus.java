// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import com.google.devtools.build.lib.analysis.TransitiveInfoProviderMapImpl;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.packages.BuiltinProvider;
import com.google.devtools.build.lib.packages.StarlarkProvider;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.skyframe.SkyValue;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * Bounded scalar census at the configured-target result seam, including publisher bypasses.
 *
 * <p>Counts compute completions and fresh factory results separately, not unique graph nodes or
 * retained heap. Only fresh private native rule values and exact provider maps are inspected. No
 * provider fields, lazy wrappers, nested sets, callbacks or filesystem content are evaluated.
 * Signatures contain copied scalar text only; no target, provider, class, key or action object is
 * retained. The fixed reservation covers declared census storage/workspace, not transitive native
 * heap. Aggregate truncation is explicit.
 */
final class SkyWalkerConfiguredTargetCensus implements AutoCloseable {
  static final String PREFIX = "SKYWALKER_CONFIGURED_TARGET_CENSUS ";
  static final long WORKSPACE_BYTES = 8L << 20;
  static final int MAX_SIGNATURES = 1024;
  static final int MAX_SIGNATURE_CHARACTERS = 2048;
  static final int MAX_FIELD_CHARACTERS = 512;
  static final int MAX_PROVIDERS = 128;

  private final EventHandler reporter;
  @Nullable private final ByteBudget.Lease reservation;
  @Nullable private Map<String, long[]> signatures;
  private long observations;
  private long completedResults;
  private long ruleObservations;
  private long completeRuleObservations;
  private long providerEntries;
  private long inspectedProviders;
  private long omittedProviders;
  private long unknownKeys;
  private long uninspectedValues;
  private long invalidNativeValues;
  private long truncatedSignatures;
  private long budgetSkipped;
  private boolean overflow;
  private boolean closed;

  SkyWalkerConfiguredTargetCensus(EventHandler reporter, ByteBudget budget) {
    this.reporter = Objects.requireNonNull(reporter);
    reservation =
        budget.snapshot().limitBytes() < WORKSPACE_BYTES
            ? null
            : budget.tryAcquire(WORKSPACE_BYTES);
    try {
      signatures = reservation == null ? null : new TreeMap<>();
    } catch (RuntimeException | Error failure) {
      if (reservation != null) {
        reservation.close();
      }
      throw failure;
    }
  }

  /** Classify every completed result, including delegated/lazy wrappers, without opening it. */
  synchronized void observeCompletion(@Nullable SkyValue value) {
    if (value == null || closed) {
      return;
    }
    completedResults = add(completedResults, 1);
    if (signatures == null) {
      budgetSkipped = add(budgetSkipped, 1);
    } else {
      signature(0, "completion", value.getClass().getName());
    }
  }

  /**
   * Called only on a fresh private factory result, before publication or mutation-owner binding.
   * Reused/delegated values must use observeCompletion: even a native rule value's ordinary getter
   * can invoke its mutation owner's read barrier. No reporter call runs under this monitor.
   */
  synchronized void observeFreshFactoryResult(@Nullable SkyValue value) {
    if (value == null || closed) {
      return;
    }
    observations = add(observations, 1);
    if (signatures == null) {
      budgetSkipped = add(budgetSkipped, 1);
      return;
    }
    signature(0, "value", value.getClass().getName());
    if (value.getClass() != RuleConfiguredTargetValue.class) {
      uninspectedValues = add(uninspectedValues, 1);
      return;
    }
    ruleObservations = add(ruleObservations, 1);
    var ruleValue = (RuleConfiguredTargetValue) value;
    var target = ruleValue.getConfiguredTarget();
    if (target == null) {
      invalidNativeValues = add(invalidNativeValues, 1);
      return;
    }
    var id = target.getRuleClassId();
    boolean complete = signature(ruleValue.getActions().size(), "rule", id.name(), id.key());
    var map = target.getProvidersForSerialization();
    if (map == null || map.getClass() != TransitiveInfoProviderMapImpl.class) {
      invalidNativeValues = add(invalidNativeValues, 1);
      return;
    }
    int count = map.getProviderCount();
    providerEntries = add(providerEntries, count);
    int inspected = Math.min(count, MAX_PROVIDERS);
    omittedProviders = add(omittedProviders, count - inspected);
    complete &= count == inspected;
    for (int i = 0; i < inspected; i++) {
      Object key = map.getProviderKeyAt(i);
      Object provider = map.getProviderInstanceAt(i);
      inspectedProviders = add(inspectedProviders, 1);
      String valueClass = provider == null ? "null" : provider.getClass().getName();
      boolean recorded;
      if (key instanceof Class<?> type) {
        recorded =
            signature(0, "provider", id.name(), id.key(), "class", type.getName(), valueClass);
      } else if (key instanceof String text) {
        recorded = signature(0, "provider", id.name(), id.key(), "legacy", text, valueClass);
      } else if (key != null && key.getClass() == BuiltinProvider.Key.class) {
        var builtin = (BuiltinProvider.Key) key;
        recorded =
            signature(
                0,
                "provider",
                id.name(),
                id.key(),
                "builtin",
                builtin.getName(),
                builtin.getProviderClass().getName(),
                valueClass);
      } else if (key != null && key.getClass() == StarlarkProvider.Key.class) {
        var starlark = (StarlarkProvider.Key) key;
        var label = starlark.getExtensionLabel();
        recorded =
            signature(
                0,
                "provider",
                id.name(),
                id.key(),
                "starlark",
                label.getRepository().getName(),
                label.getPackageName(),
                label.getName(),
                starlark.getExportedName(),
                valueClass);
      } else {
        unknownKeys = add(unknownKeys, 1);
        recorded =
            signature(
                0,
                "provider",
                id.name(),
                id.key(),
                "unknown",
                key == null ? "null" : key.getClass().getName(),
                valueClass);
        complete = false;
      }
      complete &= recorded;
    }
    if (complete) {
      completeRuleObservations = add(completeRuleObservations, 1);
    }
  }

  /** Length-prefixed fields avoid delimiter collisions without retaining native scalar objects. */
  private boolean signature(long actions, String... fields) {
    int characters = 0;
    for (String field : fields) {
      if (field == null || field.length() > MAX_FIELD_CHARACTERS) {
        truncatedSignatures = add(truncatedSignatures, 1);
        return false;
      }
      characters += field.length() + 4;
    }
    if (characters > MAX_SIGNATURE_CHARACTERS) {
      truncatedSignatures = add(truncatedSignatures, 1);
      return false;
    }
    var text = new StringBuilder(characters);
    for (String field : fields) {
      text.append(field.length()).append(':').append(field);
    }
    String key = text.toString();
    var entries = Objects.requireNonNull(signatures);
    long[] totals = entries.get(key);
    if (totals == null) {
      if (entries.size() == MAX_SIGNATURES) {
        truncatedSignatures = add(truncatedSignatures, 1);
        return false;
      }
      totals = new long[2];
      entries.put(key, totals);
    }
    totals[0] = add(totals[0], 1);
    totals[1] = add(totals[1], actions);
    return true;
  }

  private long add(long count, long increment) {
    if (increment > Long.MAX_VALUE - count) {
      overflow = true;
      return Long.MAX_VALUE;
    }
    return count + increment;
  }

  record Snapshot(
      long completedResults,
      long observations,
      long ruleObservations,
      long completeRuleObservations,
      long providerEntries,
      long inspectedProviders,
      long omittedProviders,
      long unknownKeys,
      long uninspectedValues,
      long invalidNativeValues,
      long truncatedSignatures,
      long budgetSkipped,
      int signatures,
      boolean overflow,
      boolean closed) {}

  synchronized Snapshot snapshot() {
    return new Snapshot(
        completedResults,
        observations,
        ruleObservations,
        completeRuleObservations,
        providerEntries,
        inspectedProviders,
        omittedProviders,
        unknownKeys,
        uninspectedValues,
        invalidNativeValues,
        truncatedSignatures,
        budgetSkipped,
        signatures == null ? 0 : signatures.size(),
        overflow,
        closed);
  }

  /** Close only after evaluation workers quiesce. External reporting runs outside the monitor. */
  @Override
  public void close() {
    Map<String, long[]> captured;
    Snapshot summary;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      summary = snapshot();
      captured = signatures;
      signatures = null;
    }
    try {
      if (captured != null) {
        for (var entry : captured.entrySet()) {
          reporter.handle(
              Event.info(
                  PREFIX
                      + "{\"type\":\"signature\",\"signature\":"
                      + quote(entry.getKey())
                      + ",\"observations\":"
                      + entry.getValue()[0]
                      + ",\"actions\":"
                      + entry.getValue()[1]
                      + "}"));
        }
      }
      reporter.handle(
          Event.info(
              PREFIX
                  + "{\"type\":\"summary\",\"counters\":"
                  + quote(summary.toString())
                  + ",\"reservation_bytes\":"
                  + (reservation == null ? 0 : WORKSPACE_BYTES)
                  + "}"));
    } finally {
      if (captured != null) {
        captured.clear();
      }
      if (reservation != null) {
        reservation.close();
      }
    }
  }

  private static String quote(String text) {
    var result = new StringBuilder(text.length() + 2).append('"');
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '"' || c == '\\') {
        result.append('\\').append(c);
      } else if (c < 32 || Character.isSurrogate(c)) {
        result.append("\\u");
        for (int shift = 12; shift >= 0; shift -= 4) {
          result.append("0123456789abcdef".charAt((c >>> shift) & 15));
        }
      } else {
        result.append(c);
      }
    }
    return result.append('"').toString();
  }
}
