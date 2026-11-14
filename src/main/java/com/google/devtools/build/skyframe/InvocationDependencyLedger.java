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
import java.io.IOException;
import java.util.UUID;
import javax.annotation.Nullable;

/**
 * Exact, durable progress receipts for one invocation, not a semantic dependency certificate/cache.
 *
 * <p>Implementations must reject session reuse, preserve exact key identity (including collision
 * checks), perform I/O asynchronously, and complete {@link #record} only after the receipt is
 * durable. A receipt authorizes skipping that completion within this invocation only. It says
 * nothing about source validity, payload recovery, another invocation, or crash recovery of the
 * evaluator graph. Grouped commits are allowed.
 */
public interface InvocationDependencyLedger {
  /** Claims a fresh, empty session exactly once. This is an in-memory ownership check, not I/O. */
  void claim(UUID invocationId);

  ListenableFuture<Boolean> contains(SkyKey key);

  ListenableFuture<Void> record(SkyKey key);

  /** Required invocation progress cannot continue; abort only after native evaluation quiesces. */
  final class Failure extends SkyFunctionException {
    public Failure(String message, @Nullable Throwable cause) {
      super(new IOException(message, cause), Transience.PERSISTENT);
    }
  }
}
