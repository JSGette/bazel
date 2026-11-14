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
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.Iterables;
import com.google.common.eventbus.Subscribe;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.skyframe.BuildDriverKey;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import com.google.devtools.build.lib.vfs.PathFragment;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Diagnostic structural evidence, not a heap benchmark or a bounded-memory acceptance test. */
@RunWith(JUnit4.class)
public final class SkyWalkerGraphRetentionIntegrationTest extends BuildIntegrationTestCase {
  private static final class AdmissionCounter {
    private int active;
    private int highWater;

    @Subscribe
    public synchronized void progress(ProgressEvent event) {
      if (event.event().equals("target_admitted")) {
        highWater = Math.max(highWater, ++active);
      } else if (event.event().equals("target_completed")) {
        active--;
      }
    }

    synchronized void reset() {
      active = 0;
      highWater = 0;
    }
  }

  @Test
  public void boundedAdmissionStillRetainsCompletedGraphNodesAndEdges() throws Exception {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=8",
        "--noenforce_project_configs");
    AdmissionCounter counter = new AdmissionCounter();
    runtimeWrapper.registerSubscriber(counter);
    for (int count : new int[] {64, 256, 1024}) {
      String prefix = "retained/n" + count;
      PathFragment scope = PathFragment.create(prefix);
      for (int leaf = 0; leaf < count; leaf++) {
        // Fixed depth five and maximum fanout four, with one independent filegroup per leaf.
        StringBuilder pkg = new StringBuilder(prefix);
        for (int shift = 8; shift >= 0; shift -= 2) {
          pkg.append("/d").append((leaf >> shift) & 3);
        }
        write(pkg + "/input.txt", "leaf " + leaf);
        write(pkg + "/BUILD", "filegroup(name='root', srcs=['input.txt'])");
      }
      counter.reset();
      buildTarget("//" + prefix + "/...");

      long allDone = 0;
      long allEdges = 0;
      long packages = 0;
      long configuredTargets = 0;
      long drivers = 0;
      long fixtureEdges = 0;
      long requestEdges = 0;
      // This full graph walk is diagnostic work after the command, never part of admission.
      for (var entry :
          getSkyframeExecutor().getEvaluator().getInMemoryGraph().getAllNodeEntries()) {
        if (!entry.isDone()) {
          continue;
        }
        allDone++;
        long edges = Iterables.size(entry.getDirectDeps());
        allEdges += edges;
        var key = entry.getKey();
        boolean inFixture = false;
        if (key instanceof PackageIdentifier id && id.getPackageFragment().startsWith(scope)) {
          packages++;
          inFixture = true;
        } else if (key instanceof ConfiguredTargetKey target
            && target.getLabel().getPackageFragment().startsWith(scope)) {
          configuredTargets++;
          inFixture = true;
        } else if (key instanceof BuildDriverKey driver
            && driver.getActionLookupKey().getLabel().getPackageFragment().startsWith(scope)) {
          drivers++;
          inFixture = true;
        } else if (key instanceof SkyWalkerRequest request
            && request.requestedCountForTesting() == count) {
          requestEdges += edges;
        }
        if (inFixture) {
          fixtureEdges += edges;
        }
      }
      assertThat(counter.active).isEqualTo(0);
      assertThat(counter.highWater).isAtMost(8);
      assertThat(packages).isEqualTo(count);
      assertThat(configuredTargets).isAtLeast(count);
      assertThat(drivers).isEqualTo(count);
      assertThat(fixtureEdges).isAtLeast(count * 2L);
      System.out.printf(
          "SKYWALKER_RETENTION {\"roots\":%d,\"target_window\":8,\"active_high_water\":%d,"
              + "\"total_done_nodes\":%d,\"total_direct_edges\":%d,\"fixture_packages\":%d,"
              + "\"fixture_configured_targets\":%d,\"fixture_build_drivers\":%d,"
              + "\"fixture_direct_edges\":%d,\"request_direct_edges\":%d}%n",
          count,
          counter.highWater,
          allDone,
          allEdges,
          packages,
          configuredTargets,
          drivers,
          fixtureEdges,
          requestEdges);
    }
  }
}
