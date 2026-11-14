// Copyright 2017 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.analysis;

import com.google.common.collect.ImmutableList;
import com.google.common.flogger.GoogleLogger;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.buildeventstream.BuildEvent;
import com.google.devtools.build.lib.buildeventstream.BuildEventContext;
import com.google.devtools.build.lib.buildeventstream.BuildEventIdUtil;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEventId;
import com.google.devtools.build.lib.buildeventstream.BuildEventWithConfiguration;
import com.google.devtools.build.lib.buildeventstream.GenericBuildEvent;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.RawAttributeMapper;
import com.google.devtools.build.lib.packages.Rule;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.packages.TargetUtils;
import com.google.devtools.build.lib.packages.TestSize;
import com.google.devtools.build.lib.packages.Types;
import javax.annotation.Nullable;

/** Event reporting about the configuration associated with a given target */
public class TargetConfiguredEvent implements BuildEventWithConfiguration {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();
  // Event delivery may outlive the package's active readers. Capture exact event data without
  // retaining a Target/Rule, either of which keeps the entire Package alive.
  private final Label label;
  private final String targetName;
  private final String targetKind;
  private final ImmutableList<String> tags;
  private final boolean testRule;
  @Nullable private final TestSize testSize;
  @Nullable private final BuildConfigurationValue configuration;
  @Nullable private final Label actual;

  public TargetConfiguredEvent(
      Target target, @Nullable BuildConfigurationValue configuration, @Nullable Label actual) {
    this.label = target.getLabel();
    this.targetName = target.getName();
    this.targetKind = target.getTargetKind();
    Rule rule = target.getAssociatedRule();
    // Repository rules (including the external package) need not have a tags attribute.
    this.tags =
        rule != null && RawAttributeMapper.of(rule).has("tags")
            ? ImmutableList.copyOf(
                RawAttributeMapper.of(rule).getMergedValues("tags", Types.STRING_LIST))
            : ImmutableList.of();
    this.testRule = TargetUtils.isTestRule(target);
    this.testSize = testRule ? TestSize.getTestSize(rule) : null;
    this.configuration = configuration;
    this.actual = actual;
  }

  @Override
  public ImmutableList<BuildEvent> getConfigurations() {
    return ImmutableList.of(BuildConfigurationValue.buildEvent(configuration));
  }

  @Override
  public BuildEventId getEventId() {
    return BuildEventIdUtil.targetConfigured(label);
  }

  @Override
  public ImmutableList<BuildEventId> getChildrenEvents() {
    return ImmutableList.of(
        BuildEventIdUtil.targetCompleted(
            label, BuildConfigurationValue.configurationId(configuration)));
  }

  private static BuildEventStreamProtos.TestSize bepTestSize(String targetName, TestSize size) {
    if (size != null) {
      return switch (size) {
        case SMALL -> BuildEventStreamProtos.TestSize.SMALL;
        case MEDIUM -> BuildEventStreamProtos.TestSize.MEDIUM;
        case LARGE -> BuildEventStreamProtos.TestSize.LARGE;
        case ENORMOUS -> BuildEventStreamProtos.TestSize.ENORMOUS;
      };
    }
    logger.atInfo().log("Target %s has a test size of: %s", targetName, size);
    return BuildEventStreamProtos.TestSize.UNKNOWN;
  }

  @Override
  public BuildEventStreamProtos.BuildEvent asStreamProto(BuildEventContext converters) {
    BuildEventStreamProtos.TargetConfigured.Builder builder =
        BuildEventStreamProtos.TargetConfigured.newBuilder()
            .setTargetKind(targetKind)
            .addAllTag(tags);
    if (testRule) {
      builder.setTestSize(bepTestSize(targetName, testSize));
    }
    if (actual != null) {
      builder.setActual(actual.toString());
    }
    return GenericBuildEvent.protoChaining(this).setConfigured(builder.build()).build();
  }
}
