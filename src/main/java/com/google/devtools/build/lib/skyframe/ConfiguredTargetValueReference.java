// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * A configured-target delegation node sharing its dependency's payload generation.
 *
 * <p>The native dependency edge remains authoritative. This wrapper retains neither a decoded
 * configured target nor a table of aliases. It does not own or close the dependency reference, and
 * does not acknowledge its publication under another key. Disk graphs must explicitly support an
 * alias descriptor before accepting this wrapper; the action-only adapter rejects it.
 */
final class ConfiguredTargetValueReference implements SkyValueReference {
  private final ConfiguredTargetKey alias;
  private final ConfiguredTargetKey delegate;
  private final SkyValueReference reference;

  ConfiguredTargetValueReference(
      ConfiguredTargetKey alias, ConfiguredTargetKey delegate, SkyValueReference reference) {
    this.alias = Objects.requireNonNull(alias);
    this.delegate = Objects.requireNonNull(delegate);
    this.reference = Objects.requireNonNull(reference);
    if (alias.equals(delegate)) {
      throw new IllegalArgumentException("Configured-target alias must have a different key");
    }
  }

  @Override
  public boolean usesReadScopes() {
    return reference.usesReadScopes();
  }

  @Override
  @Nullable
  public ReadScope openReadScope() {
    return reference.openReadScope();
  }

  @Override
  public Residency residencyForDiagnostics() {
    return reference.residencyForDiagnostics();
  }

  @Override
  @Nullable
  public Lease acquireResident() {
    // The caller receives the parent's actual lease, including its retryable close ownership.
    return reference.acquireResident();
  }

  @Override
  public ListenableFuture<Void> requestResident() {
    return reference.requestResident();
  }

  @Override
  public SkyValue readBlocking() {
    // Preserve the canonical handle's compatibility-read diagnostics.
    return reference.readBlocking();
  }

  @Override
  public void graphPublished(SkyKey key, Version version) {
    if (!alias.equals(key)) {
      throw new IllegalArgumentException("Configured-target alias published under a different key");
    }
    Objects.requireNonNull(version);
    // The canonical node alone acknowledges the physical payload. The evaluator holds a resident
    // lease through this alias's native publication, so no separate eviction acknowledgement
    // exists.
  }

  @Override
  public boolean equals(Object other) {
    return this == other
        || (other instanceof ConfiguredTargetValueReference that
            && alias.equals(that.alias)
            && delegate.equals(that.delegate)
            && reference == that.reference);
  }

  @Override
  public int hashCode() {
    return 31 * (31 * alias.hashCode() + delegate.hashCode()) + System.identityHashCode(reference);
  }
}
