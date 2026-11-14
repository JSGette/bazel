// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionAnalysisMetadata;
import com.google.devtools.build.lib.actions.ActionLookupValue;
import com.google.devtools.build.lib.actions.MutableActionGraph;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.concurrent.QuiescingExecutor;
import com.google.devtools.build.skyframe.DelegatingWalkableGraph;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.QueryableGraph;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.build.skyframe.Version;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Scoped, action-free traversal plus preservation of legacy asynchronous action registration. */
@RunWith(JUnit4.class)
public final class IncrementalArtifactConflictFinderTest {
  private static final ConfiguredTargetKey KEY =
      ConfiguredTargetKey.builder()
          .setLabel(Label.parseCanonicalUnchecked("//conflicts:root"))
          .build();
  private static final ConfiguredTargetKey DEP =
      ConfiguredTargetKey.builder()
          .setLabel(Label.parseCanonicalUnchecked("//conflicts:dep"))
          .build();

  private static final class ScopedReference implements SkyValueReference {
    final AtomicInteger scopes = new AtomicInteger();
    final AtomicInteger leases = new AtomicInteger();
    final AtomicInteger closed = new AtomicInteger();
    final CountDownLatch opened = new CountDownLatch(1);
    ListenableFuture<Void> ready = Futures.immediateVoidFuture();
    SkyValue value;

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    public ReadScope openReadScope() {
      scopes.incrementAndGet();
      opened.countDown();
      return new ReadScope() {
        boolean closing;

        @Override
        public Lease acquireResident() {
          if (!ready.isDone()) {
            return null;
          }
          assertThat(closing).isFalse();
          leases.incrementAndGet();
          return new Lease() {
            boolean released;

            @Override
            public SkyValue value() {
              assertThat(released).isFalse();
              return value;
            }

            @Override
            public void close() {
              if (!released) {
                released = true;
                leases.decrementAndGet();
              }
            }
          };
        }

        @Override
        public ListenableFuture<Void> requestResident() {
          return ready;
        }

        @Override
        public ListenableFuture<Void> closeAsync() {
          if (!closing) {
            closing = true;
            assertThat(leases.get()).isEqualTo(0);
            scopes.decrementAndGet();
            closed.incrementAndGet();
          }
          return Futures.immediateVoidFuture();
        }
      };
    }

    @Override
    public Lease acquireResident() {
      throw new AssertionError("borrowed acquisition");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("borrowed readiness");
    }

    @Override
    public SkyValue readBlocking() {
      throw new AssertionError("borrowed inspection");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}
  }

  private record Graph(DelegatingWalkableGraph graph, NodeEntry node) {}

  private static Graph graph(SkyValue value) throws Exception {
    var backing = mock(QueryableGraph.class);
    var node = mock(NodeEntry.class);
    when(backing.get(isNull(), any(), eq(KEY))).thenReturn(node);
    when(node.isDone()).thenReturn(true);
    when(node.getValueMaybeWithMetadataNonBlocking())
        .thenReturn(ValueWithMetadata.wrapWithMetadata(value));
    when(node.getDirectDeps()).thenReturn(ImmutableList.of());
    return new Graph(new DelegatingWalkableGraph(backing), node);
  }

  private static QuiescingExecutor inlineTraversal() {
    var traversal = mock(QuiescingExecutor.class);
    doAnswer(
            invocation -> {
              ((Runnable) invocation.getArgument(0)).run();
              return null;
            })
        .when(traversal)
        .execute(any(Runnable.class));
    return traversal;
  }

  private static IncrementalArtifactConflictFinder finder(
      MutableActionGraph actionGraph, Graph graph, QuiescingExecutor traversal) {
    return new IncrementalArtifactConflictFinder(
        actionGraph,
        graph.graph(),
        traversal,
        MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor()));
  }

  @Test
  public void rawInspectionReturnsDescriptorWithoutOpeningOrBorrowingIt() throws Exception {
    var reference = new ScopedReference();
    var graph = graph(reference);
    assertThat(graph.graph().getValueWithoutDereferencing(KEY)).isSameInstanceAs(reference);
    assertThat(reference.scopes.get()).isEqualTo(0);
    verify(graph.node(), never()).getValue();
    when(graph.node().isDone()).thenReturn(false);
    assertThat(graph.graph().getValueWithoutDereferencing(KEY)).isNull();
  }

  @Test
  public void actionFreeScopedValueIsOwnedThroughInspectionAndReleasedWithoutAsyncAliases()
      throws Exception {
    var reference = new ScopedReference();
    reference.value =
        (ActionLookupValue)
            () -> {
              assertThat(reference.leases.get()).isEqualTo(1);
              return ImmutableList.of();
            };
    var graph = graph(reference);
    when(graph.node().getDirectDeps())
        .thenAnswer(
            unused -> {
              assertThat(reference.leases.get()).isEqualTo(1);
              return ImmutableList.of();
            });
    var actions = mock(MutableActionGraph.class);
    var finder = finder(actions, graph, inlineTraversal());
    try {
      assertThat(finder.findArtifactConflicts(KEY).conflicts()).isEmpty();
      assertThat(reference.closed.get()).isEqualTo(1);
      assertThat(reference.scopes.get()).isEqualTo(0);
      verify(actions, never()).registerAction(any());
    } finally {
      finder.shutdown();
    }
  }

  @Test
  public void scopedActionsFailBeforeTraversalRegistrationOrEscapingAliases() throws Exception {
    var reference = new ScopedReference();
    reference.value =
        (ActionLookupValue) () -> ImmutableList.of(mock(ActionAnalysisMetadata.class));
    var graph = graph(reference);
    var actions = mock(MutableActionGraph.class);
    var finder = finder(actions, graph, inlineTraversal());
    try {
      var failure =
          assertThrows(IllegalStateException.class, () -> finder.findArtifactConflicts(KEY));
      assertThat(failure).hasMessageThat().contains("Scoped action-bearing values are unsupported");
      assertThat(reference.closed.get()).isEqualTo(1);
      verify(graph.node(), never()).getDirectDeps();
      verify(actions, never()).registerAction(any());
    } finally {
      finder.shutdown();
    }
  }

  @Test
  public void dependencySchedulingRejectionRetiresTheScopedInspection() throws Exception {
    var reference = new ScopedReference();
    reference.value = (ActionLookupValue) ImmutableList::of;
    var graph = graph(reference);
    when(graph.node().getDirectDeps()).thenReturn(ImmutableList.of(DEP));
    var traversal = inlineTraversal();
    var executions = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (executions.incrementAndGet() != 1) {
                throw new RejectedExecutionException("closed traversal");
              }
              ((Runnable) invocation.getArgument(0)).run();
              return null;
            })
        .when(traversal)
        .execute(any(Runnable.class));
    var finder = finder(mock(MutableActionGraph.class), graph, traversal);
    try {
      assertThrows(RejectedExecutionException.class, () -> finder.findArtifactConflicts(KEY));
      assertThat(reference.closed.get()).isEqualTo(1);
      assertThat(reference.leases.get()).isEqualTo(0);
    } finally {
      finder.shutdown();
    }
  }

  @Test(timeout = 30000)
  public void interruptedColdAcquisitionClosesItsReadScopeWithoutIssuingALease() throws Exception {
    var reference = new ScopedReference();
    reference.ready = SettableFuture.create();
    var finder = finder(mock(MutableActionGraph.class), graph(reference), inlineTraversal());
    var failure = new AtomicReference<Throwable>();
    var worker =
        new Thread(
            () -> {
              try {
                finder.findArtifactConflicts(KEY);
              } catch (InterruptedException expected) {
                Thread.currentThread().interrupt();
              } catch (Throwable unexpected) {
                failure.set(unexpected);
              }
            });
    try {
      worker.start();
      assertThat(reference.opened.await(10, TimeUnit.SECONDS)).isTrue();
      worker.interrupt();
      worker.join(10000);
      assertThat(worker.isAlive()).isFalse();
      assertThat(failure.get()).isNull();
      assertThat(reference.closed.get()).isEqualTo(1);
      assertThat(reference.leases.get()).isEqualTo(0);
    } finally {
      worker.interrupt();
      finder.shutdown();
    }
  }

  @Test
  public void ordinaryAndLegacyBorrowedActionsStillRegisterAsynchronously() throws Exception {
    for (int depth : ImmutableList.of(0, 1)) {
      var action = mock(ActionAnalysisMetadata.class);
      when(action.getOutputs()).thenReturn(ImmutableList.of());
      var inspectedThread = new AtomicReference<Thread>();
      ActionLookupValue value =
          () -> {
            inspectedThread.set(Thread.currentThread());
            return ImmutableList.of(action);
          };
      var borrowedReads = new AtomicInteger();
      SkyValue input = value;
      for (int i = 0; i < depth; i++) {
        input = borrowed(input, borrowedReads);
      }
      var actions = mock(MutableActionGraph.class);
      var finder = finder(actions, graph(input), inlineTraversal());
      try {
        assertThat(finder.findArtifactConflicts(KEY).conflicts()).isEmpty();
        verify(actions).registerAction(action);
        assertThat(inspectedThread.get()).isNotSameInstanceAs(Thread.currentThread());
        assertThat(borrowedReads.get()).isEqualTo(depth);
      } finally {
        finder.shutdown();
      }
    }
  }

  private static SkyValueReference borrowed(SkyValue value, AtomicInteger reads) {
    return new SkyValueReference() {
      @Override
      public Lease acquireResident() {
        throw new AssertionError("legacy changed");
      }

      @Override
      public ListenableFuture<Void> requestResident() {
        throw new AssertionError("legacy changed");
      }

      @Override
      public SkyValue readBlocking() {
        reads.incrementAndGet();
        return value;
      }

      @Override
      public void graphPublished(SkyKey key, Version version) {}
    };
  }

  @Test
  public void nestedScopedReferenceFailsBeforeOpeningOrBorrowingItsPayload() throws Exception {
    var scoped = new ScopedReference();
    var graph = graph(borrowed(scoped, new AtomicInteger()));
    var actions = mock(MutableActionGraph.class);
    var finder = finder(actions, graph, inlineTraversal());
    try {
      var failure =
          assertThrows(IllegalStateException.class, () -> finder.findArtifactConflicts(KEY));
      assertThat(failure).hasMessageThat().contains("Nested value references are unsupported");
      assertThat(scoped.scopes.get()).isEqualTo(0);
      verify(graph.node(), never()).getDirectDeps();
      verify(actions, never()).registerAction(any());
    } finally {
      finder.shutdown();
    }
  }

  @Test
  public void nestedBorrowedReferenceFailsBeforeSkippingActionChecks() throws Exception {
    var outerReads = new AtomicInteger();
    var innerReads = new AtomicInteger();
    ActionLookupValue value = () -> ImmutableList.of(mock(ActionAnalysisMetadata.class));
    var graph = graph(borrowed(borrowed(value, innerReads), outerReads));
    var actions = mock(MutableActionGraph.class);
    var finder = finder(actions, graph, inlineTraversal());
    try {
      var failure =
          assertThrows(IllegalStateException.class, () -> finder.findArtifactConflicts(KEY));
      assertThat(failure).hasMessageThat().contains("Nested value references are unsupported");
      assertThat(outerReads.get()).isEqualTo(1);
      assertThat(innerReads.get()).isEqualTo(0);
      verify(graph.node(), never()).getDirectDeps();
      verify(actions, never()).registerAction(any());
    } finally {
      finder.shutdown();
    }
  }
}
