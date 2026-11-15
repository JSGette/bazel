// Copyright 2026 The Bazel Authors. All rights reserved.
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

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import javax.annotation.Nullable;

/**
 * A logically completed value whose immutable payload may reside outside the Java heap.
 *
 * <p>The native dependency graph remains the authority for invalidation. A reference is not an
 * independently valid semantic cache hit. SkyFunctions must resolve references through their
 * environment so that I/O waits suspend evaluation and resident leases cover the parent
 * computation, including its missing-dependency restarts, until commit/reset or evaluation exit.
 */
public interface SkyValueReference extends SkyValue {
  /**
   * One consumer's independent read-pin lifetime. Readiness carries no decoded payload. Closing
   * fences new reads immediately and never blocks a worker; its future completes only after the pin
   * is actually retired. Existing leases remain valid until closed. Implementations retain
   * unfinished or failed cleanup independently of this Java object's reachability, and repeated
   * close calls retry failure without releasing another generation's ownership. Backend cleanup
   * fences must report retained asynchronous failures even if the consumer drops the close future
   * and a later retry succeeds.
   */
  interface ReadScope {
    @Nullable
    Lease acquireResident();

    ListenableFuture<Void> requestResident();

    ListenableFuture<Void> closeAsync();
  }

  /** Pure capability check; false preserves the borrowed path without allocating scope state. */
  default boolean usesReadScopes() {
    return false;
  }

  /**
   * An immutable backend certificate for one exact stored read generation. Equality must include
   * the owning authority and its complete incarnation/generation/payload binding. It must never
   * substitute semantic key equality or decoded value equality for native object identity.
   *
   * <p>Equal certificates permit one consumer to reuse its already owned scope across replacement
   * reference wrappers. They do not permit sharing ownership between independent consumers. Backend
   * admission must account for a retained certificate as part of the scope's structural ownership.
   */
  interface ReadScopeIdentity {}

  /**
   * Pure, nonallocating optional certificate lookup; null preserves reference-identity semantics.
   * Only scoped references may opt in. The immutable certificate and its equals/hashCode must not
   * perform I/O, access decoded payloads, call external callbacks, or acquire backend locks.
   */
  @Nullable
  default ReadScopeIdentity readScopeIdentity() {
    return null;
  }

  /**
   * Opens a nonblocking, independently owned read session, or null for existing borrowed-handle
   * semantics. Callers must retain a returned scope even before its first decoded lease exists. A
   * failed call must retain or retire any partial acquisition internally. Implementations whose
   * {@link #usesReadScopes} returns true must return a non-null scope.
   */
  @Nullable
  default ReadScope openReadScope() {
    return null;
  }

  /** Observational state only; it does not identify a distinct persisted page or decoded value. */
  enum Residency {
    UNKNOWN,
    RESIDENT,
    NONRESIDENT,
    UNAVAILABLE
  }

  /**
   * Pure, non-I/O observation for diagnostics. Must not acquire a lease, clear a readiness handoff,
   * schedule work, or expose the payload. The observation may immediately become stale.
   */
  default Residency residencyForDiagnostics() {
    return Residency.UNKNOWN;
  }

  /** A pin on one decoded generation. Closing a lease must be idempotent. */
  interface Lease extends AutoCloseable {
    SkyValue value();

    @Override
    void close();
  }

  /** Returns a pin immediately, or null if hydration is required; never performs I/O. */
  @Nullable
  Lease acquireResident();

  /**
   * Starts or joins hydration. The future carries readiness only, not the decoded value, and
   * cancellation of this view must not cancel I/O needed by another reader.
   */
  ListenableFuture<Void> requestResident();

  /** Acknowledges publication into the native graph; this does not persist the graph's edges. */
  void graphPublished(SkyKey key, Version version);

  /**
   * Interruptible command-side handoff retaining both the decoded lease and its read scope. The
   * caller must close the returned lease only after discarding every escaped object reachable from
   * its value. SkyFunction activations must use asynchronous dependency reads instead.
   */
  default Lease acquireBlocking() throws InterruptedException {
    return SkyValueReadScopes.acquire(this, "direct reference");
  }

  /**
   * Compatibility path for synchronous graph inspection, outside a SkyFunction activation.
   *
   * <p>The returned immutable object is owned by the caller. The caller's retention is not covered
   * by the reference's resident-byte accounting. Native dependency reads use the async path
   * instead. For scoped references this closes the decoded lease and waits up to 30 seconds for
   * actual read-pin retirement before returning. Failed reads start cleanup without waiting behind
   * a failed decoded-lease close; the backend keeps ownership and reports unfinished cleanup.
   */
  default SkyValue readBlocking() {
    ReadScope scope = SkyValueReadScopes.open(this);
    Throwable failure = null;
    try {
      while (true) {
        Lease lease = scope == null ? acquireResident() : scope.acquireResident();
        if (lease != null) {
          try (lease) {
            return lease.value();
          }
        }
        try {
          Uninterruptibles.getUninterruptibly(
              scope == null ? requestResident() : scope.requestResident());
        } catch (ExecutionException e) {
          throw new UnavailableException("Cannot restore a retained Skyframe value", e.getCause());
        } catch (CancellationException e) {
          throw new UnavailableException("Restoring a retained Skyframe value was cancelled", e);
        }
      }
    } catch (RuntimeException | Error e) {
      failure = e;
      throw e;
    } finally {
      if (scope != null) {
        SkyValueReadScopes.close(scope, failure, failure == null);
      }
    }
  }

  /**
   * A retained result could not be restored. Callers must never turn this into a false cache hit.
   */
  final class UnavailableException extends RuntimeException {
    public UnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Checked failure propagated through native evaluation when a retained result cannot be read. */
  final class ReadFailureException extends IOException {
    public ReadFailureException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
