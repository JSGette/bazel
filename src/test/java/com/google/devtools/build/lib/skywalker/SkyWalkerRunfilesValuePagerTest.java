// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionInputMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.actions.RunfilesTreeAction;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ActionInputMetadataProvider;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.sql.DriverManager;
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
    finishRetirement(pager, io);
  }

  private static void finishRetirement(
      SkyWalkerActionValuePager retiringPager, ManualExecutor executor) throws Exception {
    executor.shutdown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (true) {
      executor.runAll();
      try {
        retiringPager.finishRetirement();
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

  private record LargeSqlPage(
      SkyWalkerActionValuePager.Handle handle,
      byte[] nativeProxyDigest,
      WeakReference<ActionExecutionValue> envelope,
      WeakReference<RunfilesArtifactValue> rich,
      WeakReference<RunfilesTree> tree,
      WeakReference<Artifact> firstInput,
      WeakReference<Object[]> children) {}

  /** The helper frame owns the native producer and every original large closure reference. */
  private LargeSqlPage publishLargeSqlPage(SkyWalkerActionValuePager wide, ManualExecutor executor)
      throws Exception {
    var template = produce("wide-sql", sharedArtifacts());
    var sourceRoot = sharedArtifacts().toList().getFirst().getRoot();
    var files = ImmutableList.<Artifact>builderWithExpectedSize(1928);
    var inputMetadata = new ActionInputMap(1928);
    for (int i = 0; i < 1928; i++) {
      var input =
          new SourceArtifact(
              sourceRoot,
              PathFragment.create("wide/input%04d".formatted(i)),
              ArtifactOwner.NULL_OWNER);
      files.add(input);
      inputMetadata.put(
          input,
          FileArtifactValue.createForNormalFile(
              new byte[] {(byte) i, (byte) (i >>> 8)}, null, i + 1));
    }
    var inputs = files.build();
    Object[] shared = inputs.toArray();
    Object deep = shared;
    for (int i = 0; i < 56; i++) {
      deep = new Object[] {deep, inputs.getFirst()};
    }
    Object[] children = {shared, deep};
    var artifacts =
        NestedSet.<Artifact>forDeserialization(Order.COMPILE_ORDER, 59, children, null, 0);
    var cached = NestedSet.<Artifact>forDeserialization(Order.STABLE_ORDER, 59, children, null, 0);
    var runfiles =
        Runfiles.fromSerializationData(
            new Runfiles.SerializationData(
                "workspace",
                artifacts,
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                NestedSetBuilder.emptySet(Order.STABLE_ORDER),
                Runfiles.ConflictPolicy.WARN,
                cached));
    var originalTree = (RunfilesTreeImpl) rich(template.value()).getRunfilesTree();
    var tree =
        RunfilesTreeImpl.fromSerializationData(
            new RunfilesTreeImpl.SerializationData(
                originalTree.serializationData().execPath(),
                runfiles,
                null,
                null,
                false,
                true,
                originalTree.serializationData().runfileSymlinksMode()));
    var output = template.value().getAllFileValues().keySet().iterator().next();
    var producer =
        new RunfilesTreeAction(
            ActionsTestUtil.NULL_ACTION_OWNER, tree, tree.getArtifacts(), ImmutableSet.of(output));
    var original =
        (RunfilesArtifactValue)
            producer.reconstructRichDataOnActionCacheHit(
                new ActionInputMetadataProvider(inputMetadata));
    assertThat(original.getRunfilesTree()).isSameInstanceAs(tree);
    assertThat(original.serializationData().files()).containsExactlyElementsIn(inputs).inOrder();
    var value =
        ActionExecutionValue.create(
            ImmutableMap.of(output, FileArtifactValue.RUNFILES_TREE_MARKER),
            ImmutableMap.of(),
            original,
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    var handle = wide.register(template.key(), value);
    assertThat(handle).isNotNull();
    assertThat(handle.acquireResident()).isNull();
    executor.runAll();
    handle.durableReady().get(30, TimeUnit.SECONDS);
    try (var lease = handle.acquireResident()) {
      assertThat(lease.value()).isSameInstanceAs(value);
    }
    handle.graphPublished(template.key(), IntVersion.of(1));
    assertThat(handle.tryEvict()).isTrue();
    return new LargeSqlPage(
        handle,
        original.getMetadata().getDigest().clone(),
        new WeakReference<>(value),
        new WeakReference<>(original),
        new WeakReference<>(tree),
        new WeakReference<>(inputs.getFirst()),
        new WeakReference<>(children));
  }

  @Test
  public void wideSqliteRestores1928NativeInputsAfterProducerAndOriginalClosureGc()
      throws Exception {
    var profile = RunfilesAdmissionProfile.WIDE_CENSUS_V1;
    var wideBudget = new ByteBudget(profile.minimumRootBytes());
    var wideIo = new ManualExecutor();
    var database = temporary.getRoot().toPath().resolve("wide-runfiles.db");
    try (var wideStore = SqliteCompletionStore.open(database, 16L << 20, 128)) {
      var wide =
          new SkyWalkerActionValuePager(
              wideStore, fileSystem, wideIo, "wide-sql", 1 << 20, wideBudget);
      try {
        wide.configureRunfilesPaging(true, ImmutableList.of(CoreOptions.class), profile);
        var page = publishLargeSqlPage(wide, wideIo);
        var publication = wide.runfilesMeasurement().lastSuccessfulPublication();
        assertThat(publication.traversal().nodes()).isGreaterThan(3800);
        assertThat(publication.traversal().maximumDepth()).isEqualTo(62);
        assertThat(publication.serialization().memoReservations()).isGreaterThan(1928);
        // Inspect the actual durable SQLite rows independently of the handle's readiness future.
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
            var statement = connection.createStatement();
            var rows = statement.executeQuery("SELECT COUNT(*), MAX(length(data)) FROM chunks")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isAtLeast(2);
          assertThat(rows.getInt(2)).isEqualTo(publication.encodedBytes());
        }
        GcFinalization.awaitClear(page.envelope());
        GcFinalization.awaitClear(page.rich());
        GcFinalization.awaitClear(page.tree());
        GcFinalization.awaitClear(page.firstInput());
        GcFinalization.awaitClear(page.children());
        assertThat(wide.runfilesSnapshot().livePartitions()).isEqualTo(1);
        assertThat(page.handle().isResident()).isFalse();
        assertThat(wide.runfilesMeasurement().firstRestoredPages()).isEqualTo(0);
        var ready = page.handle().requestResident();
        assertThat(ready.isDone()).isFalse();
        wideIo.runAll();
        ready.get(30, TimeUnit.SECONDS);
        try (var lease = page.handle().acquireResident()) {
          var restored = rich(lease.value());
          assertThat(restored.getMetadata().getDigest()).isEqualTo(page.nativeProxyDigest());
          var data = restored.serializationData();
          assertThat(data.files()).hasSize(1928);
          for (int i = 0; i < 1928; i++) {
            assertThat(data.files().get(i).getExecPathString())
                .isEqualTo("wide/input%04d".formatted(i));
            assertThat(data.fileValues().get(i).getDigest())
                .isEqualTo(new byte[] {(byte) i, (byte) (i >>> 8)});
            assertThat(data.fileValues().get(i).getSize()).isEqualTo(i + 1);
          }
          var tree = (RunfilesTreeImpl) restored.getRunfilesTree();
          var runfiles = tree.serializationData().runfiles().serializationData();
          Object[] children = (Object[]) runfiles.artifacts().getChildren();
          Object deep = children[1];
          for (int i = 0; i < 56; i++) {
            deep = ((Object[]) deep)[0];
          }
          assertThat(deep).isSameInstanceAs(children[0]);
          assertThat(runfiles.cachedAllArtifacts().getChildren()).isSameInstanceAs(children);
          assertThat(((Object[]) deep)[0]).isSameInstanceAs(data.files().getFirst());
        }
        var measured = wide.runfilesMeasurement();
        assertThat(measured.profileDigest()).isEqualTo(profile.digest());
        assertThat(measured.committedPublications()).isEqualTo(1);
        assertThat(measured.committedRestores()).isEqualTo(1);
        assertThat(measured.firstRestoredPages()).isEqualTo(1);
        assertThat(measured.lastSuccessfulRestore().traversal().nodes())
            .isEqualTo(publication.traversal().nodes());
        assertThat(measured.lastSuccessfulRestore().serialization().allocationBytes())
            .isAtMost(profile.codecWorkBytes());
        assertThat(wide.runfilesTicketSnapshot().peak()).isEqualTo(1);
        assertThat(wide.snapshot().deserializations()).isEqualTo(1);
        assertThat(wide.snapshot().synchronousColdReads()).isEqualTo(0);
        assertThat(wide.snapshot().unsupportedValues()).isEqualTo(0);
        assertThat(wide.snapshot().failures()).isEqualTo(0);
        assertThat(wideBudget.snapshot().peakBytes()).isAtMost(profile.minimumRootBytes());
        System.out.println(
            "SKYWALKER_WIDE_SQLITE_ADMISSION "
                + measured
                + " tickets="
                + wide.runfilesTicketSnapshot()
                + " root="
                + wideBudget.snapshot());
      } finally {
        wide.close();
        finishRetirement(wide, wideIo);
      }
      assertThat(wide.runfilesSnapshot().budgetBytes()).isEqualTo(0);
      assertThat(wide.runfilesTicketSnapshot().current()).isEqualTo(0);
      assertThat(wide.snapshot().pendingCleanupKeys()).isEqualTo(0);
      assertThat(wide.snapshot().cleanupFailures()).isEqualTo(0);
      assertThat(wideBudget.snapshot().usedBytes()).isEqualTo(0);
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
    assertThat(pager.runfilesTicketSnapshot().current()).isEqualTo(16);
    assertThat(pager.runfilesTicketSnapshot().peak()).isEqualTo(16);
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
    assertThat(pager.runfilesTicketSnapshot().current()).isEqualTo(16);
    assertThat(pager.runfilesTicketSnapshot().peak()).isEqualTo(16);
    pager.close();
    finishRetirement();
    assertThat(pager.runfilesTicketSnapshot().current()).isEqualTo(0);
    assertThat(pager.runfilesTicketSnapshot().peak()).isEqualTo(16);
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
