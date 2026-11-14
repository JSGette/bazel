// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.analysis;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.buildeventstream.BuildEvent;
import com.google.devtools.build.lib.buildeventstream.BuildEventIdUtil;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos;
import com.google.devtools.build.lib.cmdline.Label;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact event fields after detaching Target/Rule ownership. */
@RunWith(JUnit4.class)
public final class TargetConfiguredEventTest extends BuildViewTestCase {
  @Test
  public void nativeRulePreservesTagsAliasAndUnconfiguredIdentity() throws Exception {
    scratch.file("pkg/BUILD", "filegroup(name='files', tags=['first', 'second'])");
    var target = getTarget("//pkg:files");
    Label actual = Label.parseCanonicalUnchecked("//other:actual");
    var event = new TargetConfiguredEvent(target, null, actual);
    var proto = event.asStreamProto(null);
    assertThat(proto.getId()).isEqualTo(BuildEventIdUtil.targetConfigured(target.getLabel()));
    assertThat(proto.getChildrenList())
        .containsExactly(
            BuildEventIdUtil.targetCompleted(
                target.getLabel(), BuildConfigurationValue.configurationId(null)));
    assertThat(event.getConfigurations().stream().map(BuildEvent::getEventId).toList())
        .containsExactly(BuildConfigurationValue.buildEvent(null).getEventId());
    assertThat(proto.getConfigured())
        .isEqualTo(
            BuildEventStreamProtos.TargetConfigured.newBuilder()
                .setTargetKind("filegroup rule")
                .addAllTag(ImmutableList.of("first", "second"))
                .setActual("//other:actual")
                .build());
  }

  @Test
  public void sourceFileHasNoRuleTagsOrTestSize() throws Exception {
    scratch.file("pkg/BUILD", "exports_files(['input.txt'])");
    var target = getTarget("//pkg:input.txt");
    var event = new TargetConfiguredEvent(target, null, null);
    assertThat(event.asStreamProto(null).getConfigured())
        .isEqualTo(
            BuildEventStreamProtos.TargetConfigured.newBuilder()
                .setTargetKind("source file")
                .build());
  }

  @Test
  public void testSizeMappingAndTagsAreCapturedExactly() throws Exception {
    scratch.file(
        "pkg/defs.bzl",
        "def _impl(ctx): return []",
        "sample_test = rule(implementation=_impl, test=True)");
    scratch.file(
        "pkg/BUILD",
        "load(':defs.bzl', 'sample_test')",
        "sample_test(name='small', size='small', tags=['t'])",
        "sample_test(name='medium', size='medium', tags=['t'])",
        "sample_test(name='large', size='large', tags=['t'])",
        "sample_test(name='enormous', size='enormous', tags=['t'])");
    for (String size : List.of("small", "medium", "large", "enormous")) {
      var target = getTarget("//pkg:" + size);
      var event = new TargetConfiguredEvent(target, null, null);
      assertThat(event.asStreamProto(null).getConfigured())
          .isEqualTo(
              BuildEventStreamProtos.TargetConfigured.newBuilder()
                  .setTargetKind("sample_test rule")
                  .addTag("t")
                  .setTestSize(
                      BuildEventStreamProtos.TestSize.valueOf(
                          size.toUpperCase(java.util.Locale.ROOT)))
                  .build());
    }
  }
}
