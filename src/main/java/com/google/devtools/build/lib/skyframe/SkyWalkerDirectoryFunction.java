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
package com.google.devtools.build.lib.skyframe;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionException;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import javax.annotation.Nullable;

/** Discovers one directory without waiting for unrelated in-flight build drivers. */
final class SkyWalkerDirectoryFunction implements SkyFunction {
  static final SkyFunctionName NAME = SkyFunctionName.createHermetic("SKYWALKER_DIRECTORY");

  record Key(RootedPath path) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return NAME;
    }

    @Override
    public boolean valueIsShareable() {
      return false;
    }
  }

  record Value(boolean packageExists, ImmutableList<RootedPath> children) implements SkyValue {}

  private final ProcessPackageDirectory processor;

  SkyWalkerDirectoryFunction(BlazeDirectories directories) {
    processor = new ProcessPackageDirectory(directories, (repo, path, ignored) -> new Key(path));
  }

  @Override
  @Nullable
  public SkyValue compute(SkyKey skyKey, Environment env)
      throws SkyFunctionException, InterruptedException {
    Key key = (Key) skyKey;
    IgnoredSubdirectoriesValue ignored =
        (IgnoredSubdirectoriesValue) env.getValue(IgnoredSubdirectoriesValue.key());
    if (ignored == null) {
      return null;
    }
    if (ignored
        .asIgnoredSubdirectories()
        .matchingEntryForTraversal(key.path().getRootRelativePath())) {
      return new Value(false, ImmutableList.of());
    }
    ProcessPackageDirectoryResult directory =
        processor.getPackageExistenceAndSubdirDeps(
            key.path(), RepositoryName.MAIN, ignored.asIgnoredSubdirectories(), env);
    if (directory == null) {
      return null;
    }
    ImmutableList.Builder<RootedPath> children = ImmutableList.builder();
    for (SkyKey child : directory.getChildDeps()) {
      children.add(((Key) child).path());
    }
    return new Value(directory.packageExists(), children.build());
  }
}
