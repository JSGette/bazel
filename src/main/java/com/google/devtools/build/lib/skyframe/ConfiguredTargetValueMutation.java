// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.skywalker.MutableGenerationRegistry.MutationAccess;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;

/**
 * Opt-in exact-generation mutation boundary for fresh, privately decoded native wrappers.
 *
 * <p>The registry adapter binds before publication and uses apply for physical clears. Native clear
 * and getter callbacks drop the native monitor before entering the registry; the physical bypass
 * takes the opposite path only (cell then native monitor). Each wrapper and all reachable escaped
 * targets/providers still require a live scope or Escape. The capability is not ownership, and
 * guarded wrapper getters cannot track escaped inner objects. Actions remain available after ALL,
 * as in the native clear contract.
 *
 * <p>This does not attach original producer values, enable a pager, or support remote wrappers.
 */
public final class ConfiguredTargetValueMutation {
  private ConfiguredTargetValueMutation() {}

  public static void bind(ConfiguredTargetValue value, MutationAccess access) {
    nativeValue(value).bindMutation(access);
  }

  /** Only the exact bound capability may bypass callbacks; this method never invokes it. */
  public static void apply(ConfiguredTargetValue value, MutationAccess access, ClearState state) {
    nativeValue(value).applyMutation(access, state);
  }

  private static AbstractConfiguredTargetValue<?> nativeValue(ConfiguredTargetValue value) {
    if (!(value instanceof AbstractConfiguredTargetValue<?> nativeValue)) {
      throw new IllegalArgumentException(
          "Only local native configured-target wrappers are supported");
    }
    return nativeValue;
  }
}
