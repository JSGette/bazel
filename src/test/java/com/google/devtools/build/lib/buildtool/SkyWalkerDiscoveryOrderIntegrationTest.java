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
import com.google.devtools.build.lib.actions.ActionCompletionEvent;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.skyframe.SkyWalkerRequest.ProgressEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Seeded, actual native builds; each invocation gets a new discovery/action causal latch. */
@RunWith(JUnit4.class)
public final class SkyWalkerDiscoveryOrderIntegrationTest extends BuildIntegrationTestCase {
  private record Gate(
      String firstLabel,
      String lastDirectory,
      CountDownLatch firstActionCompleted,
      List<Boolean> observations) {}

  @Test
  public void oneHundredSeededDirectoryOrdersExecuteBeforeDiscoveryEnds() throws Exception {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--noenforce_project_configs");
    AtomicReference<Gate> current = new AtomicReference<>();
    runtimeWrapper.registerSubscriber(
        new Object() {
          @Subscribe
          public void action(ActionCompletionEvent event) {
            Gate gate = current.get();
            if (gate != null
                && event.getAction().getOwner() != null
                && event.getAction().getOwner().getLabel() != null
                && event.getAction().getOwner().getLabel().toString().equals(gate.firstLabel())
                && event.getOutputMetadataStore() != null) {
              gate.firstActionCompleted().countDown();
            }
          }

          @Subscribe
          public void discovery(ProgressEvent event) throws InterruptedException {
            Gate gate = current.get();
            if (gate != null
                && event.event().equals("before_directory")
                && event.subject().equals(gate.lastDirectory())) {
              gate.observations().add(gate.firstActionCompleted().await(10, TimeUnit.SECONDS));
            }
          }
        });

    for (int seed = 0; seed < 100; seed++) {
      Random random = new Random(seed);
      String root = "seeded/s" + seed;
      List<String> packages = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        packages.add(root + "/p" + random.nextInt(65536) + "_" + i);
      }
      Collections.shuffle(packages, random);
      // Creation order and lexical traversal order differ across seeds; no root BUILD is needed.
      for (String pkg : packages) {
        write(
            pkg + "/BUILD", "genrule(name='out', outs=['out.txt'], cmd='echo " + seed + " > $@')");
      }
      Collections.sort(packages);
      Gate gate =
          new Gate(
              "//" + packages.get(0) + ":out",
              packages.get(2),
              new CountDownLatch(1),
              new CopyOnWriteArrayList<>());
      current.set(gate);

      buildTarget("//" + root + "/...");

      assertThat(gate.observations()).containsExactly(true);
      assertThat(
              Iterables.getOnlyElement(getArtifacts("//" + packages.get(2) + ":out"))
                  .getPath()
                  .isFile())
          .isTrue();
      current.set(null);
    }
  }
}
