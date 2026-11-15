// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** The original five raw-native observer gates, now through actual SQLite action paging. */
@RunWith(JUnit4.class)
public final class SkyWalkerRunfilesValuePagerTest extends NativeRunfilesIdentityObserverTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final ManualExecutor io = new ManualExecutor();
  private final ByteBudget budget = new ByteBudget(192L << 20);
  private SqliteCompletionStore store;
  private SkyWalkerActionValuePager pager;
  private FileSystem fileSystem;

  @Before
  public void createPager() throws Exception {
    var template = produce("filesystem", sharedArtifacts());
    fileSystem =
        template.value().getAllFileValues().keySet().iterator().next().getPath().getFileSystem();
    store =
        SqliteCompletionStore.open(
            temporary.getRoot().toPath().resolve("runfiles.db"), 16L << 20, 128);
    pager = new SkyWalkerActionValuePager(store, fileSystem, io, "runfiles-test", 1 << 20, budget);
    pager.configureRunfilesPaging(true, ImmutableList.of(CoreOptions.class));
  }

  @After
  public void closePager() throws Exception {
    if (pager != null) {
      pager.close();
      finishRetirement();
    }
    if (store != null) {
      store.close();
    }
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  private void finishRetirement() throws Exception {
    io.shutdown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (true) {
      io.runAll();
      try {
        pager.finishRetirement();
        return;
      } catch (IOException retiring) {
        // A Cleaner may already own this finite cleanup. Exercise the documented retry fence,
        // but never turn a retained cleanup error into a passing teardown.
        if (!retiring.getMessage().contains("still retiring")
            || retiring.getSuppressed().length != 0
            || System.nanoTime() >= deadline) {
          throw retiring;
        }
        Thread.sleep(1);
      }
    }
  }

  @Override
  protected Page encodeValue(ActionLookupData key, ActionExecutionValue value) throws Exception {
    var handle = pager.register(key, value);
    assertThat(handle).isNotNull();
    assertThat(handle.acquireResident()).isNull();
    var ready = handle.requestResident();
    assertThat(ready.isDone()).isFalse();
    io.runAll();
    ready.get(10, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isSameInstanceAs(value);
    }
    handle.graphPublished(key, IntVersion.of(1));
    assertThat(handle.tryEvict()).isTrue();
    return new Page(key, new byte[0], handle);
  }

  @Override
  protected ActionExecutionValue reload(Page page) throws Exception {
    var handle = (SkyWalkerActionValuePager.Handle) page.attachment();
    var ready = handle.requestResident();
    io.runAll();
    ready.get(10, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      return lease.value();
    }
  }

  @Test
  public void privateOriginalWaitsForDurabilityAndCancelledViewCannotCancelPublication()
      throws Exception {
    var produced = produce("gated", sharedArtifacts());
    var handle = pager.register(produced.key(), produced.value());
    var cancelled = handle.requestResident();
    var surviving = handle.requestResident();
    assertThat(cancelled.cancel(true)).isTrue();
    assertThat(surviving.isDone()).isFalse();
    assertThat(handle.acquireResident()).isNull();
    assertThat(handle.tryEvict()).isFalse();
    assertThrows(
        IllegalStateException.class, () -> handle.graphPublished(produced.key(), IntVersion.of(1)));
    assertThat(pager.snapshot().publications()).isEqualTo(0);
    io.runAll();
    surviving.get(10, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isSameInstanceAs(produced.value());
    }
    assertThat(pager.snapshot().publications()).isEqualTo(1);
    assertThat(pager.snapshot().failures()).isEqualTo(0);
  }

  @Test
  public void undersizedRootRejectsBeforeAuthorityOrWriterAdmission() throws Exception {
    var small = new ByteBudget(8L << 20);
    var disabled = new SkyWalkerActionValuePager(store, fileSystem, io, "small", 1 << 20, small);
    try {
      assertThat(
              assertThrows(
                  IOException.class,
                  () ->
                      disabled.configureRunfilesPaging(true, ImmutableList.of(CoreOptions.class))))
          .hasMessageThat()
          .contains("explicitly configured");
      assertThat(small.snapshot().usedBytes()).isEqualTo(0);
      assertThat(disabled.hasRunfilesAuthority()).isFalse();
      var produced = produce("off", sharedArtifacts());
      assertThat(disabled.register(produced.key(), produced.value())).isNull();
      assertThat(disabled.snapshot().unsupportedValues()).isEqualTo(1);
    } finally {
      disabled.close();
      disabled.finishRetirement();
    }
  }

  @Test
  public void pendingPublicationTicketsAreFiniteAndRetirementRefundsWaitingWork() throws Exception {
    for (int i = 0; i < 16; i++) {
      var produced = produce("pending" + i, sharedArtifacts());
      assertThat(pager.register(produced.key(), produced.value())).isNotNull();
    }
    var excess = produce("excess", sharedArtifacts());
    var rejected = pager.register(excess.key(), excess.value());
    assertThat(
            assertThrows(
                ExecutionException.class,
                () -> rejected.requestResident().get(1, TimeUnit.SECONDS)))
        .hasCauseThat()
        .hasMessageThat()
        .contains("ticket capacity");
    assertThat(pager.runfilesSnapshot().pages()).isEqualTo(0);
    pager.close();
    finishRetirement();
    assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
  }

  @Test
  public void failedStorePublicationNeverExposesOriginalAndRetiresIdentityPage() throws Exception {
    for (var point : SqliteCompletionStore.CommitPoint.values()) {
      store.setCommitHookForTesting(
          observed -> {
            if (observed == point) {
              throw new IllegalStateException("injected " + point);
            }
          });
      var produced = produce("failure" + point, sharedArtifacts());
      var handle = pager.register(produced.key(), produced.value());
      io.runAll();
      assertThrows(ExecutionException.class, () -> handle.durableReady().get(1, TimeUnit.SECONDS));
      assertThrows(SkyValueReference.UnavailableException.class, handle::acquireResident);
      assertThat(pager.runfilesSnapshot().pages()).isEqualTo(0);
      assertThat(handle.tryEvict()).isFalse();
      assertThat(pager.snapshot().pendingCleanupKeys()).isEqualTo(0);
      assertThat(pager.snapshot().cleanupFailures()).isEqualTo(0);
      assertThat(store.pinCountForTesting()).isEqualTo(0);
      store.setCommitHookForTesting(unused -> {});
    }
    assertThat(pager.snapshot().cleanupRemovals()).isEqualTo(1); // Uncertain AFTER_COMMIT row.
  }

  @Test
  public void diskGraphTransportRejectsBeforeCreatingADurableGraphOwner() throws Exception {
    var produced = produce("disk", sharedArtifacts());
    var page = encodeValue(produced.key(), produced.value());
    var handle = (SkyWalkerActionValuePager.Handle) page.attachment();
    pager.bindGraphDatabase(java.util.UUID.randomUUID());
    assertThat(
            assertThrows(
                ExecutionException.class,
                () ->
                    pager.retainForGraph(handle, pager.graphOwner(1, 1)).get(1, TimeUnit.SECONDS)))
        .hasCauseThat()
        .hasMessageThat()
        .contains("disk-graph transport");
    assertThat(reload(page).getRichArtifactData())
        .isSameInstanceAs(produced.value().getRichArtifactData());
  }

  @Test
  public void disabledNewRegistrationPreservesOldColdPages() throws Exception {
    var produced = produce("across-commands", sharedArtifacts());
    var page = encodeValue(produced.key(), produced.value());
    pager.detachRegistrationIndex();
    pager.configureRunfilesPaging(false, ImmutableList.of(CoreOptions.class));
    var next = produce("disabled-new", sharedArtifacts());
    assertThat(pager.register(next.key(), next.value())).isNull();
    assertThat(rich(reload(page))).isSameInstanceAs(rich(produced.value()));
  }

  @Test
  public void replacementRegistrationCannotRetireAnOlderLivePublication() throws Exception {
    var first = produce("replacement", sharedArtifacts());
    var oldPage = encodeValue(first.key(), first.value());
    var second = produce("replacement", sharedArtifacts());
    var nextPage = encodeValue(second.key(), second.value());
    assertThat(pager.find(first.key())).isSameInstanceAs(nextPage.attachment());
    assertThat(rich(reload(oldPage)).getRunfilesTree())
        .isSameInstanceAs(first.producer().getRunfilesTree());
    assertThat(rich(reload(nextPage)).getRunfilesTree())
        .isSameInstanceAs(second.producer().getRunfilesTree());
    assertThat(pager.runfilesSnapshot().pages()).isEqualTo(2);
    ((SkyWalkerActionValuePager.Handle) oldPage.attachment()).close();
    assertThat(pager.runfilesSnapshot().pages()).isEqualTo(1);
    assertThat(rich(reload(nextPage)).getRunfilesTree())
        .isSameInstanceAs(second.producer().getRunfilesTree());
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(0);
  }

  private static final class ManualExecutor implements Executor {
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private boolean shutdown;

    @Override
    public synchronized void execute(Runnable task) {
      if (shutdown) {
        throw new java.util.concurrent.RejectedExecutionException("test executor closed");
      }
      tasks.add(task);
    }

    synchronized void shutdown() {
      shutdown = true;
    }

    void runAll() {
      while (true) {
        Runnable task;
        synchronized (this) {
          task = tasks.poll();
        }
        if (task == null) {
          return;
        }
        task.run();
      }
    }
  }
}
