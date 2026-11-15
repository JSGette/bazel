// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.TransitiveInfoProviderMapBuilder;
import com.google.devtools.build.lib.analysis.configuredtargets.RuleConfiguredTarget;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.packages.RuleClassId;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.gson.JsonParser;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SkyWalkerConfiguredTargetCensusTest {
  private static RuleConfiguredTargetValue value(String rule, String key, Object payload) {
    return value(rule, new TransitiveInfoProviderMapBuilder().put(key, payload));
  }

  private static RuleConfiguredTargetValue value(
      String rule, TransitiveInfoProviderMapBuilder providers) {
    return new RuleConfiguredTargetValue(
        RuleConfiguredTarget.fromSerialization(
            ConfiguredTargetKey.builder()
                .setLabel(Label.parseCanonicalUnchecked("//probe:target"))
                .build(),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER),
            providers.build(),
            ImmutableMap.of(),
            ImmutableList.of(),
            new RuleClassId(rule, rule),
            ImmutableList.of()),
        null);
  }

  private static final class ForeignPayload {
    @Override
    public String toString() {
      throw new AssertionError("Census must not render providers");
    }
  }

  @Test
  public void freshRuleAndEveryCompletionAreSeparateAndOnlyScalarTextSurvives() {
    var events = new ArrayList<Event>();
    var budget = new ByteBudget(SkyWalkerConfiguredTargetCensus.WORKSPACE_BYTES);
    try (var census = new SkyWalkerConfiguredTargetCensus(events::add, budget)) {
      List<WeakReference<?>> originals = forgetFreshValue(census);
      originals.forEach(GcFinalization::awaitClear);
      var snapshot = census.snapshot();
      assertThat(snapshot.completedResults()).isEqualTo(1);
      assertThat(snapshot.observations()).isEqualTo(1);
      assertThat(snapshot.ruleObservations()).isEqualTo(1);
      assertThat(snapshot.completeRuleObservations()).isEqualTo(1);
      assertThat(snapshot.providerEntries()).isEqualTo(1);
      assertThat(snapshot.inspectedProviders()).isEqualTo(1);
      assertThat(snapshot.truncatedSignatures()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes())
          .isEqualTo(SkyWalkerConfiguredTargetCensus.WORKSPACE_BYTES);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    assertThat(events).hasSize(5);
    for (var event : events) {
      assertThat(
              JsonParser.parseString(
                      event.getMessage().substring(SkyWalkerConfiguredTargetCensus.PREFIX.length()))
                  .isJsonObject())
          .isTrue();
    }
  }

  private static List<WeakReference<?>> forgetFreshValue(SkyWalkerConfiguredTargetCensus census) {
    var payload = new ForeignPayload();
    var value = value("go_library", "quoted\"\\\n\ud800", payload);
    census.observeFreshFactoryResult(value);
    census.observeCompletion(value);
    return List.of(
        new WeakReference<>(payload),
        new WeakReference<>(value),
        new WeakReference<>(value.getConfiguredTarget()));
  }

  @Test
  public void completionNeverOpensNativeOrForeignLazyValues() {
    SkyValue foreign = mock(SkyValue.class);
    var nativeValue = mock(RuleConfiguredTargetValue.class);
    try (var census =
        new SkyWalkerConfiguredTargetCensus(
            event -> {}, new ByteBudget(SkyWalkerConfiguredTargetCensus.WORKSPACE_BYTES))) {
      census.observeCompletion(foreign);
      census.observeCompletion(nativeValue);
      census.observeCompletion(null);
      assertThat(census.snapshot().completedResults()).isEqualTo(2);
      assertThat(census.snapshot().observations()).isEqualTo(0);
      verifyNoInteractions(foreign, nativeValue);
    }
  }

  @Test
  public void admissionFailureCountsObservationsWithoutOpeningValues() {
    var budget = new ByteBudget(1024);
    var nativeValue = mock(RuleConfiguredTargetValue.class);
    try (var census = new SkyWalkerConfiguredTargetCensus(event -> {}, budget)) {
      census.observeCompletion(nativeValue);
      census.observeFreshFactoryResult(nativeValue);
      assertThat(census.snapshot().budgetSkipped()).isEqualTo(2);
      assertThat(census.snapshot().signatures()).isEqualTo(0);
      verifyNoInteractions(nativeValue);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void fieldAndDistinctSignatureLimitsRemainExplicit() {
    var budget = new ByteBudget(SkyWalkerConfiguredTargetCensus.WORKSPACE_BYTES);
    try (var census = new SkyWalkerConfiguredTargetCensus(event -> {}, budget)) {
      census.observeFreshFactoryResult(value("go_library", "x".repeat(513), new ForeignPayload()));
      assertThat(census.snapshot().completeRuleObservations()).isEqualTo(0);
      assertThat(census.snapshot().truncatedSignatures()).isEqualTo(1);
      for (int i = 0; i < 1100; i++) {
        census.observeFreshFactoryResult(value("go_library", "provider" + i, new ForeignPayload()));
      }
      assertThat(census.snapshot().signatures())
          .isEqualTo(SkyWalkerConfiguredTargetCensus.MAX_SIGNATURES);
      assertThat(census.snapshot().truncatedSignatures()).isGreaterThan(1);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void providerLimitReportsExactOmissionsWithoutRenderingPayloads() {
    var providers = new TransitiveInfoProviderMapBuilder();
    for (int i = 0; i < 130; i++) {
      providers.put("provider" + i, new ForeignPayload());
    }
    var budget = new ByteBudget(SkyWalkerConfiguredTargetCensus.WORKSPACE_BYTES);
    try (var census = new SkyWalkerConfiguredTargetCensus(event -> {}, budget)) {
      census.observeFreshFactoryResult(value("go_library", providers));
      assertThat(census.snapshot().ruleObservations()).isEqualTo(1);
      assertThat(census.snapshot().completeRuleObservations()).isEqualTo(0);
      assertThat(census.snapshot().providerEntries()).isEqualTo(130);
      assertThat(census.snapshot().inspectedProviders()).isEqualTo(128);
      assertThat(census.snapshot().omittedProviders()).isEqualTo(2);
      assertThat(census.snapshot().truncatedSignatures()).isEqualTo(0);
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void closeReportsOutsideMonitorAndRefundsEvenWhenReporterFails() {
    var reference = new AtomicReference<SkyWalkerConfiguredTargetCensus>();
    var budget = new ByteBudget(SkyWalkerConfiguredTargetCensus.WORKSPACE_BYTES);
    var failure = new IllegalStateException("injected reporter failure");
    var census =
        new SkyWalkerConfiguredTargetCensus(
            event -> {
              assertThat(Thread.holdsLock(reference.get())).isFalse();
              throw failure;
            },
            budget);
    reference.set(census);
    census.observeFreshFactoryResult(value("go_library", "provider", new ForeignPayload()));
    assertThat(assertThrows(IllegalStateException.class, census::close)).isSameInstanceAs(failure);
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    assertThat(census.snapshot().signatures()).isEqualTo(0);
    assertThat(census.snapshot().closed()).isTrue();
    census.close();
    census.observeFreshFactoryResult(value("go_library", "provider", new ForeignPayload()));
    assertThat(census.snapshot().observations()).isEqualTo(1);
  }
}
