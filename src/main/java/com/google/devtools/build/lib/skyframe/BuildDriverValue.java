// Copyright 2021 The Bazel Authors. All rights reserved.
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

import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.util.Objects;
import javax.annotation.Nullable;

/** The result of evaluating a {@link BuildDriverKey}. */
public class BuildDriverValue implements SkyValue {
  private final SkyValue wrappedSkyValue;
  @Nullable private final ConfiguredTargetKey configuredTargetKey;
  private final boolean skipped;

  BuildDriverValue(SkyValue wrappedSkyValue, boolean skipped) {
    this.wrappedSkyValue = wrappedSkyValue;
    this.configuredTargetKey =
        wrappedSkyValue instanceof ConfiguredTargetValue value
            ? ConfiguredTargetKey.fromConfiguredTarget(
                Objects.requireNonNull(value.getConfiguredTarget()))
            : null;
    this.skipped = skipped;
  }

  /** Captures the exact already-leased dependency and a payload-free worker event projection. */
  BuildDriverValue(
      ConfiguredTargetValue resolved, @Nullable SkyValueReference reference, boolean skipped) {
    this.wrappedSkyValue = reference == null ? resolved : reference;
    this.configuredTargetKey =
        ConfiguredTargetKey.fromConfiguredTarget(
            Objects.requireNonNull(resolved.getConfiguredTarget()));
    this.skipped = skipped;
  }

  /** Borrowed-value access only. Evaluator callbacks must never hydrate a retained dependency. */
  public SkyValue getWrappedSkyValue() {
    if (wrappedSkyValue instanceof SkyValueReference) {
      throw new IllegalStateException("Retained build-driver value requires a coordinator read");
    }
    return wrappedSkyValue;
  }

  /**
   * The canonical returned target identity, including transitions, without touching its payload.
   */
  public ConfiguredTargetKey getConfiguredTargetKey() {
    return Objects.requireNonNull(configuredTargetKey, "Build driver does not wrap a target");
  }

  /**
   * Synchronous command-result handoff after evaluator workers quiesce. Retained values use the
   * reference's read scope and decoded lease; native result collections own any returned objects.
   * This does not bound the existing eager final-result collections.
   */
  public SkyValue readWrappedValueForResult() {
    return wrappedSkyValue instanceof SkyValueReference reference
        ? reference.readBlocking()
        : wrappedSkyValue;
  }

  /** Exact-generation ownership for result objects that outlive the coordinator's read. */
  public SkyValueReference.Lease acquireWrappedValueForResult() throws InterruptedException {
    if (wrappedSkyValue instanceof SkyValueReference reference) {
      return reference.acquireBlocking();
    }
    SkyValue value = wrappedSkyValue;
    return new SkyValueReference.Lease() {
      private boolean closed;

      @Override
      public SkyValue value() {
        if (closed) {
          throw new IllegalStateException("Build-driver result lease is closed");
        }
        return value;
      }

      @Override
      public void close() {
        closed = true;
      }
    };
  }

  public boolean isSkipped() {
    return skipped;
  }
}
