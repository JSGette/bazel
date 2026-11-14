// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.Uninterruptibles;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.annotation.Nullable;

/** Read-scope ownership for compatibility consumers outside a SkyFunction activation. */
final class SkyValueReadScopes {
  private SkyValueReadScopes() {}

  @Nullable
  static SkyValueReference.ReadScope open(SkyValueReference reference) {
    return reference.usesReadScopes() ? Objects.requireNonNull(reference.openReadScope()) : null;
  }

  /**
   * Starts retirement without cancelling its backend-owned work. Successful synchronous reads wait
   * for actual cleanup; failed/interrupted reads and leased handoffs only observe already-terminal
   * failures. Their graph/backend retains unfinished cleanup and reports it at its cleanup fence.
   */
  static void close(SkyValueReference.ReadScope scope, @Nullable Throwable primary, boolean await) {
    try {
      var cleanup = Objects.requireNonNull(scope.closeAsync());
      try {
        if (await) {
          Uninterruptibles.getUninterruptibly(cleanup, 30, TimeUnit.SECONDS);
        } else if (cleanup.isDone()) {
          Futures.getDone(cleanup);
        }
      } catch (ExecutionException e) {
        throw new SkyValueReference.UnavailableException(
            "Cannot retire retained value read", e.getCause());
      } catch (CancellationException | TimeoutException e) {
        throw new SkyValueReference.UnavailableException(
            "Retained value read cleanup is incomplete", e);
      }
    } catch (RuntimeException | Error cleanupFailure) {
      if (primary == null) {
        throw cleanupFailure;
      }
      if (primary != cleanupFailure) {
        primary.addSuppressed(cleanupFailure);
      }
    }
  }

  static SkyValueReference.Lease own(
      SkyValueReference.Lease lease, SkyValueReference.ReadScope scope) {
    return new SkyValueReference.Lease() {
      @Override
      public SkyValue value() {
        return lease.value();
      }

      @Override
      public void close() {
        Throwable failure = null;
        try {
          // Keep the exact delegate for a retry if its close fails. Backend scope ownership also
          // retains any failed delegate when the compatibility caller drops this wrapper.
          lease.close();
        } catch (RuntimeException | Error e) {
          failure = e;
          throw e;
        } finally {
          SkyValueReadScopes.close(scope, failure, false);
        }
      }
    };
  }
}
