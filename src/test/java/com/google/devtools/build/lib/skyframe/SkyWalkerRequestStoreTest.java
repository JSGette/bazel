// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedSet;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.analysis.TopLevelArtifactContext;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.skyframe.SkyKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SkyWalkerRequestStoreTest {
  private static final BuildConfigurationKey CONFIGURATION =
      BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of()));
  private static final TopLevelArtifactContext ARTIFACTS =
      new TopLevelArtifactContext(false, ImmutableSortedSet.of("default"), false, false);
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Test
  public void admissionsAreExactOrderedAndCompletionsAreExternallyCommitted() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("invocation.sqlite");
    UUID id = UUID.randomUUID();
    try (var store = open(id, database)) {
      var expected = new ArrayList<BuildDriverKey>();
      for (int i = 0; i < 128; i++) {
        BuildDriverKey key = key("//pkg:t" + i, true);
        expected.add(key);
        assertThat(store.admit(key).get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(store.contains(key).get(10, TimeUnit.SECONDS)).isFalse();
        store.record(key).get(10, TimeUnit.SECONDS);
        assertThat(store.contains(key).get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(store.admit(key).get(10, TimeUnit.SECONDS)).isFalse();
      }
      assertThat(store.requestedKeys()).containsExactlyElementsIn(expected).inOrder();
      // A separate connection observes committed receipts; future completion is not just a
      // queued write or visibility on the writer's own connection.
      try (var reader = DriverManager.getConnection("jdbc:sqlite:" + database);
          var statement = reader.createStatement();
          var rows = statement.executeQuery("SELECT count(*) FROM admitted WHERE completed=1")) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getInt(1)).isEqualTo(128);
      }
    }
    assertThat(Files.exists(database)).isFalse();
    assertThat(Files.exists(database.resolveSibling("invocation.sqlite-wal"))).isFalse();
  }

  @Test
  public void explicitBitAndFixedContextArePartOfExactIdentity() throws Exception {
    try (var store = open(UUID.randomUUID(), temporary.getRoot().toPath().resolve("keys.sqlite"))) {
      BuildDriverKey explicit = key("//pkg:target", true);
      BuildDriverKey recursive = key("//pkg:target", false);
      assertThat(store.admit(explicit).get(10, TimeUnit.SECONDS)).isTrue();
      assertThat(store.admit(recursive).get(10, TimeUnit.SECONDS)).isTrue();
      store.record(explicit).get(10, TimeUnit.SECONDS);
      assertThat(store.contains(recursive).get(10, TimeUnit.SECONDS)).isFalse();
      assertThat(store.requestedKeys()).containsExactly(explicit, recursive).inOrder();
      var wrongOutputs =
          new TopLevelArtifactContext(false, ImmutableSortedSet.of("other"), false, false);
      assertThrows(
          IllegalStateException.class,
          () ->
              store.admit(
                  BuildDriverKey.ofConfiguredTarget(
                      explicit.getActionLookupKey(), wrongOutputs, true, false, false, false)));
      // Native BuildDriverKey equality omits these flags. The invocation adapter must validate
      // them independently instead of silently accepting a semantically different driver.
      assertThrows(
          IllegalStateException.class,
          () ->
              store.admit(
                  BuildDriverKey.ofConfiguredTarget(
                      explicit.getActionLookupKey(), ARTIFACTS, true, true, false, false)));
      assertThrows(
          IllegalStateException.class,
          () ->
              store.admit(
                  BuildDriverKey.ofConfiguredTarget(
                      explicit.getActionLookupKey(), ARTIFACTS, true, false, true, false)));
      assertThrows(
          IllegalStateException.class,
          () ->
              store.admit(
                  BuildDriverKey.ofConfiguredTarget(
                      explicit.getActionLookupKey(), ARTIFACTS, true, false, false, true)));
      var differentConfiguration =
          BuildConfigurationKey.create(
              BuildOptions.of(
                  ImmutableMap.of(Label.parseCanonicalUnchecked("//flags:mode"), "changed")));
      var differentTarget =
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonicalUnchecked("//pkg:target"))
              .setConfigurationKey(differentConfiguration)
              .build();
      assertThrows(
          IllegalStateException.class,
          () ->
              store.admit(
                  BuildDriverKey.ofConfiguredTarget(
                      differentTarget, ARTIFACTS, true, false, false, false)));
    }
  }

  @Test
  public void unadmittedCompletionFailsWithoutCreatingAReceipt() throws Exception {
    try (var store =
        open(UUID.randomUUID(), temporary.getRoot().toPath().resolve("missing.sqlite"))) {
      BuildDriverKey missing = key("//pkg:missing", true);
      assertThrows(ExecutionException.class, () -> store.record(missing).get(10, TimeUnit.SECONDS));
      assertThat(store.contains(missing).get(10, TimeUnit.SECONDS)).isFalse();
      assertThat(store.requestedKeys()).isEmpty();
    }
  }

  @Test
  public void oldCatalogIsRejectedAndNeverDeletedByFailedOwner() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("old.sqlite");
    Files.writeString(database, "old invocation must remain untouched");
    try (var store = create(UUID.randomUUID(), database)) {
      assertThrows(ExecutionException.class, () -> store.ready().get(10, TimeUnit.SECONDS));
    }
    assertThat(Files.readString(database)).isEqualTo("old invocation must remain untouched");
  }

  @Test
  public void claimIsOneUseAndCloseQuiescesPendingPublication() throws Exception {
    UUID id = UUID.randomUUID();
    Path database = temporary.getRoot().toPath().resolve("close.sqlite");
    SkyWalkerRequestStore store = create(id, database);
    store.ready().get(10, TimeUnit.SECONDS);
    assertThrows(IllegalStateException.class, () -> store.claim(UUID.randomUUID()));
    store.claim(id);
    assertThrows(IllegalStateException.class, () -> store.claim(id));
    var admitted = store.admit(key("//pkg:last", true));
    store.close();
    assertThat(admitted.get(10, TimeUnit.SECONDS)).isTrue();
    assertThat(store.isClosedForTesting()).isTrue();
    assertThat(Files.exists(database)).isFalse();
    assertThrows(
        ExecutionException.class,
        () -> store.contains(key("//pkg:last", true)).get(10, TimeUnit.SECONDS));
    store.close();
  }

  @Test
  public void failedCleanupRetainsOwnershipAndCanBeRetried() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("retry.sqlite");
    SkyWalkerRequestStore store = open(UUID.randomUUID(), database);
    var failOnce = new AtomicBoolean(true);
    store.setCleanupHookForTesting(
        () -> {
          if (failOnce.getAndSet(false)) {
            throw new IOException("injected cleanup failure");
          }
          return null;
        });
    assertThrows(IllegalStateException.class, store::close);
    assertThat(store.isClosedForTesting()).isFalse();
    assertThat(Files.exists(database)).isTrue();
    assertThrows(
        ExecutionException.class,
        () -> store.admit(key("//pkg:late", true)).get(10, TimeUnit.SECONDS));
    store.close();
    assertThat(store.isClosedForTesting()).isTrue();
    assertThat(Files.exists(database)).isFalse();
  }

  @Test
  public void resultOwnerRetainsUnfinishedStoreCleanupAndClosesAfterRetry() throws Exception {
    var request =
        new SkyWalkerRequest(List.of("//pkg:target"), PathFragment.EMPTY_FRAGMENT, 2, false, false);
    request.configure(CONFIGURATION, ARTIFACTS, false, false);
    request.prepareInvocation(temporary.getRoot().toPath(), List.of());
    var store = (SkyWalkerRequestStore) request.completionLedger();
    var owner = request.resultTargets();
    Path database = temporary.getRoot().toPath().resolve(request.invocationId() + ".sqlite");
    try {
      store.ready().get(10, TimeUnit.SECONDS);
      var failOnce = new AtomicBoolean(true);
      store.setCleanupHookForTesting(
          () -> {
            if (failOnce.getAndSet(false)) {
              throw new IOException("injected result-owner cleanup failure");
            }
            return null;
          });
      assertThrows(IllegalStateException.class, owner::close);
      assertThat(owner.isClosed()).isFalse();
      assertThat(store.isClosedForTesting()).isFalse();
      assertThat(Files.exists(database)).isTrue();
      owner.close();
      assertThat(owner.isClosed()).isTrue();
      assertThat(store.isClosedForTesting()).isTrue();
      assertThat(Files.exists(database)).isFalse();
    } finally {
      owner.close();
    }
  }

  @Test
  public void rewindCapabilityExcludesImmutableWorkspaceStatusAndControllerDependencies()
      throws Exception {
    var request =
        new SkyWalkerRequest(List.of("//pkg:target"), PathFragment.EMPTY_FRAGMENT, 2, false, false);
    BuildDriverKey driver = key("//pkg:target", true);
    var action = ActionLookupData.create(driver.getActionLookupKey(), 0);
    var status = ActionLookupData.create(driver.getActionLookupKey(), 1);
    var statusKeys = new ArrayList<SkyKey>(List.of(status));
    assertThat(request.allowsRewind(action)).isFalse();
    request.configure(CONFIGURATION, ARTIFACTS, false, false);
    request.prepareInvocation(temporary.getRoot().toPath(), statusKeys);
    try {
      ((SkyWalkerRequestStore) request.completionLedger()).ready().get(10, TimeUnit.SECONDS);
      statusKeys.clear();
      assertThat(request.allowsRewind(action)).isTrue();
      assertThat(request.allowsRewind(status)).isFalse();
      assertThat(request.allowsRewind(request)).isFalse();
      assertThat(request.allowsRewind(driver)).isFalse();
      assertThat(request.allowsRewind(driver.getActionLookupKey())).isFalse();
      assertThat(request.allowsRewind(CONFIGURATION)).isFalse();
    } finally {
      request.resultTargets().close();
    }
  }

  @Test
  public void largeWindowDoesNotPreallocateAWindowSizedQueue() throws Exception {
    UUID id = UUID.randomUUID();
    try (var store =
        new SkyWalkerRequestStore(
            id,
            temporary.getRoot().toPath().resolve("large-window.sqlite"),
            CONFIGURATION,
            ARTIFACTS,
            false,
            false,
            Integer.MAX_VALUE)) {
      store.ready().get(10, TimeUnit.SECONDS);
      store.claim(id);
      assertThat(store.admit(key("//pkg:small", true)).get(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private SkyWalkerRequestStore open(UUID id, Path path) throws Exception {
    SkyWalkerRequestStore store = create(id, path);
    store.ready().get(10, TimeUnit.SECONDS);
    store.claim(id);
    return store;
  }

  private static SkyWalkerRequestStore create(UUID id, Path path) {
    return new SkyWalkerRequestStore(id, path, CONFIGURATION, ARTIFACTS, false, false, 2);
  }

  private static BuildDriverKey key(String label, boolean explicit) {
    return BuildDriverKey.ofConfiguredTarget(
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked(label))
            .setConfigurationKey(CONFIGURATION)
            .build(),
        ARTIFACTS,
        explicit,
        false,
        false,
        false);
  }
}
