// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.runtime;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.eventbus.EventBus;
import com.google.common.eventbus.Subscribe;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.AliasProvider;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.analysis.TargetCompleteEvent;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.buildeventstream.BuildEventIdUtil;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.TopLevelStatusEvents.TopLevelTargetPendingExecutionEvent;
import com.google.devtools.build.lib.view.test.TestStatus.BlazeTestStatus;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Summary aggregation owns detached event fields, not the native target/provider payload. */
@RunWith(JUnit4.class)
public final class TargetSummaryPublisherRetentionTest extends BuildViewTestCase {
  private final EventBus summaryEvents = new EventBus();
  private final TargetSummaryPublisher publisher =
      new TargetSummaryPublisher(summaryEvents, () -> true);
  private final ArrayList<TargetSummaryEvent> summaries = new ArrayList<>();

  @Before
  public void fixture() throws Exception {
    scratch.file(
        "subject/BUILD",
        "exports_files(['input.txt'])",
        "filegroup(name='files', srcs=['input.txt'])",
        "alias(name='alias', actual=':files')");
    scratch.file("subject/input.txt", "content");
    summaryEvents.register(
        new Object() {
          @Subscribe
          public void summary(TargetSummaryEvent event) {
            summaries.add(event);
          }
        });
  }

  private record ForgottenTarget(
      ConfiguredTargetKey summaryKey,
      TargetSummaryEvent expected,
      WeakReference<ConfiguredTarget> target,
      WeakReference<FileProvider> files) {}

  private ForgottenTarget populateAndForget(
      String label, boolean isTest, boolean success, BlazeTestStatus testStatus) throws Exception {
    ConfiguredTarget target = getConfiguredTarget(label);
    assertThat(target).isNotNull();
    var key =
        ConfiguredTargetKey.builder()
            .setLabel(AliasProvider.getDependencyLabel(target))
            .setConfigurationKey(target.getConfigurationKey())
            .build();
    boolean expectsTestSummary = isTest && !AliasProvider.isAlias(target);
    var forgotten =
        new ForgottenTarget(
            key,
            TargetSummaryEvent.create(target, success, expectsTestSummary, testStatus),
            new WeakReference<>(target),
            new WeakReference<>(target.getProvider(FileProvider.class)));
    assertThat(forgotten.files().get()).isNotNull();
    publisher.populateTarget(TopLevelTargetPendingExecutionEvent.create(target, isTest));
    // Remove the ordinary native graph owner. The publisher and its aggregator remain live.
    skyframeExecutor.resetEvaluator();
    return forgotten;
  }

  private static void assertPayloadCollected(ForgottenTarget forgotten) {
    GcFinalization.awaitClear(forgotten.target());
    GcFinalization.awaitClear(forgotten.files());
  }

  private void complete(ConfiguredTargetKey key, boolean success) {
    var completion = mock(TargetCompleteEvent.class);
    when(completion.getConfiguredTargetKey()).thenReturn(key);
    when(completion.failed()).thenReturn(!success);
    publisher.targetComplete(completion);
  }

  private void assertOnlySummary(ForgottenTarget forgotten) {
    assertThat(summaries).hasSize(1);
    TargetSummaryEvent actual = summaries.get(0);
    assertThat(actual.asStreamProto(null)).isEqualTo(forgotten.expected().asStreamProto(null));
    assertThat(actual.postedAfter())
        .containsExactlyElementsIn(forgotten.expected().postedAfter())
        .inOrder();
    Reference.reachabilityFence(publisher);
  }

  @Test(timeout = 180000)
  public void nativeFilegroupAndProviderCollectBeforeCompletionAndDuplicateNotification()
      throws Exception {
    var forgotten = populateAndForget("//subject:files", false, true, null);
    assertPayloadCollected(forgotten);
    assertThat(summaries).isEmpty();
    complete(forgotten.summaryKey(), true);
    complete(forgotten.summaryKey(), false);
    assertOnlySummary(forgotten);
  }

  @Test(timeout = 180000)
  public void aliasUsesOriginalLabelAndDoesNotWaitForATestSummary() throws Exception {
    var forgotten = populateAndForget("//subject:alias", true, true, null);
    assertPayloadCollected(forgotten);
    complete(forgotten.summaryKey(), true);
    assertOnlySummary(forgotten);
    assertThat(summaries.get(0).getEventId().getTargetSummary().getLabel())
        .isEqualTo("//subject:alias");
    assertThat(summaries.get(0).postedAfter()).hasSize(1);
  }

  @Test(timeout = 180000)
  public void sourceTargetUsesNullConfigurationForFailedCompletion() throws Exception {
    var forgotten = populateAndForget("//subject:input.txt", false, false, null);
    assertThat(forgotten.summaryKey().getConfigurationKey()).isNull();
    assertPayloadCollected(forgotten);
    complete(forgotten.summaryKey(), false);
    assertOnlySummary(forgotten);
    assertThat(summaries.get(0).getEventId())
        .isEqualTo(
            BuildEventIdUtil.targetSummary(
                forgotten.summaryKey().getLabel(), BuildEventIdUtil.nullConfigurationId()));
  }

  @Test(timeout = 180000)
  public void detachedAggregatorStillWaitsForTestStatusAndPublishesOnlyOnce() throws Exception {
    // The native filegroup gives this ownership test a real provider closure; the event flag
    // drives the test-summary ordering state machine independently of test execution machinery.
    var forgotten = populateAndForget("//subject:files", true, true, BlazeTestStatus.FLAKY);
    assertPayloadCollected(forgotten);
    complete(forgotten.summaryKey(), true);
    assertThat(summaries).isEmpty();
    var laterTarget = mock(ConfiguredTarget.class);
    when(laterTarget.getLabel()).thenReturn(forgotten.summaryKey().getLabel());
    when(laterTarget.getConfigurationKey())
        .thenReturn(forgotten.summaryKey().getConfigurationKey());
    var testSummary = mock(TestSummary.class);
    when(testSummary.getTarget()).thenReturn(laterTarget);
    when(testSummary.getStatus()).thenReturn(BlazeTestStatus.FLAKY);
    publisher.testSummaryEvent(testSummary);
    publisher.testSummaryEvent(testSummary);
    assertOnlySummary(forgotten);
  }
}
