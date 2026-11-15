// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;

import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.NativeExecutionTrace.Event;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.WorkspaceStatusValue;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SkyWalkerNativeTimingRecorderTest {
  private static ActionLookupData action(String label) throws Exception {
    return ActionLookupData.create(
        ConfiguredTargetKey.builder().setLabel(Label.parseCanonical(label)).build(), 0);
  }

  @Test
  public void repeatedRequestsAndExactEqualityFieldsSurviveFreshReader() throws Exception {
    var bytes = new ByteArrayOutputStream();
    var owner =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonical("@@repo//p:ünicode"))
            .setConfigurationKey(BuildConfigurationKey.create(BuildOptions.builder().build()))
            .setExecutionPlatformLabel(Label.parseCanonical("@@platforms//cpu:x86_64"))
            .setShouldApplyRuleTransition(false)
            .build();
    var requested = ActionLookupData.createUnshareable(owner, 17);
    var selected = action("//other:winner");
    try (var trace = new SkyWalkerNativeTimingRecorder(bytes, "invocation")) {
      trace.requested(null, requested, false);
      trace.requested(selected, requested, false);
      trace.requested(selected, requested, false);
      trace.requested(selected, requested, true);
      trace.executionOwner(requested, selected);
      trace.action(
          Event.COMPUTE_ATTEMPT, ActionLookupData.create(WorkspaceStatusValue.BUILD_INFO_KEY, 0));
      trace.action(Event.ACTION_RESULT_ACCEPTED_FOR_PUBLICATION, requested);
      trace.action(Event.ACTION_GRAPH_VALUE_COMMITTED, requested);
    }
    var first = NativeTimingTestReader.read(bytes.toByteArray());
    var second = NativeTimingTestReader.read(bytes.toByteArray());
    assertThat(second).isEqualTo(first);
    assertThat(first.complete()).isTrue();
    assertThat(first.invocation()).isEqualTo("invocation");
    assertThat(first.clock()).isEqualTo("java.lang.System.nanoTime:JVM-local");
    assertThat(first.events().stream().map(NativeTimingTestReader.Observation::event).toList())
        .containsExactly(
            Event.ROOT_DEMAND,
            Event.DEPENDENCY_DEMAND,
            Event.DEPENDENCY_DEMAND,
            Event.DEPENDENCY_REGISTRATION,
            Event.EXECUTION_OWNER_SELECTION,
            Event.COMPUTE_ATTEMPT,
            Event.ACTION_RESULT_ACCEPTED_FOR_PUBLICATION,
            Event.ACTION_GRAPH_VALUE_COMMITTED)
        .inOrder();
    var identity = first.events().getFirst().identity();
    assertThat(identity.label()).containsExactly("repo", "p", "ünicode").inOrder();
    assertThat(identity.configuration())
        .isEqualTo(owner.getConfigurationKey().getOptions().checksum());
    assertThat(identity.platform()).containsExactly("platforms", "cpu", "x86_64").inOrder();
    assertThat(identity.transition()).isFalse();
    assertThat(identity.index()).isEqualTo(17);
    assertThat(identity.shareable()).isFalse();
    assertThat(first.events().get(4).identity()).isEqualTo(identity);
    assertThat(first.events().get(4).related().label())
        .containsExactly("", "other", "winner")
        .inOrder();
    assertThat(first.events().get(5).identity().kind()).isEqualTo(2);
    assertThat(first.events().get(6).identity()).isEqualTo(identity);
    assertThat(first.events().get(7).identity()).isEqualTo(identity);
    for (var event : first.events()) {
      // Only JVM-local deltas are meaningful; absolute nanoTime values may be negative.
      assertThat(event.nanos() - first.start()).isAtLeast(0);
      assertThat(first.end() - event.nanos()).isAtLeast(0);
    }
  }

  @Test
  public void completionEndpointsUseSameBoundedSlotsAndNewFormatVersion() throws Exception {
    var bytes = new ByteArrayOutputStream();
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "completion-overflow", 2, 512);
    var key = action("//p:t");
    trace.action(Event.ACTION_RESULT_ACCEPTED_FOR_PUBLICATION, key);
    trace.action(Event.ACTION_GRAPH_VALUE_COMMITTED, key);
    trace.action(Event.ACTION_GRAPH_VALUE_COMMITTED, key);
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("exhausted");
    var encoded = bytes.toByteArray();
    var observed = NativeTimingTestReader.read(encoded);
    assertThat(observed.complete()).isFalse();
    assertThat(observed.events()).hasSize(2);
    // The v5 reader contract consumes format 2. Old v4 bytes are never silently reinterpreted.
    java.nio.ByteBuffer.wrap(encoded).putInt(Integer.BYTES, 1);
    assertThrows(IOException.class, () -> NativeTimingTestReader.read(encoded));
  }

  @Test
  public void fullQueueInvalidatesInsteadOfSilentlyDropping() throws Exception {
    var bytes = new ByteArrayOutputStream();
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "queue", 1, 512);
    var key = action("//p:t");
    // Writer is deliberately not started, making saturation independent of scheduling.
    trace.action(Event.COMPUTE_ATTEMPT, key);
    trace.action(Event.COMPUTE_ATTEMPT, key);
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("exhausted");
    var read = NativeTimingTestReader.read(bytes.toByteArray());
    assertThat(read.complete()).isFalse();
    assertThat(read.events()).hasSize(1);
    assertThat(trace.isTerminal()).isTrue();
  }

  @Test
  public void oversizedIdentityFailsWithinFixedSlot() throws Exception {
    var bytes = new ByteArrayOutputStream();
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "oversize", 1, 128);
    trace.action(Event.COMPUTE_ATTEMPT, action("//p:" + "x".repeat(1024)));
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("fixed slot");
    var read = NativeTimingTestReader.read(bytes.toByteArray());
    assertThat(read.complete()).isFalse();
    assertThat(read.events()).isEmpty();
  }

  @Test
  public void unsupportedOwnerCannotCollideWithConfiguredTarget() throws Exception {
    var bytes = new ByteArrayOutputStream();
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "unsupported");
    trace.action(
        Event.COMPUTE_ATTEMPT, ActionLookupData.createUnshareable(mock(ActionLookupKey.class), 0));
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("owner type");
    assertThat(NativeTimingTestReader.read(bytes.toByteArray()).complete()).isFalse();
  }

  @Test
  public void nonvisibleRepositoryIsRejectedRatherThanCollapsedToItsName() throws Exception {
    var repo = RepositoryName.createUnvalidated("missing").toNonVisible(RepositoryName.MAIN);
    var label = Label.create(PackageIdentifier.create(repo, PathFragment.create("p")), "t");
    var key = ActionLookupData.create(ConfiguredTargetKey.builder().setLabel(label).build(), 0);
    var bytes = new ByteArrayOutputStream();
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "visibility");
    trace.action(Event.COMPUTE_ATTEMPT, key);
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("non-visible");
    assertThat(NativeTimingTestReader.read(bytes.toByteArray()).complete()).isFalse();
  }

  @Test
  public void malformedUtf16IsRejectedBeforeQueuePublication() throws Exception {
    var label = Label.createUnvalidated(PackageIdentifier.createInMainRepo("p"), "bad\ud800");
    var bytes = new ByteArrayOutputStream();
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "utf8");
    trace.action(
        Event.COMPUTE_ATTEMPT,
        ActionLookupData.create(ConfiguredTargetKey.builder().setLabel(label).build(), 0));
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("Malformed");
    assertThat(NativeTimingTestReader.read(bytes.toByteArray()).events()).isEmpty();
  }

  @Test
  public void failedWriteCannotProduceCompleteEvidence() throws Exception {
    var trace =
        new SkyWalkerNativeTimingRecorder(
            new OutputStream() {
              @Override
              public void write(int value) throws IOException {
                throw new IOException("write fault");
              }
            },
            "io");
    trace.action(Event.COMPUTE_ATTEMPT, action("//p:t"));
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("write fault");
    assertThat(trace.isTerminal()).isTrue();
  }

  @Test
  public void ambiguousCloseRemainsOwnedUntilSuccessfulRetryAndNeverBecomesQualified()
      throws Exception {
    var calls = new AtomicInteger();
    var bytes =
        new ByteArrayOutputStream() {
          @Override
          public void close() throws IOException {
            if (calls.incrementAndGet() <= 2) {
              throw new IOException("close fault");
            }
          }
        };
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "close");
    trace.action(Event.COMPUTE_ATTEMPT, action("//p:t"));
    assertThrows(IOException.class, trace::close); // Writer close and caller retry both fail.
    assertThat(calls.get()).isEqualTo(2);
    assertThat(trace.isTerminal()).isFalse();
    assertThrows(
        IOException.class, trace::close); // Resource drains; original evidence failure stays.
    assertThat(calls.get()).isEqualTo(3);
    assertThat(trace.isTerminal()).isTrue();
  }

  @Test(timeout = 60000)
  public void interruptedDrainKeepsOwnerAndReportsFailureAfterWriterFinishes() throws Exception {
    var writing = new CountDownLatch(1);
    var unblock = new CountDownLatch(1);
    var output =
        new ByteArrayOutputStream() {
          @Override
          public void write(byte[] bytes, int offset, int count) {
            writing.countDown();
            try {
              if (!unblock.await(30, TimeUnit.SECONDS)) {
                throw new AssertionError("Writer not released");
              }
            } catch (InterruptedException error) {
              throw new AssertionError(error);
            }
            super.write(bytes, offset, count);
          }
        };
    var trace = new SkyWalkerNativeTimingRecorder(output, "interrupted");
    var failure = new AtomicReference<Throwable>();
    var closer =
        new Thread(
            () -> {
              try {
                trace.close();
              } catch (Throwable error) {
                failure.set(error);
              }
            });
    closer.start();
    try {
      assertThat(writing.await(30, TimeUnit.SECONDS)).isTrue();
      closer.interrupt();
      closer.join(30000);
      assertThat(closer.isAlive()).isFalse();
      assertThat(failure.get()).isInstanceOf(IOException.class);
      assertThat(trace.isTerminal()).isFalse();
    } finally {
      unblock.countDown();
    }
    assertThrows(IOException.class, trace::close);
    assertThat(trace.isTerminal()).isTrue();
  }

  @Test
  public void lateEventDuringStreamCloseInvalidatesEvenAnAlreadyWrittenFooter() throws Exception {
    var owner = new AtomicReference<SkyWalkerNativeTimingRecorder>();
    var key = action("//p:t");
    var bytes =
        new ByteArrayOutputStream() {
          @Override
          public void close() {
            owner.get().action(Event.COMPUTE_ATTEMPT, key);
          }
        };
    var trace = new SkyWalkerNativeTimingRecorder(bytes, "late");
    owner.set(trace);
    assertThat(assertThrows(IOException.class, trace::close))
        .hasMessageThat()
        .contains("after command");
    assertThat(trace.isTerminal()).isTrue();
    // A footer in a partial stream is insufficient. The module publishes only after close succeeds.
    assertThat(NativeTimingTestReader.read(bytes.toByteArray()).complete()).isTrue();
  }
}
