// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool.buildevent;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.devtools.build.lib.cmdline.RepositoryMapping;

/** Label display context is available, independently of target discovery completing. */
public record MainRepoMappingReadyEvent(RepositoryMapping mapping) {
  public MainRepoMappingReadyEvent {
    checkNotNull(mapping);
  }
}
