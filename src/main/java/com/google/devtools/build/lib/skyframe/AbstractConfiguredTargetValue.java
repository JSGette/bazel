// Copyright 2024 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.skyframe;

import com.google.common.base.Preconditions;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.skywalker.MutableGenerationRegistry.MutationAccess;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import javax.annotation.Nullable;

/** Common base class for configured target values for rules and non-rules. */
abstract class AbstractConfiguredTargetValue<T extends ConfiguredTarget>
    implements ConfiguredTargetValue {
  // This variable is non-final because it may be clear()ed to save memory. It is null only after
  // clear(true) is called.
  @Nullable private T configuredTarget;

  // May be null after clearing; because transitive packages are not tracked; or after
  // deserialization.
  @Nullable private transient NestedSet<Package.Metadata> transitivePackages;

  // Attachment happens before exposure. There is no observer allocation or registry per value.
  @Nullable private volatile MutationAccess mutationAccess;
  private ClearState clearState = ClearState.NONE;

  AbstractConfiguredTargetValue(
      T configuredTarget, @Nullable NestedSet<Package.Metadata> transitivePackages) {
    this.configuredTarget = Preconditions.checkNotNull(configuredTarget);
    this.transitivePackages = transitivePackages;
  }

  @Nullable // May be null after clearing.
  @Override
  public T getConfiguredTarget() {
    MutationAccess access = mutationAccess;
    if (access != null) {
      checkCallbackLockOrder();
      access.checkReadable(); // Never enter the registry while holding this native monitor.
      synchronized (this) {
        return configuredTarget;
      }
    }
    return configuredTarget;
  }

  @Nullable
  @Override
  public NestedSet<Package.Metadata> getTransitivePackages() {
    MutationAccess access = mutationAccess;
    if (access != null) {
      checkCallbackLockOrder();
      access.checkReadable();
      synchronized (this) {
        return transitivePackages;
      }
    }
    return transitivePackages;
  }

  @Override
  public boolean isCleared() {
    MutationAccess access = mutationAccess;
    if (access != null) {
      checkCallbackLockOrder();
      access.checkReadable();
      synchronized (this) {
        return configuredTarget == null;
      }
    }
    return this.configuredTarget == null;
  }

  @Override
  public void clear(boolean clearEverything) {
    MutationAccess access;
    synchronized (this) {
      access = mutationAccess;
      if (access == null) {
        clearFields(clearEverything ? ClearState.ALL : ClearState.PACKAGES);
        return;
      }
    }
    checkCallbackLockOrder();
    access.clear(clearEverything ? ClearState.ALL : ClearState.PACKAGES);
  }

  private void checkCallbackLockOrder() {
    Preconditions.checkState(
        !Thread.holdsLock(this), "Native generation callback cannot hold the value monitor");
  }

  final synchronized void bindMutation(MutationAccess access) {
    Preconditions.checkNotNull(access);
    if (mutationAccess == access) {
      return;
    }
    Preconditions.checkState(mutationAccess == null, "Native value already has a generation");
    // This hook covers fresh private decodes. Original publication needs its own atomic handoff.
    Preconditions.checkState(clearState == ClearState.NONE, "Native value cleared before binding");
    mutationAccess = access;
  }

  final synchronized void applyMutation(MutationAccess access, ClearState state) {
    Preconditions.checkNotNull(access);
    Preconditions.checkNotNull(state);
    Preconditions.checkState(mutationAccess == access, "Native mutation capability differs");
    clearFields(state);
  }

  private void clearFields(ClearState requested) {
    if (requested == ClearState.NONE) {
      return;
    }
    if (requested == ClearState.ALL) {
      this.configuredTarget = null;
      clearState = ClearState.ALL;
    } else if (clearState == ClearState.NONE) {
      clearState = ClearState.PACKAGES;
    }
    this.transitivePackages = null;
  }
}
