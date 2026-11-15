// Copyright 2023 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.skyframe;

import java.util.Collection;
import javax.annotation.Nullable;

/**
 * A {@link NodeEntry} that is stored in memory.
 *
 * <p>Supports several {@link NodeEntry} methods without throwing {@link InterruptedException}.
 */
public interface InMemoryNodeEntry extends NodeEntry {

  /** Returns the {@link SkyKey} associated with this node. */
  SkyKey getKey();

  /** Whether this node stores edges (deps and rdeps). */
  boolean keepsEdges();

  @Override
  default boolean retainsReverseDepsAfterDone() {
    return keepsEdges();
  }

  /** Metadata used to decide whether an unchanged dirty node can survive dirty-node GC. */
  record ChangePruningMetadata(Iterable<SkyKey> lastBuildDeps, Version lastEvaluatedVersion) {}

  /**
   * Returns last-build dependency/version metadata if this node may be kept by change pruning, or
   * null otherwise. Every dependency must still exist and have changed no later than the returned
   * last-evaluated version. This query must not resolve a retained value or hydrate its payload.
   *
   * <p>The default opts out, preserving the behavior of non-incremental entries. Implementations
   * that support incremental dirty-node pruning return a consistent snapshot of both fields.
   */
  @Nullable
  default ChangePruningMetadata getChangePruningMetadata() {
    return null;
  }

  /**
   * Returns the compressed {@link GroupedDeps} of direct deps. Can only be called if this node
   * {@link #isDone} and {@link #keepsEdges}.
   */
  @GroupedDeps.Compressed
  Object getCompressedDirectDepsForDoneEntry();

  @Override // Remove InterruptedException.
  @Nullable
  SkyValue getValue();

  @Override // Remove InterruptedException.
  @Nullable
  SkyValue getValueMaybeWithMetadata();

  @Override // Remove InterruptedException.
  @Nullable
  SkyValue getValueMaybeWithMetadataNonBlocking();

  @Override // Remove InterruptedException.
  @Nullable
  SkyValue toValue();

  /**
   * Like {@link #toValue}, including the last build's value while dirty, but returns a stored
   * {@link SkyValueReference} without hydrating it. Metadata is unwrapped.
   */
  @Nullable
  SkyValue toValueNonBlocking();

  @Override // Remove InterruptedException.
  @Nullable
  ErrorInfo getErrorInfo();

  @Override // Remove InterruptedException.
  Iterable<SkyKey> getDirectDeps();

  @Override // Remove InterruptedException.
  boolean hasAtLeastOneDep();

  @Override // Remove InterruptedException.
  void removeReverseDep(SkyKey reverseDep);

  @Override // Remove InterruptedException.
  Collection<SkyKey> getReverseDepsForDoneEntry();

  @Override // Remove InterruptedException.
  DependencyState addReverseDepAndCheckIfDone(@Nullable SkyKey reverseDep);

  @Override // Remove InterruptedException.
  @Nullable
  MarkedDirtyResult markDirty(DirtyType dirtyType);

  /**
   * Atomically promotes this node from {@link DirtyType#DIRTY} to {@link DirtyType#CHANGE} if it is
   * in {@link LifecycleState#CHECK_DEPENDENCIES} and has not yet been scheduled for evaluation.
   *
   * <p>Does nothing if the node is not in {@link LifecycleState#CHECK_DEPENDENCIES} or if it has
   * already been scheduled for evaluation, in which case the evaluator may already be partway
   * through checking the node's dependencies.
   *
   * <p>The check and the promotion are executed atomically so that the node cannot be scheduled in
   * between.
   *
   * @return the lifecycle state observed before potentially marking this node changed
   */
  LifecycleState tryPromoteDirtyToChanged();
}
