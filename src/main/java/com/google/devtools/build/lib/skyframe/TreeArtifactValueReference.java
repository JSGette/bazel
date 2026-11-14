// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * A native ARTIFACT projection of the canonical completed action reference, never a second page.
 */
final class TreeArtifactValueReference implements SkyValueReference {
  private final SkyValueReference actionReference;
  // This is the existing graph key, not a decoded payload or a captured map lookup closure.
  private final TreeArtifact artifact;

  TreeArtifactValueReference(SkyValueReference actionReference, TreeArtifact artifact) {
    this.actionReference = Objects.requireNonNull(actionReference);
    this.artifact = Objects.requireNonNull(artifact);
  }

  @Override
  public boolean usesReadScopes() {
    return actionReference.usesReadScopes();
  }

  @Override
  @Nullable
  public ReadScope openReadScope() {
    ReadScope parent = actionReference.openReadScope();
    if (parent == null) {
      return null;
    }
    return new ReadScope() {
      @Override
      @Nullable
      public Lease acquireResident() {
        Lease lease = parent.acquireResident();
        return lease == null ? null : new TreeLease(lease, artifact);
      }

      @Override
      public ListenableFuture<Void> requestResident() {
        return parent.requestResident();
      }

      @Override
      public ListenableFuture<Void> closeAsync() {
        return parent.closeAsync();
      }
    };
  }

  @Override
  public Residency residencyForDiagnostics() {
    return actionReference.residencyForDiagnostics();
  }

  @Override
  @Nullable
  public Lease acquireResident() {
    Lease actionLease = actionReference.acquireResident();
    return actionLease == null ? null : new TreeLease(actionLease, artifact);
  }

  @Override
  public ListenableFuture<Void> requestResident() {
    // The same action handle coalesces action and tree readers, including multiple output trees.
    return actionReference.requestResident();
  }

  @Override
  public SkyValue readBlocking() {
    // Preserve the parent's compatibility-read accounting. The inherited implementation would
    // hydrate through requestResident directly and hide cold ARTIFACT reads from that counter.
    // As with every legacy readBlocking caller, the returned alias is outside resident accounting.
    return selectTree(actionReference.readBlocking(), artifact);
  }

  private static TreeArtifactValue selectTree(SkyValue value, TreeArtifact artifact) {
    if (value instanceof ActionExecutionValue actionValue) {
      TreeArtifactValue tree = actionValue.getTreeArtifactValue(artifact);
      if (tree != null) {
        return tree;
      }
    }
    throw new UnavailableException(
        "Cannot restore a tree artifact from its retained action value: " + artifact,
        new IllegalStateException("Retained action value is missing the projected tree"));
  }

  @Override
  public void graphPublished(SkyKey key, Version version) {
    if (!artifact.equals(key)) {
      throw new IllegalArgumentException(
          "Tree projection published under a different artifact key");
    }
    // The generating ACTION_EXECUTION node owns the parent's acknowledgement. Forwarding an
    // ARTIFACT key here would incorrectly alter that ownership. Publication itself holds a lease.
  }

  @Override
  public boolean equals(Object other) {
    return this == other
        || (other instanceof TreeArtifactValueReference that
            && actionReference == that.actionReference
            && artifact.equals(that.artifact));
  }

  @Override
  public int hashCode() {
    // Equal output contents across different parent generations are deliberately not inferred.
    return 31 * System.identityHashCode(actionReference) + artifact.hashCode();
  }

  private static final class TreeLease implements Lease {
    @Nullable private Lease actionLease;
    private final TreeArtifact artifact;

    TreeLease(Lease actionLease, TreeArtifact artifact) {
      this.actionLease = actionLease;
      this.artifact = artifact;
    }

    @Override
    public SkyValue value() {
      return selectTree(
          Objects.requireNonNull(actionLease, "tree lease is closed").value(), artifact);
    }

    @Override
    public void close() {
      Lease owned = actionLease;
      if (owned != null) {
        owned.close();
        actionLease = null;
      }
    }
  }
}
