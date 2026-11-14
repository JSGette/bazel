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

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent.ThinTarget;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SkyWalkerRequestEventTest {
  @Test
  public void retainedCandidateHasOnlyThinMetadataAndNoOriginalTargetAlias() throws Exception {
    Target target = target("//p:t");
    SkyWalkerRequest request = request("//p:t");

    assertThat(record(request, target)).isTrue();
    Object candidate = candidates(request).getFirst();

    // Assert the retained schema rather than GC timing: no Target, Rule, Package, supplier, or
    // outer-instance field can hide the package graph behind this record or its thin snapshot.
    assertThat(candidate.getClass().isRecord()).isTrue();
    assertThat(
            Arrays.stream(candidate.getClass().getRecordComponents())
                .map(component -> component.getType())
                .toList())
        .containsExactly(ThinTarget.class, boolean.class, ImmutableList.class)
        .inOrder();
    ThinTarget thin = (ThinTarget) component(candidate, "target");
    assertThat(
            Arrays.stream(ThinTarget.class.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getType)
                .toList())
        .containsExactly(Label.class, String.class, String.class);
    assertThat(component(candidate, "positivePatterns")).isEqualTo(ImmutableList.of("//p:t"));
    assertThat(thin.getLabel()).isEqualTo(Label.parseCanonicalUnchecked("//p:t"));
    assertThat(thin.getTargetKind()).isEqualTo("source file");

    when(target.getLabel()).thenReturn(Label.parseCanonicalUnchecked("//changed:t"));
    when(target.getTargetKind()).thenReturn("changed kind");
    assertThat(thin.getLabel()).isEqualTo(Label.parseCanonicalUnchecked("//p:t"));
    assertThat(thin.getTargetKind()).isEqualTo("source file");
    for (Field field : ThinTarget.class.getDeclaredFields()) {
      if (!Modifier.isStatic(field.getModifiers())) {
        field.setAccessible(true);
        assertThat(field.get(thin)).isNotSameInstanceAs(target);
      }
    }
  }

  @Test
  public void candidatePreservesOrderedExclusionAndAllPositivePatternMappings() throws Exception {
    Target target = target("//p/sub:t");
    SkyWalkerRequest reincluded = request("//p/...:*", "-//p/sub/...:*", "//p/sub:t");
    assertThat(record(reincluded, target)).isTrue();
    Object candidate = candidates(reincluded).getFirst();
    assertThat(component(candidate, "included")).isEqualTo(true);
    assertThat(component(candidate, "positivePatterns"))
        .isEqualTo(ImmutableList.of("//p/...:*", "//p/sub:t"));

    SkyWalkerRequest excluded = request("//p/...:*", "-//p/sub/...:*");
    assertThat(record(excluded, target)).isFalse();
    Object filtered = candidates(excluded).getFirst();
    assertThat(component(filtered, "included")).isEqualTo(false);
    assertThat(component(filtered, "positivePatterns")).isEqualTo(ImmutableList.of("//p/...:*"));
  }

  @Test
  public void eventFromThinSnapshotsMatchesExistingConstructorAndCopiesCollections() {
    Target selected = target("//p:selected");
    Target filtered = target("//p:filtered");
    var patterns = ImmutableList.of("//p/...:*", "-//p/filtered/...:*");
    var mappings = ImmutableSetMultimap.of("//p/...:*", selected.getLabel());
    var expected =
        new TargetParsingCompleteEvent(
            ImmutableList.of(selected),
            ImmutableList.of(filtered),
            ImmutableList.of(),
            patterns,
            ImmutableList.of(selected),
            ImmutableList.of(),
            mappings,
            ImmutableMap.of());
    var selectedSnapshots = new ArrayList<>(List.of(ThinTarget.fromTarget(selected)));
    var actual =
        TargetParsingCompleteEvent.fromThinTargets(
            selectedSnapshots,
            ImmutableList.of(ThinTarget.fromTarget(filtered)),
            ImmutableList.of(),
            patterns,
            selectedSnapshots,
            ImmutableList.of(),
            mappings,
            ImmutableMap.of());
    selectedSnapshots.clear();

    assertThat(actual.getLabels()).containsExactlyElementsIn(expected.getLabels());
    assertThat(actual.getFilteredLabels()).containsExactlyElementsIn(expected.getFilteredLabels());
    assertThat(actual.getTestFilteredLabels()).isEmpty();
    assertThat(actual.getOriginalTargetPattern()).isEqualTo(expected.getOriginalTargetPattern());
    assertThat(actual.getOriginalPatternsToLabels())
        .isEqualTo(expected.getOriginalPatternsToLabels());
    assertThat(actual.getChildrenEvents()).containsExactlyElementsIn(expected.getChildrenEvents());
    assertThat(actual.getEventId()).isEqualTo(expected.getEventId());
  }

  private static Target target(String label) {
    Target target = mock(Target.class);
    when(target.getLabel()).thenReturn(Label.parseCanonicalUnchecked(label));
    when(target.getTargetKind()).thenReturn("source file");
    return target;
  }

  private static SkyWalkerRequest request(String... patterns) throws Exception {
    return new SkyWalkerRequest(List.of(patterns), PathFragment.EMPTY_FRAGMENT, 1, false, false);
  }

  private static boolean record(SkyWalkerRequest request, Target target) throws Exception {
    Method method = SkyWalkerRequest.class.getDeclaredMethod("recordEventCandidate", Target.class);
    method.setAccessible(true);
    return (boolean) method.invoke(request, target);
  }

  private static List<?> candidates(SkyWalkerRequest request) throws Exception {
    Field field = SkyWalkerRequest.class.getDeclaredField("eventCandidates");
    field.setAccessible(true);
    return (List<?>) field.get(request);
  }

  private static Object component(Object candidate, String name) throws Exception {
    Method method = candidate.getClass().getDeclaredMethod(name);
    method.setAccessible(true);
    return method.invoke(candidate);
  }
}
