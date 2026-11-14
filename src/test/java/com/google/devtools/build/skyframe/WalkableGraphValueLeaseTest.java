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

package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.NodeEntry.DirtyType;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyFunctionException.ReifiedSkyFunctionException;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Ownership and interruption boundaries for post-evaluation graph value handoff. */
@RunWith(JUnit4.class)
public final class WalkableGraphValueLeaseTest {
  private final InMemoryGraph graph = new InMemoryGraphImpl();
  private final WalkableGraph walkable = new DelegatingWalkableGraph(graph);
  private final SkyKey key = GraphTester.skyKey("leased");

  @Test
  public void coldWrappedReferenceReturnsTypedPayloadWithPinUntilClose() throws Exception {
    StoredReference reference = new StoredReference(false);
    NodeEntry original = publish(ValueWithMetadata.wrapWithMetadata(reference));
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      Future<SkyValueReference.Lease> pending = worker.submit(() -> walkable.acquireValue(key));
      reference.requested.get(10, SECONDS);
      assertThat(pending.isDone()).isFalse();
      assertThat(reference.readers()).isEqualTo(0);
      reference.restore();
      SkyValueReference.Lease lease = pending.get(10, SECONDS);
      assertThat(lease.value()).isSameInstanceAs(reference.payload);
      assertThat(reference.readers()).isEqualTo(1);
      assertThat(graph.get(null, Reason.OTHER, key)).isSameInstanceAs(original);
      assertThat(original.isDone()).isTrue();
      assertThat(original.getVersion()).isEqualTo(IntVersion.of(1));
      lease.close();
      lease.close();
      assertThat(reference.readers()).isEqualTo(0);
      assertThat(reference.closes()).isEqualTo(1);
    } finally {
      worker.shutdownNow();
      assertThat(worker.awaitTermination(10, SECONDS)).isTrue();
    }
  }

  @Test
  public void interruptedColdReaderDoesNotCancelOtherReadersHydration() throws Exception {
    StoredReference reference = new StoredReference(false);
    publish(reference);
    CountDownLatch finished = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread reader =
        new Thread(
            () -> {
              try (SkyValueReference.Lease ignored = walkable.acquireValue(key)) {
                failure.set(new AssertionError("Cold acquisition unexpectedly completed"));
              } catch (Throwable thrown) {
                failure.set(thrown);
              } finally {
                finished.countDown();
              }
            },
            "walkable-lease-interruption");
    reader.start();
    try {
      reference.requested.get(10, SECONDS);
      reader.interrupt();
      assertThat(finished.await(10, SECONDS)).isTrue();
      assertThat(failure.get()).isInstanceOf(InterruptedException.class);
      assertThat(reference.ready.isCancelled()).isFalse();
      assertThat(reference.readers()).isEqualTo(0);
      reference.restore();
      try (SkyValueReference.Lease lease = walkable.acquireValue(key)) {
        assertThat(lease.value()).isSameInstanceAs(reference.payload);
        assertThat(reference.readers()).isEqualTo(1);
      }
      assertThat(reference.readers()).isEqualTo(0);
    } finally {
      reference.restore();
      reader.interrupt();
      reader.join(SECONDS.toMillis(10));
      assertThat(reader.isAlive()).isFalse();
    }
  }

  @Test
  public void interruptionImmediatelyAfterPinAcquisitionClosesThatPin() throws Exception {
    StoredReference reference = new StoredReference(true);
    reference.interruptOnAcquire = true;
    publish(reference);
    try {
      assertThrows(InterruptedException.class, () -> walkable.acquireValue(key));
      assertThat(reference.readers()).isEqualTo(0);
      assertThat(reference.closes()).isEqualTo(1);
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void terminalHydrationFailurePreservesCauseWithoutLeakingPin() throws Exception {
    StoredReference reference = new StoredReference(false);
    publish(reference);
    IOException cause = new IOException("stored payload missing");
    reference.ready.setException(cause);
    SkyValueReference.UnavailableException failure =
        assertThrows(
            SkyValueReference.UnavailableException.class, () -> walkable.acquireValue(key));
    assertThat(failure).hasCauseThat().isSameInstanceAs(cause);
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void cancelledReadinessIsAnUnavailableValueRatherThanAMissingNode() throws Exception {
    StoredReference reference = new StoredReference(false);
    publish(reference);
    reference.ready.cancel(false);
    SkyValueReference.UnavailableException failure =
        assertThrows(
            SkyValueReference.UnavailableException.class, () -> walkable.acquireValue(key));
    assertThat(failure).hasCauseThat().isInstanceOf(CancellationException.class);
    assertThat(reference.readers()).isEqualTo(0);
  }

  @Test
  public void missingDirtyAndErrorOnlyNodesReturnNullWithoutHydrating() throws Exception {
    assertThat(walkable.acquireValue(key)).isNull();
    StoredReference reference = new StoredReference(false);
    NodeEntry entry = publish(reference);
    entry.markDirty(DirtyType.CHANGE);
    assertThat(walkable.acquireValue(key)).isNull();
    assertThat(reference.requested.isDone()).isFalse();
    graph.remove(key);
    publish(
        ValueWithMetadata.error(
            ErrorInfo.fromException(
                new ReifiedSkyFunctionException(
                    new GenericFunctionException(new SomeErrorException("expected"))),
                false),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER)));
    assertThat(walkable.acquireValue(key)).isNull();
  }

  @Test
  public void plainNativeAndDefaultGraphValuesPreserveExistingOwnership() throws Exception {
    StringValue value = new StringValue("plain");
    publish(value);
    try (SkyValueReference.Lease lease = walkable.acquireValue(key)) {
      assertThat(lease.value()).isSameInstanceAs(value);
      lease.close();
    }
    WalkableGraph fallback = mock(WalkableGraph.class, CALLS_REAL_METHODS);
    when(fallback.getValue(key)).thenReturn(value);
    try (SkyValueReference.Lease lease = fallback.acquireValue(key)) {
      assertThat(lease.value()).isSameInstanceAs(value);
      lease.close();
    }
    when(fallback.getValue(key)).thenReturn(null);
    assertThat(fallback.acquireValue(key)).isNull();
  }

  private NodeEntry publish(SkyValue value) throws Exception {
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, ImmutableList.of(key)).get(key);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(value, IntVersion.of(1), null);
    return entry;
  }

  private static final class StoredReference implements SkyValueReference {
    private final SkyValue payload = new StringValue("stored");
    private final SettableFuture<Void> requested = SettableFuture.create();
    private final SettableFuture<Void> ready = SettableFuture.create();
    private boolean resident;
    private int readers;
    private int closes;
    private boolean interruptOnAcquire;

    StoredReference(boolean resident) {
      this.resident = resident;
    }

    @Nullable
    @Override
    public synchronized Lease acquireResident() {
      if (!resident) {
        return null;
      }
      readers++;
      if (interruptOnAcquire) {
        Thread.currentThread().interrupt();
      }
      return new Lease() {
        private boolean closed;

        @Override
        public SkyValue value() {
          return payload;
        }

        @Override
        public void close() {
          synchronized (StoredReference.this) {
            if (!closed) {
              closed = true;
              readers--;
              closes++;
            }
          }
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      requested.set(null);
      return Futures.nonCancellationPropagating(ready);
    }

    void restore() {
      synchronized (this) {
        resident = true;
      }
      ready.set(null);
    }

    synchronized int readers() {
      return readers;
    }

    synchronized int closes() {
      return closes;
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}

    @Override
    public SkyValue readBlocking() {
      throw new AssertionError(
          "WalkableGraph lease must not use the short-lived compatibility read");
    }
  }
}
