// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.packages.OutputFile;
import com.google.devtools.build.lib.packages.util.PackageLoadingTestCase;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyValueReference;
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

/** Real native packages and SQLite; no live graph replacement or heap-budget claim. */
@RunWith(JUnit4.class)
public final class SkyWalkerPackageValuePagerTest extends PackageLoadingTestCase {
  private static final PackageIdentifier KEY = PackageIdentifier.createInMainRepo("pkg");
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final ManualExecutor executor = new ManualExecutor();
  private SqliteCompletionStore store;
  private SkyWalkerPackageValuePager pager;

  @Before
  public void createPager() throws Exception {
    store =
        SqliteCompletionStore.open(temporary.getRoot().toPath().resolve("pages.db"), 4 << 20, 128);
    pager =
        new SkyWalkerPackageValuePager(
            store,
            fileSystem,
            ruleClassProvider,
            executor,
            "native-package-unit",
            1 << 20,
            4 << 20);
    scratch.file(
        "pkg/BUILD",
        "genrule(name='generate', outs=['out'], cmd='true')",
        "filegroup(name='files', srcs=[':generate'])");
  }

  @After
  public void closePager() throws Exception {
    if (pager != null) {
      pager.close();
      executor.runAll();
    }
    if (store != null) {
      store.close();
    }
  }

  private PackageValue value() throws Exception {
    return new PackageValue(getTarget("//pkg:generate").getPackage());
  }

  @Test
  public void publicationAndLeaseGatesThenNativeHydrationKeepOwnedLabelIdentity() throws Exception {
    PackageValue original = value();
    var handle = checkNotNull(pager.register(KEY, original));
    assertThat(pager.register(KEY, original)).isSameInstanceAs(handle);
    assertThat(handle.tryEvict()).isFalse();
    var pin = checkNotNull(handle.acquireResident());
    executor.runAll();
    handle.durableReady().get(1, TimeUnit.SECONDS);
    assertThat(handle.tryEvict()).isFalse();
    handle.graphPublished(KEY, IntVersion.of(1));
    assertThat(handle.tryEvict()).isFalse();
    pin.close();
    pin.close();
    assertThrows(IllegalStateException.class, pin::value);
    assertThat(handle.tryEvict()).isTrue();
    assertThat(handle.residencyForDiagnostics()).isEqualTo(SkyValueReference.Residency.NONRESIDENT);
    var first = handle.requestResident();
    var cancelled = handle.requestResident();
    cancelled.cancel(true);
    executor.runAll();
    first.get(1, TimeUnit.SECONDS);
    assertThat(handle.tryEvict()).isFalse(); // Hydration-to-first-acquisition handoff.
    try (var lease = checkNotNull(handle.acquireResident())) {
      var restored = lease.value().getPackage();
      assertThat(restored).isNotSameInstanceAs(original.getPackage());
      assertThat(restored.getTarget("generate").getLabel())
          .isSameInstanceAs(original.getPackage().getTarget("generate").getLabel());
      assertThat(((OutputFile) restored.getTarget("out")).getGeneratingRule())
          .isSameInstanceAs(restored.getTarget("generate"));
      assertThat(restored.getTarget("files").getPackageoid()).isSameInstanceAs(restored);
    }
    assertThat(handle.tryEvict()).isTrue();
    assertThat(pager.snapshot().serializations()).isEqualTo(1);
    assertThat(pager.snapshot().deserializations()).isEqualTo(1);
    assertThat(pager.snapshot().labelTransferFailures()).isEqualTo(0);
  }

  @Test
  public void automaticPressureRunsAfterLabelLookupReadLockAndRetainsHandoff() throws Exception {
    var handle = checkNotNull(pager.register(KEY, value()));
    handle.graphPublished(KEY, IntVersion.of(1));
    var pin = checkNotNull(handle.acquireResident());
    executor.runAll();
    pager.setEncodedResidentTargetBytes(0);
    executor.runAll();
    assertThat(handle.isResident()).isTrue();
    var readLock =
        Label.getLabelInterner()
            .getLockForLabelLookup(Label.parseCanonicalUnchecked("//pkg:files"));
    readLock.lock();
    try {
      pin.close(); // Must only schedule; write-lock upgrade here would deadlock.
      assertThat(handle.isResident()).isTrue();
    } finally {
      readLock.unlock();
    }
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
    var ready = handle.requestResident();
    assertThat(ready.isDone()).isFalse();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    var before = pager.snapshot();
    assertThat(handle.residencyForDiagnostics()).isEqualTo(SkyValueReference.Residency.RESIDENT);
    assertThat(pager.snapshot()).isEqualTo(before); // A pure diagnostic must not consume handoff.
    assertThat(handle.tryEvict()).isFalse();
    checkNotNull(handle.acquireResident()).close();
    executor.runAll();
    assertThat(handle.isResident()).isFalse();
    assertThat(pager.snapshot().pressureEvictions()).isEqualTo(2);
  }

  @Test
  public void unsupportedPackageStaysUnwrappedAndReportsExactReason() throws Exception {
    scratch.overwriteFile(
        "pkg/BUILD", "filegroup(name='files')", "alias(name='generate', actual=':files')");
    assertThat(pager.register(KEY, value())).isNull();
    assertThat(pager.snapshot().unsupportedValues()).isEqualTo(1);
    assertThat(pager.unsupportedReasons())
        .containsKey("Unsupported native package: noncanonical/native rule class");
    assertThat(executor.work).isEmpty();
  }

  @Test
  public void detachedRegistrationDoesNotCloseLiveGenerationAndRetirementFailsExplicitly()
      throws Exception {
    var handle = checkNotNull(pager.register(KEY, value()));
    handle.graphPublished(KEY, IntVersion.of(1));
    executor.runAll();
    pager.detachRegistrationIndex();
    assertThat(pager.find(KEY)).isNull();
    assertThat(handle.tryEvict()).isTrue();
    var ready = handle.requestResident();
    assertThat(ready.isDone()).isFalse();
    executor.runAll();
    ready.get(1, TimeUnit.SECONDS);
    checkNotNull(handle.acquireResident()).close();
    handle.close();
    assertThat(handle.residencyForDiagnostics()).isEqualTo(SkyValueReference.Residency.UNAVAILABLE);
    assertThrows(SkyValueReference.UnavailableException.class, handle::acquireResident);
    assertThrows(ExecutionException.class, () -> handle.requestResident().get());
  }

  @Test
  public void wrongGraphKeyCannotAcknowledgePublication() throws Exception {
    var handle = checkNotNull(pager.register(KEY, value()));
    executor.runAll();
    assertThrows(
        IllegalArgumentException.class,
        () -> handle.graphPublished(PackageIdentifier.createInMainRepo("other"), IntVersion.of(1)));
    assertThat(handle.tryEvict()).isFalse();
  }

  @Test
  public void oversizedEncodedPackageRemainsResidentWithPublicationFailure() throws Exception {
    pager.close();
    executor.runAll();
    pager =
        new SkyWalkerPackageValuePager(
            store, fileSystem, ruleClassProvider, executor, "small-native-page", 1024, 131072);
    scratch.overwriteFile(
        "pkg/BUILD", "genrule(name='generate', outs=['out'], cmd='" + "x".repeat(4000) + "')");
    var handle = checkNotNull(pager.register(KEY, value()));
    handle.graphPublished(KEY, IntVersion.of(1));
    pager.setEncodedResidentTargetBytes(0);
    executor.runAll();
    assertThrows(ExecutionException.class, () -> handle.durableReady().get());
    assertThat(handle.isResident()).isTrue();
    assertThat(handle.tryEvict()).isFalse();
    assertThat(pager.snapshot().failures()).isEqualTo(1);
    checkNotNull(handle.acquireResident()).close();
  }

  private static final class ManualExecutor implements Executor {
    final ArrayDeque<Runnable> work = new ArrayDeque<>();

    @Override
    public void execute(Runnable task) {
      work.add(task);
    }

    void runAll() {
      int count = 0;
      while (!work.isEmpty()) {
        assertThat(++count).isLessThan(1000);
        work.remove().run();
      }
    }
  }
}
