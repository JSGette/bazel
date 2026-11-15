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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.devtools.build.lib.actions.Action;
import com.google.devtools.build.lib.actions.ActionExecutionException;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.OwnerlessArtifactWrapper;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.LostInputsActionExecutionException;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.skyframe.ActionExecutionState.ActionStep;
import com.google.devtools.build.lib.skyframe.ActionExecutionState.ActionStepOrResult;
import com.google.devtools.build.lib.skyframe.ActionExecutionState.SharedActionCallback;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

  @Test
  public void lostInputAttemptSurvivesFreshEnvironmentsWithoutRunningAgain() throws Exception {
    var attempt = new LostInputAttempt();
    ActionExecutionState state = new ActionExecutionState(OWNER, attempt);
    for (int restart = 0; restart < 3; restart++) {
      assertThat(
              assertThrows(
                  LostInputsActionExecutionException.class,
                  () ->
                      state.getResultOrDependOnFuture(
                          mock(Environment.class),
                          OWNER,
                          mock(Action.class),
                          mock(SharedActionCallback.class))))
          .isSameInstanceAs(attempt.failure);
      assertThat(state.hasPendingLostInputs(OWNER)).isTrue();
      assertThat(state.hasPendingLostInputs(SHARED_OWNER)).isFalse();
      assertThat(state.pendingLostInputAttempt(OWNER).step()).isSameInstanceAs(attempt);
      assertThat(state.pendingLostInputAttempt(OWNER).exception())
          .isSameInstanceAs(attempt.failure);
      assertThat(state.pendingLostInputAttempt(SHARED_OWNER)).isNull();
      assertThat(state.isDone()).isFalse();
    }
    assertThat(attempt.runs.get()).isEqualTo(1);
  }

  @Test
  public void discoveryFailureHasNoRunnerAndSurvivesFreshEnvironments() throws Exception {
    LostInputsActionExecutionException failure = discoveryFailure();
    ActionExecutionState state = ActionExecutionState.forInputDiscoveryFailure(OWNER, failure);
    Action action = mock(Action.class);
    SharedActionCallback callback = mock(SharedActionCallback.class);
    for (int restart = 0; restart < 3; restart++) {
      assertThat(
              assertThrows(
                  LostInputsActionExecutionException.class,
                  () ->
                      state.getResultOrDependOnFuture(
                          mock(Environment.class), OWNER, action, callback)))
          .isSameInstanceAs(failure);
      assertThat(state.isDone()).isFalse();
      assertThat(state.ownsLostInputFailure(OWNER, failure)).isTrue();
      assertThat(state.ownsLostInputFailure(SHARED_OWNER, failure)).isFalse();
    }
    verifyNoInteractions(action, callback);
  }

  @Test
  public void discoveryRecoveryCannotInventExecutionOrChangeOwner() {
    LostInputsActionExecutionException failure = discoveryFailure();
    assertThrows(
        IllegalArgumentException.class,
        () -> ActionExecutionState.forInputDiscoveryFailure(SHARED_OWNER, failure));
    when(failure.isActionStartedEventAlreadyEmitted()).thenReturn(true);
    assertThrows(
        IllegalArgumentException.class,
        () -> ActionExecutionState.forInputDiscoveryFailure(OWNER, failure));
  }

  @Test
  public void committedDiscoveryRewindClearsRecordAndRestartsOldOwner() throws Exception {
    LostInputsActionExecutionException failure = discoveryFailure();
    ActionExecutionState state = ActionExecutionState.forInputDiscoveryFailure(OWNER, failure);
    var output = new OwnerlessArtifactWrapper(output(OWNER));
    var states = new ConcurrentHashMap<OwnerlessArtifactWrapper, ActionExecutionState>();
    states.put(output, state);
    var step = state.pendingLostInputAttempt(OWNER).step();

    assertThat(state.obsolete(SHARED_OWNER, states, output)).isNull();
    assertThat(state.obsolete(OWNER, states, output)).isSameInstanceAs(step);
    assertThat(states).isEmpty();
    assertThat(state.hasPendingLostInputs(OWNER)).isFalse();
    assertThat(state.abandonLostInputRecovery()).isNull();
    Environment env = mock(Environment.class);
    assertThat(
            state.getResultOrDependOnFuture(
                env, OWNER, mock(Action.class), mock(SharedActionCallback.class)))
        .isNull();
    verify(env).dependOnFuture(any());
  }

  @Test
  public void discoveryTerminalFailureAndInterruptionClearRecoveryExactlyOnce() throws Exception {
    for (boolean interrupted : ImmutableList.of(false, true)) {
      LostInputsActionExecutionException discovery = discoveryFailure();
      ActionExecutionState state = ActionExecutionState.forInputDiscoveryFailure(OWNER, discovery);
      Exception failure =
          interrupted
              ? new InterruptedException("discovery recovery cancelled")
              : mock(ActionExecutionException.class);
      ActionStepOrResult terminal =
          interrupted
              ? ActionStepOrResult.of((InterruptedException) failure)
              : ActionStepOrResult.of((ActionExecutionException) failure);
      var recovery = state.failLostInputRecovery(OWNER, terminal);
      assertThat(recovery.exception()).isSameInstanceAs(discovery);
      recovery.signalCompletion();
      assertThat(state.hasPendingLostInputs(OWNER)).isFalse();
      assertThat(state.failLostInputRecovery(OWNER, terminal)).isNull();
      assertThat(state.abandonLostInputRecovery()).isNull();
      SharedActionCallback callback = mock(SharedActionCallback.class);
      assertThat(
              assertThrows(
                  Exception.class,
                  () ->
                      state.getResultOrDependOnFuture(
                          mock(Environment.class), OWNER, mock(Action.class), callback)))
          .isSameInstanceAs(failure);
      verifyNoInteractions(callback);
    }
  }

  @Test
  public void cancelledDiscoveryWaiterDoesNotEraseFailureAndAbandonmentClearsOnce()
      throws Exception {
    LostInputsActionExecutionException failure = discoveryFailure();
    ActionExecutionState state = ActionExecutionState.forInputDiscoveryFailure(OWNER, failure);
    var future = new AtomicReference<ListenableFuture<?>>();
    state.getResultOrDependOnFuture(
        waitingEnvironment(future),
        SHARED_OWNER,
        mock(Action.class),
        mock(SharedActionCallback.class));
    future.get().cancel(true);
    assertThat(state.ownsLostInputFailure(OWNER, failure)).isTrue();
    assertThat(
            assertThrows(
                LostInputsActionExecutionException.class,
                () ->
                    state.getResultOrDependOnFuture(
                        mock(Environment.class),
                        OWNER,
                        mock(Action.class),
                        mock(SharedActionCallback.class))))
        .isSameInstanceAs(failure);
    var abandoned = state.abandonLostInputRecovery();
    assertThat(abandoned.exception()).isSameInstanceAs(failure);
    abandoned.signalCompletion();
    assertThat(state.hasPendingLostInputs(OWNER)).isFalse();
    assertThat(state.abandonLostInputRecovery()).isNull();
  }

  private static LostInputsActionExecutionException discoveryFailure() {
    LostInputsActionExecutionException failure = mock(LostInputsActionExecutionException.class);
    when(failure.isFromInputDiscovery()).thenReturn(true);
    when(failure.isPrimaryAction(OWNER)).thenReturn(true);
    return failure;
  }

  @Test
  public void sharedWaiterCannotTakePendingAttemptCleanup() throws Exception {
    var attempt = new LostInputAttempt();
    ActionExecutionState state = pendingState(attempt);
    var future = new AtomicReference<ListenableFuture<?>>();
    Environment env = waitingEnvironment(future);
    SharedActionCallback callback = mock(SharedActionCallback.class);
    assertThat(state.getResultOrDependOnFuture(env, SHARED_OWNER, mock(Action.class), callback))
        .isNull();
    var output = new OwnerlessArtifactWrapper(output(OWNER));
    var states = new ConcurrentHashMap<OwnerlessArtifactWrapper, ActionExecutionState>();
    states.put(output, state);

    assertThat(state.obsolete(SHARED_OWNER, states, output)).isNull();
    assertThat(states.get(output)).isSameInstanceAs(state);
    assertThat(future.get().isDone()).isFalse();
    assertThat(state.hasPendingLostInputs(OWNER)).isTrue();
    verify(callback).actionStarted();
    verify(callback, never()).actionCompleted();
    assertThat(attempt.runs.get()).isEqualTo(1);
  }

  @Test
  public void committedRewindReturnsExactRunnerAndWakesSharedWaiter() throws Exception {
    var attempt = new LostInputAttempt();
    ActionExecutionState state = pendingState(attempt);
    var future = new AtomicReference<ListenableFuture<?>>();
    state.getResultOrDependOnFuture(
        waitingEnvironment(future),
        SHARED_OWNER,
        mock(Action.class),
        mock(SharedActionCallback.class));
    var output = new OwnerlessArtifactWrapper(output(OWNER));
    var states = new ConcurrentHashMap<OwnerlessArtifactWrapper, ActionExecutionState>();
    states.put(output, state);

    assertThat(state.obsolete(OWNER, states, output)).isSameInstanceAs(attempt);
    assertThat(future.get().isDone()).isTrue();
    assertThat(state.hasPendingLostInputs(OWNER)).isFalse();
    assertThat(state.pendingLostInputAttempt(OWNER)).isNull();
    assertThat(state.abandonLostInputRecovery()).isNull();
    ActionExecutionState replacement =
        new ActionExecutionState(OWNER, ActionStepOrResult.of(outputValue(OWNER)));
    states.put(output, replacement);
    Environment env = mock(Environment.class);
    assertThat(
            state.getResultOrDependOnFuture(
                env, OWNER, mock(Action.class), mock(SharedActionCallback.class)))
        .isNull();
    verify(env).dependOnFuture(any());
    assertThat(states.get(output)).isSameInstanceAs(replacement);
    assertThat(attempt.runs.get()).isEqualTo(1);
  }

  @Test
  public void recoveryFailureTransfersCleanupOnceAndNeverReportsSharedSuccess() throws Exception {
    var attempt = new LostInputAttempt();
    ActionExecutionState state = pendingState(attempt);
    var future = new AtomicReference<ListenableFuture<?>>();
    state.getResultOrDependOnFuture(
        waitingEnvironment(future),
        SHARED_OWNER,
        mock(Action.class),
        mock(SharedActionCallback.class));
    ActionExecutionException failure = mock(ActionExecutionException.class);
    ActionStepOrResult terminal = ActionStepOrResult.of(failure);
    assertThat(state.failLostInputRecovery(SHARED_OWNER, terminal)).isNull();
    var cleanup = state.failLostInputRecovery(OWNER, terminal);
    assertThat(cleanup.step()).isSameInstanceAs(attempt);
    assertThat(cleanup.exception()).isSameInstanceAs(attempt.failure);
    assertThat(future.get().isDone()).isFalse();
    assertThat(state.hasPendingLostInputs(OWNER)).isFalse();
    assertThat(state.failLostInputRecovery(OWNER, terminal)).isNull();
    assertThat(state.abandonLostInputRecovery()).isNull();
    future
        .get()
        .addListener(
            () -> assertThat(Thread.holdsLock(state)).isFalse(), MoreExecutors.directExecutor());
    cleanup.signalCompletion();
    assertThat(future.get().isDone()).isTrue();
    SharedActionCallback callback = mock(SharedActionCallback.class);
    for (ActionLookupData requester : ImmutableList.of(OWNER, SHARED_OWNER)) {
      assertThat(
              assertThrows(
                  ActionExecutionException.class,
                  () ->
                      state.getResultOrDependOnFuture(
                          mock(Environment.class), requester, mock(Action.class), callback)))
          .isSameInstanceAs(failure);
    }
    verifyNoInteractions(callback);
    assertThat(attempt.runs.get()).isEqualTo(1);
  }

  @Test
  public void recoveryInterruptionIsTerminalAndRetainsTheInterrupt() throws Exception {
    var attempt = new LostInputAttempt();
    ActionExecutionState state = pendingState(attempt);
    InterruptedException failure = new InterruptedException("cancelled recovery");
    var cleanup = state.failLostInputRecovery(OWNER, ActionStepOrResult.of(failure));
    assertThat(cleanup.step()).isSameInstanceAs(attempt);
    cleanup.signalCompletion();
    assertThat(
            assertThrows(
                InterruptedException.class,
                () ->
                    state.getResultOrDependOnFuture(
                        mock(Environment.class),
                        OWNER,
                        mock(Action.class),
                        mock(SharedActionCallback.class))))
        .isSameInstanceAs(failure);
    assertThat(state.abandonLostInputRecovery()).isNull();
    assertThat(attempt.runs.get()).isEqualTo(1);
  }

  @Test
  public void abandonedRecoveryTransfersCleanupOnceAndRestartsOldWaiters() throws Exception {
    var attempt = new LostInputAttempt();
    ActionExecutionState state = pendingState(attempt);
    var future = new AtomicReference<ListenableFuture<?>>();
    state.getResultOrDependOnFuture(
        waitingEnvironment(future),
        SHARED_OWNER,
        mock(Action.class),
        mock(SharedActionCallback.class));
    var cleanup = state.abandonLostInputRecovery();
    assertThat(cleanup.step()).isSameInstanceAs(attempt);
    assertThat(cleanup.exception()).isSameInstanceAs(attempt.failure);
    assertThat(state.abandonLostInputRecovery()).isNull();
    assertThat(future.get().isDone()).isFalse();
    cleanup.signalCompletion();
    assertThat(future.get().isDone()).isTrue();
    Environment env = mock(Environment.class);
    assertThat(
            state.getResultOrDependOnFuture(
                env, OWNER, mock(Action.class), mock(SharedActionCallback.class)))
        .isNull();
    verify(env).dependOnFuture(any());
    assertThat(state.hasPendingLostInputs(OWNER)).isFalse();
    assertThat(attempt.runs.get()).isEqualTo(1);
  }

  @Test
  public void cancelledSharedWaiterDoesNotEraseOwnersLostInputFailure() throws Exception {
    var attempt = new LostInputAttempt();
    ActionExecutionState state = pendingState(attempt);
    var future = new AtomicReference<ListenableFuture<?>>();
    state.getResultOrDependOnFuture(
        waitingEnvironment(future),
        SHARED_OWNER,
        mock(Action.class),
        mock(SharedActionCallback.class));
    future.get().cancel(true);
    assertThat(
            assertThrows(
                LostInputsActionExecutionException.class,
                () ->
                    state.getResultOrDependOnFuture(
                        mock(Environment.class),
                        OWNER,
                        mock(Action.class),
                        mock(SharedActionCallback.class))))
        .isSameInstanceAs(attempt.failure);
    assertThat(state.hasPendingLostInputs(OWNER)).isTrue();
    assertThat(attempt.runs.get()).isEqualTo(1);
  }

  @Test
  public void ordinaryUnfinishedStepStillResumesNormally() throws Exception {
    AtomicInteger runs = new AtomicInteger();
    ActionExecutionValue result = outputValue(OWNER);
    ActionExecutionState state =
        new ActionExecutionState(
            OWNER,
            new ActionStep() {
              @Override
              public ActionStepOrResult run(Environment env) {
                return runs.incrementAndGet() == 1 ? this : ActionStepOrResult.of(result);
              }
            });
    Environment waiting = mock(Environment.class);
    when(waiting.valuesMissing()).thenReturn(true);
    assertThat(
            state.getResultOrDependOnFuture(
                waiting, OWNER, mock(Action.class), mock(SharedActionCallback.class)))
        .isNull();
    assertThat(state.hasPendingLostInputs(OWNER)).isFalse();
    assertThat(
            state.getResultOrDependOnFuture(
                mock(Environment.class),
                OWNER,
                mock(Action.class),
                mock(SharedActionCallback.class)))
        .isSameInstanceAs(result);
    assertThat(runs.get()).isEqualTo(2);
    assertThat(state.isDone()).isTrue();
  }

  private static final class LostInputAttempt extends ActionStep {
    final AtomicInteger runs = new AtomicInteger();
    final LostInputsActionExecutionException failure =
        mock(LostInputsActionExecutionException.class);

    @Override
    public ActionStepOrResult run(Environment env) throws LostInputsActionExecutionException {
      runs.incrementAndGet();
      throw failure;
    }
  }

  private static ActionExecutionState pendingState(LostInputAttempt attempt) {
    ActionExecutionState state = new ActionExecutionState(OWNER, attempt);
    assertThrows(
        LostInputsActionExecutionException.class,
        () ->
            state.getResultOrDependOnFuture(
                mock(Environment.class),
                OWNER,
                mock(Action.class),
                mock(SharedActionCallback.class)));
    return state;
  }

  private static Environment waitingEnvironment(AtomicReference<ListenableFuture<?>> future) {
    Environment env = mock(Environment.class);
    when(env.valuesMissing()).thenReturn(true);
    doAnswer(
            invocation -> {
              future.set(invocation.getArgument(0));
              return null;
            })
        .when(env)
        .dependOnFuture(any());
    return env;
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
