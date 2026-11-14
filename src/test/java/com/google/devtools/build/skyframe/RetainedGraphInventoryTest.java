// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.events.Event;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Real native graph entries; references make every semantic/lease read fail the test. */
@RunWith(JUnit4.class)
public final class RetainedGraphInventoryTest {
  private final InMemoryGraph graph = InMemoryGraph.create(/* usePooledInterning= */ false);

  private record Key(SkyFunctionName functionName, int id) implements SkyKey {
    @Override
    public String toString() {
      throw new AssertionError("Inventory must not stringify keys");
    }
  }

  private static class UnreadableReference implements SkyValueReference {
    @Override
    public Lease acquireResident() {
      throw new AssertionError("Inventory must not acquire a lease or alter handoff");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new AssertionError("Inventory must not request hydration");
    }

    @Override
    public SkyValue readBlocking() {
      throw new AssertionError("Inventory must not synchronously resolve values");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {}
  }

  private static final class ObservedReference extends UnreadableReference {
    private final Residency residency;

    ObservedReference(Residency residency) {
      this.residency = residency;
    }

    @Override
    public Residency residencyForDiagnostics() {
      return residency;
    }
  }

  @Test
  public void observesColdResidentUnavailableAndUnknownWithoutAnyValueRead() throws Exception {
    install("UNKNOWN", new UnreadableReference());
    for (var residency : SkyValueReference.Residency.values()) {
      install(residency.name() + "_EXPLICIT", new ObservedReference(residency));
    }
    var result = RetainedGraphInventory.capture(graph);
    assertThat(result.nodesVisited()).isEqualTo(5);
    assertThat(result.graphSizeBefore()).isEqualTo(5);
    assertThat(result.graphSizeAfter()).isEqualTo(5);
    assertThat(result.overflowNodes()).isEqualTo(0);
    assertThat(result.stateChangedDuringSampleNodes()).isEqualTo(0);
    assertThat(result.scanComplete()).isTrue();
    assertThat(result.scanNanos()).isAtLeast(0);
    assertThat(result.buckets().stream().map(count -> count.bucket().residency()).toList())
        .containsExactly("UNKNOWN", "UNKNOWN", "RESIDENT", "NONRESIDENT", "UNAVAILABLE");
    for (var count : result.buckets()) {
      assertThat(count.nodes()).isEqualTo(1);
      assertThat(count.bucket().reference()).isTrue();
      assertThat(count.bucket().lifecycle()).isEqualTo("DONE");
      assertThat(count.bucket().valueRole()).isEqualTo("CURRENT");
    }
  }

  @Test
  public void reportsDirtyRetainedValuesAndAbsentValuesSeparately() throws Exception {
    var dirty = install("DIRTY", new ObservedReference(SkyValueReference.Residency.NONRESIDENT));
    dirty.markDirty(NodeEntry.DirtyType.CHANGE);
    create("ABSENT", 0);
    var result = RetainedGraphInventory.capture(graph);
    var dirtyBucket =
        result.buckets().stream()
            .filter(count -> count.bucket().function().equals("DIRTY"))
            .findFirst()
            .orElseThrow()
            .bucket();
    assertThat(dirtyBucket.lifecycle()).isEqualTo("NEEDS_REBUILDING");
    assertThat(dirtyBucket.valueRole()).isEqualTo("LAST_BUILD");
    assertThat(dirtyBucket.metadata()).isEqualTo("UNKNOWN_LAST_BUILD");
    assertThat(dirtyBucket.residency()).isEqualTo("NONRESIDENT");
    var absent =
        result.buckets().stream()
            .filter(count -> count.bucket().function().equals("ABSENT"))
            .findFirst()
            .orElseThrow()
            .bucket();
    assertThat(absent.lifecycle()).isEqualTo("NOT_YET_EVALUATING");
    assertThat(absent.valueClass()).isEqualTo("<null>");
    assertThat(absent.valueRole()).isEqualTo("NONE");
    assertThat(absent.reference()).isFalse();
  }

  @Test
  public void reportsEveryOverflowNodeWithoutKeepingKeys() throws Exception {
    for (int i = 0; i < 20; i++) {
      var entry = create("FUNCTION_" + i, 0);
      entry.addReverseDepAndCheckIfDone(null);
      entry.markRebuilding();
      entry.setValue(new UnreadableReference(), IntVersion.of(1), null);
    }
    var result = RetainedGraphInventory.capture(graph, 3);
    assertThat(result.buckets()).hasSize(3);
    assertThat(result.nodesVisited()).isEqualTo(20);
    assertThat(result.overflowNodes()).isEqualTo(17);
    assertThat(
            result.buckets().stream().mapToLong(RetainedGraphInventory.BucketCount::nodes).sum()
                + result.overflowNodes())
        .isEqualTo(result.nodesVisited());
  }

  @Test
  public void aggregatesReferenceBearingNodesWithoutClaimingUniquePages() throws Exception {
    var reference = new UnreadableReference();
    for (int i = 0; i < 1000; i++) {
      var entry = create("SAME_REFERENCE", i);
      entry.addReverseDepAndCheckIfDone(null);
      entry.markRebuilding();
      entry.setValue(reference, IntVersion.of(1), null);
    }
    var result = RetainedGraphInventory.capture(graph, 1);
    assertThat(result.nodesVisited()).isEqualTo(1000);
    assertThat(result.buckets()).hasSize(1);
    assertThat(result.buckets().get(0).nodes()).isEqualTo(1000);
    assertThat(result.overflowNodes()).isEqualTo(0);
  }

  @Test
  public void unwrapsMetadataWithoutResolvingItsColdPayload() throws Exception {
    install(
        "EVENTS",
        ValueWithMetadata.normal(
            new UnreadableReference(),
            null,
            NestedSetBuilder.create(Order.STABLE_ORDER, Event.info("not retained by inventory"))));
    var result = RetainedGraphInventory.capture(graph);
    assertThat(result.buckets()).hasSize(1);
    var bucket = result.buckets().get(0).bucket();
    assertThat(bucket.metadata()).isEqualTo("WRAPPED_NO_ERROR");
    assertThat(bucket.reference()).isTrue();
    assertThat(bucket.valueClass()).isEqualTo(UnreadableReference.class.getName());
    assertThat(result.toJson()).doesNotContain("not retained by inventory");
  }

  @Test
  public void emptyWrapperDoesNotClaimRetainedEvents() throws Exception {
    var wrapped = ValueWithMetadata.wrapWithMetadata(new UnreadableReference());
    assertThat(wrapped.getTransitiveEvents().isEmpty()).isTrue();
    install("EMPTY_WRAPPER", wrapped);
    var result = RetainedGraphInventory.capture(graph);
    assertThat(result.buckets()).hasSize(1);
    assertThat(result.buckets().get(0).bucket().metadata()).isEqualTo("WRAPPED_NO_ERROR");
    assertThat(result.toJson()).doesNotContain("WRAPPED_EVENTS");
  }

  @Test
  public void unsupportedBackendDefaultSkipsEverySizeEntryAndValueRead() {
    var calls = new ArrayList<String>();
    var unsupported =
        (InMemoryGraph)
            Proxy.newProxyInstance(
                InMemoryGraph.class.getClassLoader(),
                new Class<?>[] {InMemoryGraph.class},
                (proxy, method, arguments) -> {
                  calls.add(method.getName());
                  if (method.getName().equals("supportsNonHydratingRawNodeInspection")) {
                    return InvocationHandler.invokeDefault(proxy, method, arguments);
                  }
                  throw new AssertionError(
                      "Unsupported backend must not be inspected: " + method.getName());
                });
    var result = RetainedGraphInventory.capture(unsupported);
    assertThat(calls).containsExactly("supportsNonHydratingRawNodeInspection");
    assertThat(result.status()).isEqualTo(RetainedGraphInventory.Status.UNSUPPORTED_BACKEND);
    assertThat(result.graphSizeBefore()).isEqualTo(-1);
    assertThat(result.graphSizeAfter()).isEqualTo(-1);
    assertThat(result.nodesVisited()).isEqualTo(0);
    assertThat(result.scanComplete()).isFalse();
    assertThat(result.buckets()).isEmpty();
    assertThat(result.toJson()).contains("\"status\":\"UNSUPPORTED_BACKEND\"");
  }

  @Test
  public void boundsMetadataStringsAndEscapesJsonWithoutCallingKeyToString() throws Exception {
    install("x".repeat(10000), new UnreadableReference());
    install("a\"b\\c\n\u0001", new UnreadableReference());
    var result = RetainedGraphInventory.capture(graph);
    assertThat(result.oversizedMetadataNodes()).isEqualTo(1);
    assertThat(result.buckets().stream().map(count -> count.bucket().function().length()).toList())
        .doesNotContain(10000);
    assertThat(result.toJson()).contains("a\\\"b\\\\c\\u000a\\u0001");
    assertThat(result.toJson()).doesNotContain("x".repeat(257));
    assertThat(result.toJson()).contains("\"semanticIdentityCoverage\":false");
    assertThat(result.toJson()).contains("\"requestClosure\":false");
    assertThat(result.toJson()).contains("\"distinctPageCount\":false");
  }

  @Test
  public void interruptionProducesExplicitPartialInventoryAndPreservesInterrupt() throws Exception {
    install("COLD", new UnreadableReference());
    Thread.currentThread().interrupt();
    try {
      var result = RetainedGraphInventory.capture(graph);
      assertThat(result.scanComplete()).isFalse();
      assertThat(result.nodesVisited()).isEqualTo(0);
      assertThat(result.graphSizeBefore()).isEqualTo(1);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void rejectsUnboundedAggregateLimits() {
    assertThrows(IllegalArgumentException.class, () -> RetainedGraphInventory.capture(graph, 0));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RetainedGraphInventory.capture(graph, RetainedGraphInventory.MAXIMUM_BUCKET_LIMIT + 1));
  }

  private InMemoryNodeEntry install(String function, SkyValue value) throws Exception {
    var entry = create(function, 0);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    entry.setValue(value, IntVersion.of(1), null);
    return entry;
  }

  private InMemoryNodeEntry create(String function, int id) throws Exception {
    SkyKey key = new Key(SkyFunctionName.createHermetic(function), id);
    return (InMemoryNodeEntry)
        graph.createIfAbsentBatch(null, QueryableGraph.Reason.OTHER, List.of(key)).get(key);
  }
}
