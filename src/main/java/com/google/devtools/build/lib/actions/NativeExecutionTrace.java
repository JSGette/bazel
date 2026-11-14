// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.actions;

import com.google.devtools.build.skyframe.SkyKey;
import javax.annotation.Nullable;

/**
 * Optional native lifecycle observations. Implementations must not retain actions or graph keys.
 */
public interface NativeExecutionTrace extends ActionContext {
  enum Event {
    ROOT_DEMAND,
    DEPENDENCY_DEMAND,
    DEPENDENCY_REGISTRATION,
    COMPUTE_ATTEMPT,
    ACTION_BINDING,
    EXECUTION_OWNER_SELECTION,
    ACTION_CACHE_HIT,
    ACTION_CACHE_MISS,
    SPAWN_STRATEGY_ENTER,
    SPAWN_CACHE_HIT,
    RUNNER_DISPATCH,
    SANDBOX_HELPER_LAUNCH_BEGIN,
    SANDBOX_HELPER_LAUNCH_RETURN
  }

  void requested(@Nullable SkyKey parent, SkyKey child, boolean registration);

  void action(Event event, ActionLookupData key);

  void binding(ActionLookupData requested, ActionExecutionMetadata action);

  void executionOwner(ActionLookupData requested, ActionLookupData selectedOwner);

  void action(Event event, ActionExecutionMetadata action);

  void spawn(Event event, Spawn spawn, int spawnId, String runner);
}
