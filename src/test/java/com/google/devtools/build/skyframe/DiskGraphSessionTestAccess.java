// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import java.util.concurrent.atomic.AtomicInteger;

/** Test-only access to the native graph's package-private physical-close fault boundary. */
public final class DiskGraphSessionTestAccess {
  private DiskGraphSessionTestAccess() {}

  public static AtomicInteger failFirstPhysicalClose(DiskBackedProcessableGraph graph) {
    return failPhysicalCloses(graph, 1);
  }

  public static AtomicInteger failPhysicalCloses(DiskBackedProcessableGraph graph, int failures) {
    var attempts = new AtomicInteger();
    graph.setCloseHookForTesting(
        point -> {
          if (point == DiskBackedProcessableGraph.ClosePoint.BEFORE_CONNECTION_CLOSE
              && attempts.incrementAndGet() <= failures) {
            throw new IllegalStateException("injected close failure");
          }
        });
    return attempts;
  }
}
