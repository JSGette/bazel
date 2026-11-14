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
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.Action;
import com.google.devtools.build.lib.actions.ActionExecutionException;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.OwnerlessArtifactWrapper;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.skyframe.ActionExecutionState.ActionStepOrResult;
import com.google.devtools.build.lib.skyframe.ActionExecutionState.SharedActionCallback;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests the action-state lifetime contract; real storage/evaluator hydration is tested separately.
 */
@RunWith(JUnit4.class)
public final class ActionExecutionStateTest {
  private static final ActionLookupData OWNER =
      ActionLookupData.create(ActionsTestUtil.NULL_ARTIFACT_OWNER, 0);
  private static final ActionLookupData SHARED_OWNER =
      ActionLookupData.create(ActionsTestUtil.NULL_ARTIFACT_OWNER, 1);
  private static final ArtifactRoot OUTPUT_ROOT =
      ArtifactRoot.asDerivedRoot(new Scratch().resolve("/execroot"), RootType.OUTPUT, "out");
  private static final FileArtifactValue OUTPUT_METADATA =
      FileArtifactValue.createForNormalFile(
          new byte[] {1, 2, 3}, new FileContentsProxy(11, 22, 33), 7);

  @Test
  public void nonresidentPrimaryResultRemainsDoneAcrossHydrationWait() throws Exception {
    ActionExecutionValue value = outputValue(OWNER);
    ActionExecutionState state = new ActionExecutionState(OWNER, ActionStepOrResult.of(value));
    SkyValueReference reference = mock(SkyValueReference.class);
    Environment env = mock(Environment.class);
    Action action = mock(Action.class);
    SharedActionCallback callback = mock(SharedActionCallback.class);
    when(env.getValueFromReference(reference)).thenReturn(null, value);

    assertThat(state.referenceCompletedValue(OWNER, value, reference)).isTrue();
    assertThat(state.getResultOrDependOnFuture(env, OWNER, action, callback)).isNull();
    assertThat(state.isDone()).isTrue();
    assertThat(state.referencesCompletedValue(OWNER, reference)).isTrue();
    assertThat(state.getResultOrDependOnFuture(env, OWNER, action, callback))
        .isSameInstanceAs(value);
    assertThat(state.isDone()).isTrue();
    verifyNoInteractions(action, callback, reference);
  }

  @Test
  public void sharedResultResolvesOutsideMonitorAndReportsCompletionOnlyWhenResident()
      throws Exception {
    ActionExecutionValue value = outputValue(OWNER);
    ActionExecutionState state = new ActionExecutionState(OWNER, ActionStepOrResult.of(value));
    SkyValueReference reference = mock(SkyValueReference.class);
    Environment env = mock(Environment.class);
    ExtendedEventHandler events = mock(ExtendedEventHandler.class);
    Action action = mock(Action.class);
    SharedActionCallback callback = mock(SharedActionCallback.class);
    AtomicInteger reads = new AtomicInteger();
    when(action.getOutputs()).thenReturn(ImmutableList.of(output(SHARED_OWNER)));
    when(env.getListener()).thenReturn(events);
    when(env.getValueFromReference(reference))
        .thenAnswer(
            unused -> {
              assertThat(Thread.holdsLock(state)).isFalse();
              return reads.getAndIncrement() == 0 ? null : value;
            });
    assertThat(state.referenceCompletedValue(OWNER, value, reference)).isTrue();

    assertThat(state.getResultOrDependOnFuture(env, SHARED_OWNER, action, callback)).isNull();
    assertThat(state.isDone()).isTrue();
    verifyNoInteractions(callback, events);
    assertThat(state.getResultOrDependOnFuture(env, SHARED_OWNER, action, callback))
        .isEqualTo(outputValue(SHARED_OWNER));

    verify(callback).actionCompleted();
    assertThat(reads.get()).isEqualTo(2);
    assertThat(state.referencesCompletedValue(OWNER, reference)).isTrue();
  }

  @Test
  public void onlyExactPrimaryCompletedGenerationCanBeReplaced() {
    ActionExecutionValue value = outputValue(OWNER);
    ActionExecutionState state = new ActionExecutionState(OWNER, ActionStepOrResult.of(value));
    SkyValueReference reference = mock(SkyValueReference.class);
    ActionExecutionValue differentGeneration = outputValue(OWNER);
    assertThat(differentGeneration).isEqualTo(value);

    assertThat(state.referenceCompletedValue(SHARED_OWNER, value, reference)).isFalse();
    assertThat(state.referenceCompletedValue(OWNER, differentGeneration, reference)).isFalse();
    assertThat(state.referenceCompletedValue(OWNER, value, reference)).isTrue();
    assertThat(state.referenceCompletedValue(OWNER, value, reference)).isTrue();
    assertThat(state.referenceCompletedValue(OWNER, value, mock(SkyValueReference.class)))
        .isFalse();
    assertThat(state.isDone()).isTrue();
  }

  @Test
  public void obsoleteDuringHydrationRestartsWithoutRemovingNewGeneration() throws Exception {
    ActionExecutionValue value = outputValue(OWNER);
    ActionExecutionState stale = new ActionExecutionState(OWNER, ActionStepOrResult.of(value));
    ActionExecutionState replacement =
        new ActionExecutionState(OWNER, ActionStepOrResult.of(outputValue(OWNER)));
    SkyValueReference reference = mock(SkyValueReference.class);
    var output = new OwnerlessArtifactWrapper(output(OWNER));
    var states = new ConcurrentHashMap<OwnerlessArtifactWrapper, ActionExecutionState>();
    states.put(output, stale);
    Environment env = mock(Environment.class);
    Action action = mock(Action.class);
    SharedActionCallback callback = mock(SharedActionCallback.class);
    assertThat(stale.referenceCompletedValue(OWNER, value, reference)).isTrue();
    when(env.getValueFromReference(reference))
        .thenAnswer(
            unused -> {
              stale.obsolete(SHARED_OWNER, states, output);
              states.put(output, replacement);
              return value;
            });

    assertThat(stale.getResultOrDependOnFuture(env, SHARED_OWNER, action, callback)).isNull();

    verify(env).dependOnFuture(any());
    verifyNoInteractions(action, callback);
    assertThat(states.get(output)).isSameInstanceAs(replacement);
    assertThat(stale.isDone()).isFalse();
    assertThat(stale.referenceCompletedValue(OWNER, value, reference)).isFalse();
    assertThat(replacement.isDone()).isTrue();
  }

  @Test
  public void progressSuppressionForwardsReferenceReadToLeaseOwningEnvironment() {
    Environment delegate = mock(Environment.class);
    when(delegate.getListener()).thenReturn(mock(ExtendedEventHandler.class));
    SkyValueReference reference = mock(SkyValueReference.class);
    ActionExecutionValue value = outputValue(OWNER);
    when(delegate.getValueFromReference(reference)).thenReturn(value);

    ProgressEventSuppressingEnvironment forwarding =
        new ProgressEventSuppressingEnvironment(delegate);
    assertThat(forwarding.getValueFromReference(reference)).isSameInstanceAs(value);
    forwarding.releaseValue(value);

    verify(delegate).getValueFromReference(reference);
    verify(delegate).releaseValue(value);
    verifyNoInteractions(reference);
  }

  @Test
  public void terminalReferenceFailureCannotReportSharedActionSuccess() {
    ActionExecutionValue value = outputValue(OWNER);
    ActionExecutionState state = new ActionExecutionState(OWNER, ActionStepOrResult.of(value));
    SkyValueReference reference = mock(SkyValueReference.class);
    Environment env = mock(Environment.class);
    Action action = mock(Action.class);
    SharedActionCallback callback = mock(SharedActionCallback.class);
    var failure = new SkyValueReference.UnavailableException("corrupt stored result", null);
    when(env.getValueFromReference(reference)).thenThrow(failure);
    assertThat(state.referenceCompletedValue(OWNER, value, reference)).isTrue();

    assertThat(
            assertThrows(
                SkyValueReference.UnavailableException.class,
                () -> state.getResultOrDependOnFuture(env, SHARED_OWNER, action, callback)))
        .isSameInstanceAs(failure);

    assertThat(state.isDone()).isTrue();
    verifyNoInteractions(action, callback);
  }

  @Test
  public void ordinaryActionExceptionStillPropagates() {
    ActionExecutionException failure = mock(ActionExecutionException.class);
    ActionExecutionState state = new ActionExecutionState(OWNER, ActionStepOrResult.of(failure));
    assertThat(
            assertThrows(
                ActionExecutionException.class,
                () ->
                    state.getResultOrDependOnFuture(
                        mock(Environment.class),
                        OWNER,
                        mock(Action.class),
                        mock(SharedActionCallback.class))))
        .isSameInstanceAs(failure);
  }

  private static ActionExecutionValue outputValue(ActionLookupData owner) {
    return ActionExecutionValue.create(
        ImmutableMap.of(output(owner), OUTPUT_METADATA),
        ImmutableMap.of(),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private static DerivedArtifact output(ActionLookupData owner) {
    DerivedArtifact output =
        DerivedArtifact.create(
            OUTPUT_ROOT, OUTPUT_ROOT.getExecPath().getRelative("file"), owner.getActionLookupKey());
    output.setGeneratingActionKey(owner);
    return output;
  }
}
