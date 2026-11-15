// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.ClearState;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphNamespace;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphRecord;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphSequence;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.MutableGeneration;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SqliteCompletionStoreTest {
  private static final CandidateKey KEY =
      new CandidateKey("target://:real", "snapshot-1", "test-v1");
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  private static final Digest MUTABLE_NATIVE_KEY = new Digest("ac".repeat(32));

  /** Delegates all real SQL to SQLite; only the physical close boundary is faulted. */
  private static final class CloseFault implements SqliteCompletionStore.ConnectionFactory {
    final AtomicInteger attempts = new AtomicInteger();
    final AtomicInteger opens = new AtomicInteger();
    final int failures;
    final boolean closeBeforeFailure;
    Connection delegate;
    CountDownLatch entered;
    CountDownLatch release;

    CloseFault(int failures, boolean closeBeforeFailure) {
      this.failures = failures;
      this.closeBeforeFailure = closeBeforeFailure;
    }

    @Override
    public Connection open(Path path) throws SQLException {
      opens.incrementAndGet();
      delegate = DriverManager.getConnection("jdbc:sqlite:" + path);
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, args) -> {
                if (method.getName().equals("close")) {
                  int attempt = attempts.incrementAndGet();
                  if (entered != null) {
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) {
                      throw new SQLException("test close gate timed out");
                    }
                  }
                  if (attempt <= failures) {
                    if (closeBeforeFailure) {
                      delegate.close();
                    }
                    throw new SQLException("injected JDBC close failure " + attempt);
                  }
                }
                try {
                  return method.invoke(delegate, args);
                } catch (InvocationTargetException failure) {
                  throw failure.getCause();
                }
              });
    }
  }

  @Test
  public void failedPhysicalCloseKeepsOwnerAndRetriesSameConnection() throws Exception {
    for (boolean closeBeforeFailure : List.of(false, true)) {
      Path database =
          temporary.newFolder("close-" + closeBeforeFailure).toPath().resolve("store.db");
      var fault = new CloseFault(2, closeBeforeFailure);
      var store = SqliteCompletionStore.open(database, 1 << 20, 128, fault);
      try {
        var batch = store.newBatch();
        Digest value = batch.put(bytes("abandoned publication"), List.of());
        var ready = batch.complete(KEY, value, value);
        assertThat(store.pendingBytes().usedBytes()).isGreaterThan(0);
        for (int attempt = 1; attempt <= 2; attempt++) {
          IOException failure = assertThrows(IOException.class, store::close);
          assertThat(failure)
              .hasCauseThat()
              .hasMessageThat()
              .contains("injected JDBC close failure");
          assertThat(fault.attempts.get()).isEqualTo(attempt);
          assertThat(fault.delegate.isClosed()).isEqualTo(closeBeforeFailure);
          assertThrows(IOException.class, store::newBatch);
          assertThrows(IOException.class, () -> store.lookup(KEY));
          assertThrows(IOException.class, () -> open(database));
          assertThat(store.pendingBytes().usedBytes()).isEqualTo(0);
          assertThat(store.pinCountForTesting()).isEqualTo(0);
          assertThrows(ExecutionException.class, () -> ready.durableReady().get());
        }
        store.close();
        store.close();
        assertThat(fault.attempts.get()).isEqualTo(3);
        assertThat(fault.opens.get()).isEqualTo(1);
        assertThat(fault.delegate.isClosed()).isTrue();
        try (var reopened = open(database)) {
          assertThat(reopened.lookup(KEY)).isEmpty();
        }
      } finally {
        store.close();
      }
    }
  }

  @Test
  public void failedInitializationRetainsExactRetryableConnectionAndOwnerLock() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("failed-open.db");
    Class.forName("org.sqlite.JDBC");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var statement = db.createStatement()) {
      statement.execute("PRAGMA user_version=999");
    }
    var fault = new CloseFault(2, false);
    var failure =
        assertThrows(
            SqliteCompletionStore.OpenFailure.class,
            () -> SqliteCompletionStore.open(database, 1 << 20, 128, fault));
    try {
      assertThat(failure)
          .hasCauseThat()
          .hasMessageThat()
          .contains("unsupported completion-store version: 999");
      assertThat(failure.getSuppressed()).hasLength(1);
      assertThat(failure.getSuppressed()[0])
          .hasCauseThat()
          .hasMessageThat()
          .contains("injected JDBC close failure 1");
      var blockedOpen = new CloseFault(0, false);
      assertThrows(
          IOException.class, () -> SqliteCompletionStore.open(database, 1 << 20, 128, blockedOpen));
      assertThat(blockedOpen.opens.get()).isEqualTo(0);
      assertThrows(IOException.class, failure::close);
      assertThat(fault.delegate.isClosed()).isFalse();
      assertThat(failure.getSuppressed()).hasLength(1);
      assertThrows(
          IOException.class, () -> SqliteCompletionStore.open(database, 1 << 20, 128, blockedOpen));
      assertThat(blockedOpen.opens.get()).isEqualTo(0);
      failure.close();
      failure.close();
      assertThat(fault.delegate.isClosed()).isTrue();
      assertThat(fault.opens.get()).isEqualTo(1);
      assertThat(fault.attempts.get()).isEqualTo(3);
      // An ordinary initialization failure now reaches SQLite and retires its resources normally.
      assertThrows(
          IOException.class, () -> SqliteCompletionStore.open(database, 1 << 20, 128, blockedOpen));
      assertThat(blockedOpen.opens.get()).isEqualTo(1);
      assertThat(blockedOpen.delegate.isClosed()).isTrue();
    } finally {
      failure.close();
    }
  }

  @Test
  public void concurrentCloseDoesNotReportSuccessBeforePhysicalRetirement() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("concurrent-close.db");
    var fault = new CloseFault(0, false);
    fault.entered = new CountDownLatch(1);
    fault.release = new CountDownLatch(1);
    var store = SqliteCompletionStore.open(database, 1 << 20, 128, fault);
    try (var io = Executors.newSingleThreadExecutor()) {
      var retirement =
          io.submit(
              () -> {
                store.close();
                return null;
              });
      try {
        assertThat(fault.entered.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(assertThrows(IOException.class, store::close))
            .hasMessageThat()
            .contains("already running");
        assertThrows(IOException.class, () -> open(database));
        assertThrows(IOException.class, store::newBatch);
        assertThat(fault.delegate.isClosed()).isFalse();
      } finally {
        fault.release.countDown();
      }
      retirement.get(10, TimeUnit.SECONDS);
      store.close();
      assertThat(fault.attempts.get()).isEqualTo(1);
      try (var reopened = open(database)) {
        assertThat(reopened.lookup(KEY)).isEmpty();
      }
    } finally {
      fault.release.countDown();
      store.close();
    }
  }

  private static MutableGeneration stageMutable(
      SqliteCompletionStore.Batch batch,
      GraphNamespace namespace,
      long generation,
      CandidateKey key,
      String payload)
      throws IOException {
    Digest value = batch.put(bytes(payload), List.of());
    Digest certificate = batch.put(bytes("mutable-native-key-binding"), List.of(value));
    return new MutableGeneration(
        namespace, generation, MUTABLE_NATIVE_KEY, new Candidate(key, value, certificate));
  }

  private static MutableGeneration publishMutable(
      SqliteCompletionStore store, GraphNamespace namespace, CandidateKey key, String payload)
      throws Exception {
    store.registerGraphNamespace(namespace);
    long generation =
        store.reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1).firstInclusive();
    try (var batch = store.newBatch()) {
      MutableGeneration identity = stageMutable(batch, namespace, generation, key, payload);
      try (var ready = batch.completeMutable(identity, ClearState.NONE)) {
        batch.commit();
        assertThat(ready.durableReady().get()).isEqualTo(identity.candidate());
      }
      return identity;
    }
  }

  @Test
  public void mutablePublicationIsAtomicAndClearStateSurvivesReopenMonotonically()
      throws Exception {
    Path database = temporary.getRoot().toPath().resolve("mutable.db");
    var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    MutableGeneration identity;
    try (var store = open(database)) {
      store.registerGraphNamespace(namespace);
      long generation =
          store
              .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
              .firstInclusive();
      try (var batch = store.newBatch()) {
        identity = stageMutable(batch, namespace, generation, KEY, "full native value");
        try (var ready = batch.completeMutable(identity, ClearState.NONE)) {
          assertThat(store.lookup(KEY)).isEmpty();
          MutableGeneration exact = identity;
          assertThrows(IOException.class, () -> store.readClearState(exact));
          batch.commit();
          assertThat(ready.durableReady().get()).isEqualTo(identity.candidate());
          assertThat(store.readClearState(identity)).isEqualTo(ClearState.NONE);
          assertThat(store.advanceClearState(identity, ClearState.PACKAGES))
              .isEqualTo(ClearState.PACKAGES);
          assertThat(store.advanceClearState(identity, ClearState.NONE))
              .isEqualTo(ClearState.PACKAGES);
          assertThat(store.removeMutableGeneration(identity)).isFalse();
        }
      }
    }
    try (var store = open(database)) {
      assertThat(store.readClearState(identity)).isEqualTo(ClearState.PACKAGES);
      assertThat(store.advanceClearState(identity, ClearState.ALL)).isEqualTo(ClearState.ALL);
      assertThat(store.advanceClearState(identity, ClearState.PACKAGES)).isEqualTo(ClearState.ALL);
    }
    try (var store = open(database)) {
      assertThat(store.readClearState(identity)).isEqualTo(ClearState.ALL);
    }
  }

  @Test
  public void mutableBindingRejectsOrdinaryBypassesAndUnreservedOrChangedIdentities()
      throws Exception {
    var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(temporary.getRoot().toPath().resolve("mutable-bindings.db"))) {
      MutableGeneration identity = publishMutable(store, namespace, KEY, "original");
      assertThrows(IOException.class, () -> store.remove(KEY));
      assertThrows(IOException.class, () -> store.remove(identity.candidate()));
      try (var batch = store.newBatch();
          var ready =
              batch.complete(
                  KEY, identity.candidate().value(), identity.candidate().certificate())) {
        assertThrows(IOException.class, batch::commit);
        assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      }
      for (MutableGeneration changed :
          List.of(
              new MutableGeneration(
                  namespace, identity.generation() + 1, identity.nativeKey(), identity.candidate()),
              new MutableGeneration(
                  namespace,
                  identity.generation(),
                  new Digest("bc".repeat(32)),
                  identity.candidate()),
              new MutableGeneration(
                  new GraphNamespace(namespace.ownerEpoch(), UUID.randomUUID()),
                  identity.generation(),
                  identity.nativeKey(),
                  identity.candidate()),
              new MutableGeneration(
                  namespace,
                  identity.generation(),
                  identity.nativeKey(),
                  new Candidate(
                      KEY, new Digest("de".repeat(32)), identity.candidate().certificate())))) {
        assertThrows(IOException.class, () -> store.readClearState(changed));
        assertThrows(IOException.class, () -> store.advanceClearState(changed, ClearState.ALL));
        assertThrows(IOException.class, () -> store.removeMutableGeneration(changed));
        try (var batch = store.newBatch();
            var ready = batch.completeMutable(changed, ClearState.NONE)) {
          assertThrows(IOException.class, batch::commit);
          assertThrows(ExecutionException.class, () -> ready.durableReady().get());
        }
      }
      assertThat(store.readClearState(identity)).isEqualTo(ClearState.NONE);
      assertThat(store.pendingBytes().usedBytes()).isEqualTo(0);
      assertThat(store.pinCountForTesting()).isEqualTo(0);
    }
  }

  @Test
  public void mutableStateCannotBeAttachedToAnAlreadyPublishedOrdinaryCandidate() throws Exception {
    var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(temporary.getRoot().toPath().resolve("mutable-attach.db"))) {
      store.registerGraphNamespace(namespace);
      long generation =
          store
              .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
              .firstInclusive();
      MutableGeneration identity;
      try (var batch = store.newBatch()) {
        identity = stageMutable(batch, namespace, generation, KEY, "ordinary");
        try (var ready =
            batch.complete(KEY, identity.candidate().value(), identity.candidate().certificate())) {
          batch.commit();
          assertThat(ready.durableReady().get()).isEqualTo(identity.candidate());
        }
      }
      try (var batch = store.newBatch();
          var ready = batch.completeMutable(identity, ClearState.NONE)) {
        assertThrows(IOException.class, batch::commit);
        assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      }
      assertThrows(IOException.class, () -> store.readClearState(identity));
      assertThat(store.remove(identity.candidate())).isTrue();
    }
  }

  @Test
  public void ambiguousMutablePublicationRetryPreservesInterveningClearAndInitialMask()
      throws Exception {
    var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(temporary.getRoot().toPath().resolve("mutable-retry.db"))) {
      store.registerGraphNamespace(namespace);
      long generation =
          store
              .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
              .firstInclusive();
      MutableGeneration identity;
      store.setCommitHookForTesting(
          point -> {
            if (point == SqliteCompletionStore.CommitPoint.AFTER_COMMIT) {
              throw new IllegalStateException("ambiguous publication");
            }
          });
      try (var batch = store.newBatch()) {
        identity = stageMutable(batch, namespace, generation, KEY, "retry original");
        try (var ready = batch.completeMutable(identity, ClearState.NONE)) {
          assertThrows(IOException.class, batch::commit);
          assertThrows(ExecutionException.class, () -> ready.durableReady().get());
        }
      }
      store.setCommitHookForTesting(unused -> {});
      assertThat(store.advanceClearState(identity, ClearState.ALL)).isEqualTo(ClearState.ALL);
      try (var batch = store.newBatch();
          var ready = batch.completeMutable(identity, ClearState.NONE)) {
        batch.commit();
        assertThat(ready.durableReady().get()).isEqualTo(identity.candidate());
        assertThat(store.readClearState(identity)).isEqualTo(ClearState.ALL);
      }
      try (var batch = store.newBatch();
          var ready = batch.completeMutable(identity, ClearState.PACKAGES)) {
        assertThrows(IOException.class, batch::commit);
        assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      }
      assertThat(store.readClearState(identity)).isEqualTo(ClearState.ALL);
    }
  }

  @Test
  public void mutableRetirementKeepsPinsAndOwnersAndFencesRecreatedIdenticalCandidate()
      throws Exception {
    var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    Path database = temporary.getRoot().toPath().resolve("mutable-replacement.db");
    MutableGeneration original;
    MutableGeneration replacement;
    try (var store = open(database)) {
      original = publishMutable(store, namespace, KEY, "identical bytes");
      var owner =
          new GraphRecord(
              new GraphOwner(namespace.ownerEpoch(), 7, 9),
              original.candidate(),
              original.nativeKey(),
              bytes("identical bytes").length);
      store.retainGraphOwner(owner);
      assertThat(store.removeMutableGeneration(original)).isFalse();
      try (var pin = store.lookupGraphOwner(owner)) {
        assertThat(store.releaseGraphOwner(owner)).isTrue();
        assertThat(store.removeMutableGeneration(original)).isFalse();
        assertThat(pin.candidate()).isEqualTo(original.candidate());
      }
      assertThat(store.removeMutableGeneration(original)).isTrue();
      assertThat(store.removeMutableGeneration(original)).isFalse();
      assertThat(store.collectGarbage()).isEqualTo(2);
      replacement = publishMutable(store, namespace, KEY, "identical bytes");
      assertThat(replacement.candidate()).isEqualTo(original.candidate());
      assertThat(replacement.generation()).isGreaterThan(original.generation());
      assertThrows(IOException.class, () -> store.advanceClearState(original, ClearState.ALL));
      assertThat(store.removeMutableGeneration(original)).isFalse();
      try (var batch = store.newBatch();
          var ready = batch.completeMutable(original, ClearState.NONE)) {
        assertThrows(IOException.class, batch::commit);
        assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      }
      assertThat(store.readClearState(replacement)).isEqualTo(ClearState.NONE);
    }
    try (var store = open(database)) {
      assertThrows(IOException.class, () -> store.readClearState(original));
      assertThat(store.readClearState(replacement)).isEqualTo(ClearState.NONE);
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var statement = db.createStatement();
        var rows =
            statement.executeQuery("SELECT count(*),sum(retired) FROM mutable_generations")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getInt(1))
          .isEqualTo(2); // Explicit persistent tombstone cost, no bounded-disk claim.
      assertThat(rows.getInt(2)).isEqualTo(1);
    }
  }

  @Test
  public void mutableClearCommitFailuresRemainVisibleAndRetryOnlyMovesForward() throws Exception {
    for (var point : SqliteCompletionStore.GraphOwnerCommitPoint.values()) {
      var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      Path database = temporary.newFolder("mutable-update-" + point).toPath().resolve("store.db");
      try (var store = open(database)) {
        var identity = publishMutable(store, namespace, KEY, "mutable update");
        store.setClearStateCommitHookForTesting(
            reached -> {
              if (reached == point) {
                throw new IllegalStateException("injected clear commit " + point);
              }
            });
        assertThat(
                assertThrows(
                    IOException.class,
                    () -> store.advanceClearState(identity, ClearState.PACKAGES)))
            .hasCauseThat()
            .hasMessageThat()
            .contains("injected clear commit");
        assertThat(store.readClearState(identity))
            .isEqualTo(
                point == SqliteCompletionStore.GraphOwnerCommitPoint.AFTER_COMMIT
                    ? ClearState.PACKAGES
                    : ClearState.NONE);
        store.setClearStateCommitHookForTesting(unused -> {});
        assertThat(store.advanceClearState(identity, ClearState.PACKAGES))
            .isEqualTo(ClearState.PACKAGES);
        assertThat(store.advanceClearState(identity, ClearState.ALL)).isEqualTo(ClearState.ALL);
      }
    }
  }

  @Test
  public void malformedMutableStateAndMissingRowsCannotBecomeOrdinaryCandidates() throws Exception {
    for (String corruption :
        List.of(
            "clear_mask=2",
            "clear_mask=1.5",
            "clear_mask='bad'",
            "initial_mask=3",
            "retired=2",
            "retired=0.5",
            "state_hash='short'",
            "state_hash='" + "00".repeat(32) + "'",
            "native_key='" + "ed".repeat(32) + "'")) {
      Path database = temporary.newFolder().toPath().resolve("mutable-corrupt.db");
      var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      MutableGeneration identity;
      try (var store = open(database)) {
        identity = publishMutable(store, namespace, KEY, "corrupt");
      }
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
          var sql = db.createStatement()) {
        sql.execute("PRAGMA ignore_check_constraints=ON");
        assertThat(sql.executeUpdate("UPDATE mutable_generations SET " + corruption)).isEqualTo(1);
      }
      try (var store = open(database)) {
        assertThrows(IOException.class, () -> store.readClearState(identity));
        assertThrows(IOException.class, () -> store.advanceClearState(identity, ClearState.ALL));
        assertThrows(IOException.class, () -> store.removeMutableGeneration(identity));
        assertThrows(IOException.class, () -> store.remove(KEY));
        try (var batch = store.newBatch();
            var ready =
                batch.complete(
                    KEY, identity.candidate().value(), identity.candidate().certificate())) {
          assertThrows(IOException.class, batch::commit);
          assertThrows(ExecutionException.class, () -> ready.durableReady().get());
        }
      }
    }
    Path database = temporary.newFolder().toPath().resolve("mutable-missing.db");
    var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    MutableGeneration identity;
    try (var store = open(database)) {
      identity = publishMutable(store, namespace, KEY, "missing");
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var sql = db.createStatement()) {
      sql.execute("PRAGMA foreign_keys=OFF");
      assertThat(sql.executeUpdate("DELETE FROM mutable_generations")).isEqualTo(1);
    }
    try (var store = open(database)) {
      assertThrows(IOException.class, () -> store.readClearState(identity));
      assertThrows(IOException.class, () -> store.remove(KEY));
      try (var batch = store.newBatch();
          var ready = batch.completeMutable(identity, ClearState.NONE)) {
        assertThrows(IOException.class, batch::commit);
        assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      }
    }
  }

  @Test
  public void mutableMetadataIsAdmittedAndAbandonmentNeverCreatesState() throws Exception {
    var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(temporary.getRoot().toPath().resolve("mutable-admission.db"))) {
      store.registerGraphNamespace(namespace);
      long generation =
          store
              .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
              .firstInclusive();
      MutableGeneration identity;
      try (var batch = store.newBatch()) {
        identity = stageMutable(batch, namespace, generation, KEY, "abandoned");
        var ready = batch.completeMutable(identity, ClearState.ALL);
        batch.close();
        assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      }
      assertThrows(IOException.class, () -> store.readClearState(identity));
      assertThat(store.lookup(KEY)).isEmpty();
      assertThat(store.pendingBytes().usedBytes()).isEqualTo(0);
      assertThat(store.pinCountForTesting()).isEqualTo(0);
      var tiny = new ByteBudget(1);
      try (var batch = store.newBatch(tiny)) {
        assertThrows(IOException.class, () -> batch.completeMutable(identity, ClearState.NONE));
        assertThat(tiny.snapshot().usedBytes()).isEqualTo(0);
        assertThat(store.pinCountForTesting()).isEqualTo(0);
      }
    }
  }

  @Test
  public void everyInitialClearStateIsPreservedAndCannotBeResetByPublicationRetry()
      throws Exception {
    for (ClearState initial : ClearState.values()) {
      var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      try (var store = open(temporary.newFolder().toPath().resolve("mutable-initial.db"))) {
        store.registerGraphNamespace(namespace);
        long generation =
            store
                .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
                .firstInclusive();
        MutableGeneration identity;
        try (var batch = store.newBatch()) {
          identity = stageMutable(batch, namespace, generation, KEY, "initial state");
          try (var ready = batch.completeMutable(identity, initial)) {
            batch.commit();
            assertThat(ready.durableReady().get()).isEqualTo(identity.candidate());
          }
        }
        assertThat(store.readClearState(identity)).isEqualTo(initial);
        assertThat(store.advanceClearState(identity, ClearState.NONE)).isEqualTo(initial);
        assertThat(store.advanceClearState(identity, ClearState.ALL)).isEqualTo(ClearState.ALL);
        try (var batch = store.newBatch();
            var ready = batch.completeMutable(identity, initial)) {
          batch.commit();
          assertThat(ready.durableReady().get()).isEqualTo(identity.candidate());
        }
        assertThat(store.readClearState(identity)).isEqualTo(ClearState.ALL);
      }
    }
  }

  @Test
  public void mutablePublicationCrashCutpointsExposeBothCandidateAndStateOrNeither()
      throws Exception {
    for (var point : SqliteCompletionStore.CommitPoint.values()) {
      Path database = temporary.newFolder().toPath().resolve("mutable-crash.db");
      var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      crashMutable(database, namespace, "MUTABLE_PUBLISH", point.name());
      try (var store = open(database)) {
        var candidate = store.lookup(KEY);
        if (point == SqliteCompletionStore.CommitPoint.AFTER_COMMIT) {
          try (var pin = candidate.orElseThrow()) {
            var identity = new MutableGeneration(namespace, 1, MUTABLE_NATIVE_KEY, pin.candidate());
            assertThat(store.readClearState(identity)).isEqualTo(ClearState.NONE);
          }
        } else {
          assertThat(candidate).isEmpty();
          try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
              var sql = db.createStatement();
              var rows = sql.executeQuery("SELECT count(*) FROM mutable_generations")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(0);
          }
        }
      }
    }
  }

  @Test
  public void mutableClearAndRetirementCrashCutpointsNeverReviveClearedOrRetiredGeneration()
      throws Exception {
    for (String operation : List.of("MUTABLE_CLEAR", "MUTABLE_RETIRE")) {
      for (var point : SqliteCompletionStore.GraphOwnerCommitPoint.values()) {
        Path database = temporary.newFolder().toPath().resolve("mutable-state-crash.db");
        var namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
        MutableGeneration identity;
        try (var store = open(database)) {
          identity = publishMutable(store, namespace, KEY, "crash state");
        }
        crashMutable(database, namespace, operation, point.name());
        try (var store = open(database)) {
          boolean committed = point == SqliteCompletionStore.GraphOwnerCommitPoint.AFTER_COMMIT;
          if (operation.equals("MUTABLE_CLEAR")) {
            assertThat(store.readClearState(identity))
                .isEqualTo(committed ? ClearState.ALL : ClearState.NONE);
          } else if (committed) {
            assertThat(store.lookup(KEY)).isEmpty();
            assertThrows(IOException.class, () -> store.readClearState(identity));
            assertThat(store.removeMutableGeneration(identity)).isFalse();
          } else {
            assertThat(store.readClearState(identity)).isEqualTo(ClearState.NONE);
          }
        }
      }
    }
  }

  private void crashMutable(Path database, GraphNamespace namespace, String operation, String point)
      throws Exception {
    Path childTmp = temporary.newFolder().toPath();
    var builder =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:-UsePerfData",
                "-Djava.io.tmpdir=" + childTmp,
                "-cp",
                System.getProperty("java.class.path"),
                getClass().getName(),
                database.toString(),
                operation,
                point,
                namespace.ownerEpoch().toString(),
                namespace.graphDatabaseId().toString())
            .redirectErrorStream(true);
    builder.environment().put("TMPDIR", childTmp.toString());
    builder.environment().put("TMP", childTmp.toString());
    builder.environment().put("TEMP", childTmp.toString());
    var child = builder.start();
    assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(child.exitValue()).isEqualTo(73);
  }

  @Test
  public void stagedCopiesRetainProducerReservationUntilBatchReleasesThem() throws Exception {
    var budget = new ByteBudget(4096);
    var producer = budget.tryAcquire(4096);
    var staging = producer.subBudget(2048);
    try (var store = open(temporary.getRoot().toPath().resolve("borrowed.db"))) {
      var batch = store.newBatch(staging);
      batch.put(bytes("owned staged copy"), List.of());
      producer.close();
      assertThat(budget.snapshot().usedBytes()).isEqualTo(4096);
      assertThat(budget.tryAcquire(1)).isNull();
      assertThrows(
          IllegalStateException.class, () -> batch.put(bytes("late staged copy"), List.of()));
      batch.close();
      assertThat(staging.snapshot().usedBytes()).isEqualTo(0);
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
      batch.close();
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void readyBeforeCommitIsPinnedAndNotPublished() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("store.db");
    Digest digest;
    try (var store = open(database);
        var batch = store.newBatch()) {
      digest = batch.put(bytes("typed value"), List.of());
      var certificate = batch.put(bytes("source evidence"), List.of(digest));
      try (var ready = batch.complete(KEY, digest, certificate)) {
        assertThat(ready.semanticReady().value()).isEqualTo(digest);
        assertThat(ready.durableReady().isDone()).isFalse();
        assertThat(store.lookup(KEY)).isEmpty();
        assertThat(store.pendingBytes().usedBytes()).isGreaterThan(0);
        batch.commit();
        assertThat(ready.durableReady().get(1, TimeUnit.SECONDS)).isEqualTo(ready.semanticReady());
        assertThat(store.remove(KEY)).isFalse();
        assertThat(store.pendingBytes().usedBytes()).isEqualTo(0);
      }
    }
    try (var store = open(database);
        var pin = store.lookup(KEY).orElseThrow()) {
      var readBudget = new ByteBudget(1024);
      try (var chunk = store.read(pin.candidate().value(), readBudget)) {
        assertThat(StandardCharsets.UTF_8.decode(chunk.bytes()).toString())
            .isEqualTo("typed value");
        assertThat(readBudget.snapshot().usedBytes()).isGreaterThan(0);
      }
      assertThat(readBudget.snapshot().usedBytes()).isEqualTo(0);
      assertThat(pin.candidate().value()).isEqualTo(digest);
    }
  }

  @Test
  public void abandonmentReleasesBudgetAndFailsDurability() throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("store.db"))) {
      var batch = store.newBatch();
      var chunk = batch.put(bytes("uncommitted"), List.of());
      var ready = batch.complete(KEY, chunk, chunk);
      batch.close();
      assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      assertThat(store.pendingBytes().usedBytes()).isEqualTo(0);
      assertThat(store.lookup(KEY)).isEmpty();
      assertThat(store.collectGarbage()).isEqualTo(0);
    }
  }

  @Test
  public void graphOwnershipSurvivesHandlePinsAndReopenUntilExactRelease() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("graph.db");
    GraphRecord record;
    try (var store = open(database)) {
      record = graphRecord(store, new GraphOwner(UUID.randomUUID(), 10, 1));
      store.retainGraphOwner(record);
      store.retainGraphOwner(record);
      assertThat(store.pinCountForTesting()).isEqualTo(0);
      assertThat(store.remove(KEY)).isFalse();
      assertThat(store.collectGarbage()).isEqualTo(0);
    }
    try (var store = open(database)) {
      var reader = store.lookupGraphOwner(record);
      assertThat(store.releaseGraphOwner(record)).isTrue();
      assertThat(store.remove(KEY)).isFalse();
      assertThat(store.collectGarbage()).isEqualTo(0);
      reader.close();
      assertThat(store.remove(KEY)).isTrue();
      assertThat(store.collectGarbage()).isEqualTo(2);
    }
  }

  @Test
  public void exactRetirementCannotDeleteRecreatedCandidateUnderSameKey() throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("recreated.db"))) {
      var original = graphRecord(store, new GraphOwner(UUID.randomUUID(), 10, 1)).candidate();
      assertThat(store.remove(original)).isTrue();
      SqliteCompletionStore.Candidate replacement;
      try (var batch = store.newBatch()) {
        var digest = batch.put(bytes("replacement"), List.of());
        try (var ready = batch.complete(KEY, digest, digest)) {
          batch.commit();
          replacement = ready.semanticReady();
        }
      }
      assertThat(store.remove(original)).isFalse();
      try (var retained = store.lookup(KEY).orElseThrow()) {
        assertThat(retained.candidate()).isEqualTo(replacement);
      }
      assertThat(store.remove(replacement)).isTrue();
    }
  }

  @Test
  public void graphOwnerRejectsMismatchesAndStaleGenerationCannotReleaseReplacement()
      throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("owners.db"))) {
      UUID epoch = UUID.randomUUID();
      GraphRecord first = graphRecord(store, new GraphOwner(epoch, 11, 1));
      store.retainGraphOwner(first);
      var conflicting =
          new GraphRecord(
              first.owner(), first.candidate(), new Digest("ef".repeat(32)), first.encodedBytes());
      assertThrows(IOException.class, () -> store.retainGraphOwner(conflicting));
      assertThrows(IOException.class, () -> store.lookupGraphOwner(conflicting));
      assertThat(store.releaseGraphOwner(conflicting)).isFalse();
      var replacement =
          new GraphRecord(
              new GraphOwner(epoch, 11, 2),
              first.candidate(),
              first.nativeKey(),
              first.encodedBytes());
      store.retainGraphOwner(replacement);
      assertThat(store.releaseGraphOwner(first)).isTrue();
      assertThat(store.releaseGraphOwner(first)).isFalse();
      assertThat(store.remove(KEY)).isFalse();
      try (var ignored = store.lookupGraphOwner(replacement)) {
        var foreign =
            new GraphRecord(
                new GraphOwner(UUID.randomUUID(), 11, 2),
                replacement.candidate(),
                replacement.nativeKey(),
                replacement.encodedBytes());
        assertThrows(IOException.class, () -> store.lookupGraphOwner(foreign));
      }
      assertThat(store.releaseGraphOwner(replacement)).isTrue();
      assertThat(store.remove(KEY)).isTrue();
    }
  }

  @Test
  public void graphOwnerCommitCutpointsNeverPublishAnUncommittedDescriptor() throws Exception {
    for (var point : SqliteCompletionStore.GraphOwnerCommitPoint.values()) {
      Path database = temporary.newFolder(point.name()).toPath().resolve("store.db");
      GraphRecord record;
      try (var store = open(database)) {
        record = graphRecord(store, new GraphOwner(UUID.randomUUID(), 12, 1));
        store.setGraphOwnerCommitHookForTesting(
            reached -> {
              if (reached == point) {
                throw new IllegalStateException("injected graph owner commit failure");
              }
            });
        assertThrows(IOException.class, () -> store.retainGraphOwner(record));
      }
      try (var store = open(database)) {
        if (point == SqliteCompletionStore.GraphOwnerCommitPoint.BEFORE_COMMIT) {
          assertThrows(IOException.class, () -> store.lookupGraphOwner(record));
        } else {
          try (var ignored = store.lookupGraphOwner(record)) {
            assertThat(store.remove(KEY)).isFalse();
          }
          assertThat(store.releaseGraphOwner(record)).isTrue();
        }
        assertThat(store.remove(KEY)).isTrue();
      }
    }
  }

  @Test
  public void oldStoreFormatIsRejectedWithoutSilentlyAddingGraphOwnership() throws Exception {
    for (int oldVersion : List.of(1, 2, 3)) {
      Path database = temporary.getRoot().toPath().resolve("old-format-" + oldVersion + ".db");
      try (var store = open(database)) {}
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
          var statement = db.createStatement()) {
        statement.execute("DROP TABLE graph_namespaces");
        statement.execute("PRAGMA user_version=" + oldVersion);
      }
      assertThrows(IOException.class, () -> open(database));
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
          var statement = db.createStatement();
          var rows =
              statement.executeQuery(
                  "SELECT count(*) FROM sqlite_master WHERE name='graph_namespaces'")) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getInt(1)).isEqualTo(0);
      }
    }
  }

  @Test
  public void graphNamespaceAndIndependentSequenceFloorsSurviveReopen() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("namespace.db");
    GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(database)) {
      store.registerGraphNamespace(namespace);
      store.registerGraphNamespace(namespace);
      assertThat(store.lookupGraphNamespace(namespace.graphDatabaseId())).hasValue(namespace);
      assertThat(store.lookupGraphNamespace(UUID.randomUUID())).isEmpty();
      assertThrows(
          IOException.class,
          () ->
              store.registerGraphNamespace(
                  new GraphNamespace(namespace.ownerEpoch(), UUID.randomUUID())));
      assertThrows(
          IOException.class,
          () ->
              store.registerGraphNamespace(
                  new GraphNamespace(UUID.randomUUID(), namespace.graphDatabaseId())));
      assertThat(store.reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 3))
          .isEqualTo(new SqliteCompletionStore.GraphSequenceRange(1, 3));
      assertThat(store.reserveGraphSequence(namespace, GraphSequence.EVALUATION_VERSION, 7))
          .isEqualTo(new SqliteCompletionStore.GraphSequenceRange(1, 7));
    }
    try (var store = open(database)) {
      GraphNamespace recovered =
          store.lookupGraphNamespace(namespace.graphDatabaseId()).orElseThrow();
      assertThat(recovered).isEqualTo(namespace);
      assertThat(store.graphSequenceHighWater(recovered, GraphSequence.PAYLOAD_GENERATION))
          .isEqualTo(3);
      assertThat(store.graphSequenceHighWater(recovered, GraphSequence.EVALUATION_VERSION))
          .isEqualTo(7);
      assertThat(store.reserveGraphSequence(recovered, GraphSequence.PAYLOAD_GENERATION, 2))
          .isEqualTo(new SqliteCompletionStore.GraphSequenceRange(4, 5));
      assertThat(store.reserveGraphSequence(recovered, GraphSequence.EVALUATION_VERSION, 1))
          .isEqualTo(new SqliteCompletionStore.GraphSequenceRange(8, 8));
      assertThat(store.reserveGraphSequence(recovered, GraphSequence.EVALUATION_VERSION, 100, 2))
          .isEqualTo(new SqliteCompletionStore.GraphSequenceRange(101, 102));
      assertThat(store.reserveGraphSequence(recovered, GraphSequence.EVALUATION_VERSION, 10, 1))
          .isEqualTo(new SqliteCompletionStore.GraphSequenceRange(103, 103));
      assertThrows(
          IOException.class,
          () -> store.reserveGraphSequence(recovered, GraphSequence.PAYLOAD_GENERATION, 0));
      assertThrows(
          IOException.class,
          () -> store.reserveGraphSequence(recovered, GraphSequence.PAYLOAD_GENERATION, 1_000_001));
      assertThrows(
          IOException.class,
          () ->
              store.graphSequenceHighWater(
                  new GraphNamespace(namespace.ownerEpoch(), UUID.randomUUID()),
                  GraphSequence.EVALUATION_VERSION));
    }
  }

  @Test
  public void graphSequenceAmbiguousCommitBurnsRangeAndOverflowNeverWraps() throws Exception {
    for (var point : SqliteCompletionStore.GraphOwnerCommitPoint.values()) {
      Path database = temporary.newFolder("sequence-" + point).toPath().resolve("store.db");
      GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      try (var store = open(database)) {
        store.registerGraphNamespace(namespace);
        store.setGraphSequenceCommitHookForTesting(
            reached -> {
              if (reached == point) {
                throw new IllegalStateException("injected sequence commit failure");
              }
            });
        assertThrows(
            IOException.class,
            () -> store.reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 4));
      }
      try (var store = open(database)) {
        long prior = point == SqliteCompletionStore.GraphOwnerCommitPoint.AFTER_COMMIT ? 4 : 0;
        assertThat(store.graphSequenceHighWater(namespace, GraphSequence.PAYLOAD_GENERATION))
            .isEqualTo(prior);
        assertThat(store.reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1))
            .isEqualTo(new SqliteCompletionStore.GraphSequenceRange(prior + 1, prior + 1));
      }
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
          var update = db.prepareStatement("UPDATE graph_namespaces SET payload_high_water=?")) {
        update.setLong(1, Long.MAX_VALUE - 1);
        update.executeUpdate();
      }
      try (var store = open(database)) {
        assertThat(store.reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1))
            .isEqualTo(
                new SqliteCompletionStore.GraphSequenceRange(Long.MAX_VALUE, Long.MAX_VALUE));
        assertThrows(
            IOException.class,
            () -> store.reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1));
        assertThat(store.graphSequenceHighWater(namespace, GraphSequence.PAYLOAD_GENERATION))
            .isEqualTo(Long.MAX_VALUE);
      }
    }
  }

  @Test
  public void graphOwnerEnumerationBoundsBothRowsAndUtf8DescriptorBytes() throws Exception {
    GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(temporary.getRoot().toPath().resolve("owner-pages.db"))) {
      CandidateKey largeKey =
          new CandidateKey("ß".repeat(4096), "文".repeat(4096), "x".repeat(4096));
      GraphRecord first =
          graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 1, 1), largeKey);
      for (int i = 1; i <= 83; i++) {
        store.retainGraphOwner(
            new GraphRecord(
                new GraphOwner(namespace.ownerEpoch(), i, 1),
                first.candidate(),
                first.nativeKey(),
                first.encodedBytes()));
      }
      assertThat(store.graphOwnerPage(namespace, Optional.empty(), 3, 256 * 1024).records())
          .hasSize(3);
      int pageBudget = first.descriptorBytes() * 2;
      Optional<GraphOwner> after = Optional.empty();
      int seen = 0;
      while (true) {
        var page = store.graphOwnerPage(namespace, after, 32, pageBudget);
        assertThat(page.records().size()).isAtMost(2);
        assertThat(page.descriptorBytes()).isAtMost(pageBudget);
        assertThat(page.descriptorBytes())
            .isEqualTo(page.records().stream().mapToInt(GraphRecord::descriptorBytes).sum());
        if (page.records().isEmpty()) {
          break;
        }
        for (GraphRecord record : page.records()) {
          assertThat(record.owner().nodeIncarnation()).isEqualTo(++seen);
        }
        after = Optional.of(page.records().getLast().owner());
      }
      assertThat(seen).isEqualTo(83);
      assertThrows(
          IOException.class,
          () -> store.graphOwnerPage(namespace, Optional.empty(), 33, 256 * 1024));
      assertThrows(
          IOException.class,
          () -> store.graphOwnerPage(namespace, Optional.empty(), 1, first.descriptorBytes() - 1));
      assertThrows(
          IOException.class,
          () -> store.graphOwnerPage(namespace, Optional.empty(), 1, 256 * 1024 + 1));
      assertThrows(
          IOException.class,
          () ->
              store.graphOwnerPage(
                  namespace, Optional.of(new GraphOwner(UUID.randomUUID(), 1, 1)), 1, pageBudget));
      assertThat(store.pinCountForTesting()).isEqualTo(0);
    }
  }

  @Test
  public void targetedNamespaceReconciliationPreservesInstalledReplacementAndReaderPin()
      throws Exception {
    GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(temporary.getRoot().toPath().resolve("reconcile.db"))) {
      GraphRecord abandoned =
          graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 1, 1), KEY);
      GraphRecord installed =
          new GraphRecord(
              new GraphOwner(namespace.ownerEpoch(), 1, 2),
              abandoned.candidate(),
              abandoned.nativeKey(),
              abandoned.encodedBytes());
      store.retainGraphOwner(abandoned);
      store.retainGraphOwner(installed);
      var reader = store.lookupGraphOwner(abandoned);
      assertThat(store.releaseGraphOwner(namespace, abandoned)).isTrue();
      assertThat(store.releaseGraphOwner(namespace, abandoned)).isFalse();
      assertThat(store.remove(abandoned.candidate())).isFalse();
      assertThat(store.graphOwnerPage(namespace, Optional.empty(), 32, 65536).records())
          .containsExactly(installed);
      try (var retained = store.lookupGraphOwner(installed)) {
        assertThat(retained.candidate()).isEqualTo(installed.candidate());
      }
      assertThrows(
          IOException.class,
          () ->
              store.releaseGraphOwner(
                  new GraphNamespace(namespace.ownerEpoch(), UUID.randomUUID()), installed));
      var foreign =
          new GraphRecord(
              new GraphOwner(UUID.randomUUID(), 1, 2),
              installed.candidate(),
              installed.nativeKey(),
              installed.encodedBytes());
      assertThrows(IOException.class, () -> store.releaseGraphOwner(namespace, foreign));
      // Even after the installed graph itself retires, the earlier reader still owns its pin.
      assertThat(store.releaseGraphOwner(namespace, installed)).isTrue();
      assertThat(store.remove(installed.candidate())).isFalse();
      try (var chunk = store.read(reader.candidate().value(), new ByteBudget(4096))) {
        assertThat(StandardCharsets.UTF_8.decode(chunk.bytes()).toString())
            .isEqualTo("graph-owned payload");
      }
      reader.close();
      assertThat(store.remove(installed.candidate())).isTrue();
    }
  }

  @Test
  public void unregisteredOwnerAndMalformedOwnerPageFailClosed() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("bad-owner.db");
    GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(database)) {
      GraphRecord registered =
          graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 1, 1), KEY);
      GraphRecord unknown =
          new GraphRecord(
              new GraphOwner(UUID.randomUUID(), 1, 1),
              registered.candidate(),
              registered.nativeKey(),
              registered.encodedBytes());
      assertThrows(IOException.class, () -> store.retainGraphOwner(unknown));
      store.retainGraphOwner(registered);
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var update = db.prepareStatement("UPDATE graph_owners SET native_key=?")) {
      update.setString(1, "x".repeat(1 << 20));
      update.executeUpdate();
    }
    try (var store = open(database)) {
      assertThat(
              assertThrows(
                  IOException.class,
                  () -> store.graphOwnerPage(namespace, Optional.empty(), 32, 256 * 1024)))
          .hasMessageThat()
          .contains("digest binding length");
    }
  }

  private record InvalidOwnerNumber(String column, String sqlValue) {}

  @Test
  public void ownerNumericConstraintsAndPagedReadsRejectCorruptionWithoutCoercion()
      throws Exception {
    int scenario = 0;
    for (InvalidOwnerNumber invalid :
        List.of(
            new InvalidOwnerNumber("incarnation", "-2"),
            new InvalidOwnerNumber("incarnation", "-1"),
            new InvalidOwnerNumber("incarnation", "1.5"),
            new InvalidOwnerNumber("incarnation", "'not-an-integer'"),
            new InvalidOwnerNumber("incarnation", "x'01'"),
            new InvalidOwnerNumber("generation", "-2"),
            new InvalidOwnerNumber("generation", "1.5"),
            new InvalidOwnerNumber("generation", "'not-an-integer'"),
            new InvalidOwnerNumber("generation", "x'01'"),
            new InvalidOwnerNumber("encoded_bytes", "0"),
            new InvalidOwnerNumber("encoded_bytes", "-1"),
            new InvalidOwnerNumber("encoded_bytes", "67108865"),
            new InvalidOwnerNumber("encoded_bytes", "9223372036854775807"),
            new InvalidOwnerNumber("encoded_bytes", "1.5"),
            new InvalidOwnerNumber("encoded_bytes", "'not-an-integer'"),
            new InvalidOwnerNumber("encoded_bytes", "x'01'"))) {
      Path database =
          temporary.newFolder("invalid-owner-number-" + scenario++).toPath().resolve("store.db");
      GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      try (var store = open(database)) {
        store.retainGraphOwner(
            graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 1, 1), KEY));
      }
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
          var statement = db.createStatement()) {
        String corruption =
            "UPDATE graph_owners SET " + invalid.column() + "=" + invalid.sqlValue();
        assertThrows(SQLException.class, () -> statement.executeUpdate(corruption));
        // Simulate damaged or older unconstrained metadata. Read validation must remain necessary
        // even when the current schema prevents this value from being written normally.
        statement.execute("PRAGMA ignore_check_constraints=ON");
        assertThat(statement.executeUpdate(corruption)).isEqualTo(1);
      }
      try (var store = open(database)) {
        // In particular, negative incarnations must not disappear below an artificial first cursor,
        // and REAL values must not truncate into apparently valid identities or payload lengths.
        assertThat(
                assertThrows(
                    IOException.class,
                    () -> store.graphOwnerPage(namespace, Optional.empty(), 1, 65536)))
            .hasMessageThat()
            .contains("invalid graph owner");
      }
    }
  }

  @Test
  public void laterOwnerPageRejectsFractionalCursorInsteadOfReturningItRepeatedly()
      throws Exception {
    Path database = temporary.getRoot().toPath().resolve("fractional-owner-page.db");
    GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    GraphRecord first;
    try (var store = open(database)) {
      first = graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 1, 1), KEY);
      store.retainGraphOwner(first);
      store.retainGraphOwner(
          new GraphRecord(
              new GraphOwner(namespace.ownerEpoch(), 2, 1),
              first.candidate(),
              first.nativeKey(),
              first.encodedBytes()));
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var statement = db.createStatement()) {
      statement.execute("PRAGMA ignore_check_constraints=ON");
      assertThat(
              statement.executeUpdate(
                  "UPDATE graph_owners SET incarnation=2.5 WHERE incarnation=2"))
          .isEqualTo(1);
    }
    try (var store = open(database)) {
      var page = store.graphOwnerPage(namespace, Optional.empty(), 1, 65536);
      assertThat(page.records()).containsExactly(first);
      assertThat(
              assertThrows(
                  IOException.class,
                  () -> store.graphOwnerPage(namespace, Optional.of(first.owner()), 1, 65536)))
          .hasMessageThat()
          .contains("invalid graph owner numeric");
    }
  }

  @Test
  public void ownerPagesIncludeZeroAndMaximumIntegerIdentityBoundaries() throws Exception {
    GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
    try (var store = open(temporary.getRoot().toPath().resolve("owner-boundaries.db"))) {
      GraphRecord first =
          graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 0, 0), KEY);
      List<GraphOwner> owners =
          List.of(
              first.owner(),
              new GraphOwner(namespace.ownerEpoch(), 0, Long.MAX_VALUE),
              new GraphOwner(namespace.ownerEpoch(), Long.MAX_VALUE, 0),
              new GraphOwner(namespace.ownerEpoch(), Long.MAX_VALUE, Long.MAX_VALUE));
      for (GraphOwner owner : owners) {
        store.retainGraphOwner(
            new GraphRecord(owner, first.candidate(), first.nativeKey(), first.encodedBytes()));
      }
      Optional<GraphOwner> after = Optional.empty();
      for (GraphOwner owner : owners) {
        var page = store.graphOwnerPage(namespace, after, 1, first.descriptorBytes());
        assertThat(page.records()).hasSize(1);
        assertThat(page.records().getFirst().owner()).isEqualTo(owner);
        after = Optional.of(owner);
      }
      assertThat(store.graphOwnerPage(namespace, after, 1, first.descriptorBytes()).records())
          .isEmpty();
    }
  }

  @Test(timeout = 90000)
  public void crashedRetainBeforeDescriptorDeliveryIsDiscoverableWithoutReleasingInstalledOwner()
      throws Exception {
    for (var point : SqliteCompletionStore.GraphOwnerCommitPoint.values()) {
      Path database = temporary.newFolder("owner-crash-" + point).toPath().resolve("store.db");
      GraphNamespace namespace = new GraphNamespace(UUID.randomUUID(), UUID.randomUUID());
      GraphRecord installed;
      try (var store = open(database)) {
        installed =
            graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 7, 1), KEY);
        store.retainGraphOwner(installed);
      }
      Path childTmp = temporary.newFolder("owner-tmp-" + point).toPath();
      var childBuilder =
          new ProcessBuilder(
              Path.of(System.getProperty("java.home"), "bin", "java").toString(),
              "-XX:-UsePerfData",
              "-Djava.io.tmpdir=" + childTmp,
              "-cp",
              System.getProperty("java.class.path"),
              SqliteCompletionStoreTest.class.getName(),
              database.toString(),
              "GRAPH_OWNER",
              point.name(),
              namespace.ownerEpoch().toString(),
              namespace.graphDatabaseId().toString());
      childBuilder.environment().put("TMPDIR", childTmp.toString());
      childBuilder.environment().put("TMP", childTmp.toString());
      childBuilder.environment().put("TEMP", childTmp.toString());
      var child = childBuilder.redirectErrorStream(true).start();
      try {
        assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(child.exitValue()).isEqualTo(73);
      } finally {
        if (child.isAlive()) {
          child.destroyForcibly();
          assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
      }
      try (var store = open(database)) {
        GraphNamespace recovered =
            store.lookupGraphNamespace(namespace.graphDatabaseId()).orElseThrow();
        assertThat(recovered).isEqualTo(namespace);
        var page = store.graphOwnerPage(recovered, Optional.empty(), 32, 65536);
        assertThat(page.records())
            .hasSize(point == SqliteCompletionStore.GraphOwnerCommitPoint.AFTER_COMMIT ? 2 : 1);
        // This fixture supplies the authoritative installed descriptor. Real graph recovery must
        // obtain this decision from its journal; page enumeration alone cannot establish it.
        for (GraphRecord record : page.records()) {
          if (!record.equals(installed)) {
            assertThat(record.owner()).isEqualTo(new GraphOwner(namespace.ownerEpoch(), 7, 2));
            assertThat(store.releaseGraphOwner(recovered, record)).isTrue();
          }
        }
        assertThat(store.graphOwnerPage(recovered, Optional.empty(), 32, 65536).records())
            .containsExactly(installed);
        try (var reader = store.lookupGraphOwner(installed)) {
          assertThat(reader.candidate()).isEqualTo(installed.candidate());
          assertThat(store.remove(installed.candidate())).isFalse();
        }
      }
    }
  }

  private static GraphRecord graphRecord(SqliteCompletionStore store, GraphOwner owner)
      throws Exception {
    return graphRecord(
        store, new GraphNamespace(owner.runtimeEpoch(), owner.runtimeEpoch()), owner, KEY);
  }

  private static GraphRecord graphRecord(
      SqliteCompletionStore store, GraphNamespace namespace, GraphOwner owner, CandidateKey key)
      throws Exception {
    store.registerGraphNamespace(namespace);
    try (var batch = store.newBatch()) {
      byte[] payload = bytes("graph-owned payload");
      Digest value = batch.put(payload, List.of());
      Digest certificate = batch.put(bytes("exact-key-binding"), List.of(value));
      try (var ready = batch.complete(key, value, certificate)) {
        batch.commit();
        return new GraphRecord(
            owner,
            ready.durableReady().get(1, TimeUnit.SECONDS),
            new Digest("ab".repeat(32)),
            payload.length);
      }
    }
  }

  @Test
  public void missingClosureRollsBackWholeGroup() throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("store.db"));
        var batch = store.newBatch()) {
      var value =
          batch.put(
              bytes("valid bytes but unavailable reference"), List.of(new Digest("01".repeat(32))));
      var ready = batch.complete(KEY, value, value);
      assertThrows(IOException.class, batch::commit);
      assertThrows(ExecutionException.class, () -> ready.durableReady().get());
      assertThat(store.lookup(KEY)).isEmpty();
      assertThat(store.pendingBytes().usedBytes()).isEqualTo(0);
      assertThat(store.collectGarbage()).isEqualTo(0);
    }
  }

  @Test
  public void pinsProtectRootAndItsTransitiveClosure() throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("store.db"))) {
      SqliteCompletionStore.ReadyResult ready;
      Digest child;
      try (var batch = store.newBatch()) {
        child = batch.put(bytes("child"), List.of());
        var parent = batch.put(bytes("parent"), List.of(child));
        var certificate = batch.put(bytes("certificate"), List.of(parent));
        batch.put(bytes("orphan"), List.of());
        ready = batch.complete(KEY, parent, certificate);
        batch.commit();
      }
      assertThat(store.collectGarbage()).isEqualTo(1);
      assertThat(store.remove(KEY)).isFalse();
      try (var ignored = store.read(child, new ByteBudget(1024))) {
        assertThat(ignored.children()).isEmpty();
      }
      ready.close();
      assertThat(store.remove(KEY)).isTrue();
      assertThat(store.collectGarbage()).isEqualTo(3);
      assertThrows(IOException.class, () -> store.read(child, new ByteBudget(1024)));
    }
  }

  @Test
  public void budgetsRejectBeforeCopyAndReleaseAfterReadFailure() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("store.db");
    Digest digest;
    try (var store = SqliteCompletionStore.open(database, 256, 64);
        var batch = store.newBatch()) {
      digest = batch.put(new byte[128], List.of());
      assertThat(store.pendingBytes().usedBytes()).isEqualTo(256);
      assertThrows(IOException.class, () -> batch.put(bytes("too much"), List.of()));
      batch.commit();
      assertThrows(IOException.class, () -> store.read(digest, new ByteBudget(255)));
    }
    // Deliberate corruption bypasses the single-daemon API, simulating bad stored payload bytes.
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var update = db.prepareStatement("UPDATE chunks SET data=? WHERE digest=?")) {
      update.setBytes(1, new byte[127]);
      update.setString(2, digest.hex());
      update.executeUpdate();
    }
    try (var store = open(database)) {
      var budget = new ByteBudget(1024);
      assertThrows(IOException.class, () -> store.read(digest, budget));
      assertThat(budget.snapshot().usedBytes()).isEqualTo(0);
    }
  }

  @Test
  public void snapshotAndCodecQualifyIdentityAndConflictsAreRejected() throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("store.db"))) {
      try (var batch = store.newBatch()) {
        var value = batch.put(bytes("first"), List.of());
        batch.complete(KEY, value, value).close();
        batch.commit();
      }
      assertThat(store.lookup(new CandidateKey(KEY.semanticKey(), "snapshot-2", KEY.codec())))
          .isEmpty();
      assertThat(store.lookup(new CandidateKey(KEY.semanticKey(), KEY.snapshot(), "test-v2")))
          .isEmpty();
      try (var batch = store.newBatch()) {
        var different = batch.put(bytes("second"), List.of());
        batch.complete(KEY, different, different).close();
        assertThrows(IOException.class, batch::commit);
      }
      try (var pin = store.lookup(KEY).orElseThrow();
          var chunk = store.read(pin.candidate().value(), new ByteBudget(1024))) {
        assertThat(StandardCharsets.UTF_8.decode(chunk.bytes()).toString()).isEqualTo("first");
      }
    }
  }

  @Test
  public void adjacencyIsCanonicalAndPartOfTheContentIdentity() throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("store.db"));
        var batch = store.newBatch()) {
      var a = batch.put(bytes("a"), List.of());
      var b = batch.put(bytes("b"), List.of());
      var first = batch.put(bytes("same payload"), List.of(a, b));
      var repeated = batch.put(bytes("same payload"), List.of(b, a, a));
      var changed = batch.put(bytes("same payload"), List.of(a));
      assertThat(first).isEqualTo(repeated);
      assertThat(first).isNotEqualTo(changed);
      batch.commit();
      try (var read = store.read(first, new ByteBudget(1024))) {
        assertThat(read.children()).containsExactly(a, b);
      }
    }
  }

  @Test
  public void cancellingDurabilitySubscriberDoesNotCancelPublication() throws Exception {
    try (var store = open(temporary.getRoot().toPath().resolve("store.db"));
        var batch = store.newBatch()) {
      var value = batch.put(bytes("value"), List.of());
      try (var ready = batch.complete(KEY, value, value)) {
        var cancelled = ready.durableReady();
        var surviving = ready.durableReady();
        cancelled.cancel(true);
        batch.commit();
        assertThat(cancelled.isCancelled()).isTrue();
        assertThat(surviving.get(1, TimeUnit.SECONDS)).isEqualTo(ready.semanticReady());
      }
    }
  }

  @Test
  public void secondOwnerIsRejectedAndCloseAllowsReopen() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("store.db");
    try (var first = open(database)) {
      assertThrows(IOException.class, () -> open(database));
    }
    try (var reopened = open(database)) {
      assertThat(reopened.lookup(KEY)).isEmpty();
    }
  }

  @Test
  public void parentDirectorySymlinkUsesTheSameOwnerLock() throws Exception {
    Path directory = temporary.newFolder("real").toPath();
    Path alias = temporary.getRoot().toPath().resolve("alias");
    createSymbolicLinkOrSkip(alias, directory);
    Path database = directory.resolve("store.db");
    try (var first = open(database);
        var batch = first.newBatch()) {
      var value = batch.put(bytes("pinned through directory aliases"), List.of());
      try (var ready = batch.complete(KEY, value, value)) {
        batch.commit();
        assertThrows(IOException.class, () -> open(alias.resolve("store.db")));
        assertThat(first.remove(KEY)).isFalse();
      }
    }
    try (var reopened = open(alias.resolve("store.db"));
        var pin = reopened.lookup(KEY).orElseThrow()) {
      assertThat(pin.candidate().key()).isEqualTo(KEY);
    }
  }

  @Test
  public void databaseFileSymlinkIsRejectedBeforeCreatingAnotherOwner() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("store.db");
    Path alias = temporary.getRoot().toPath().resolve("alias.db");
    try (var first = open(database)) {
      createSymbolicLinkOrSkip(alias, database);
      assertThrows(IOException.class, () -> open(alias));
      assertThat(Files.exists(alias.resolveSibling("alias.db.owner"))).isFalse();
    }
  }

  @Test
  public void unixDatabaseHardlinkAliasesAreRejected() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("store.db");
    assumeTrue(database.getFileSystem().supportedFileAttributeViews().contains("unix"));
    Path alias = temporary.getRoot().toPath().resolve("hardlink.db");
    try (var first = open(database)) {
      try {
        Files.createLink(alias, database);
      } catch (UnsupportedOperationException | IOException e) {
        assumeNoException("filesystem must support hardlinks for this regression", e);
      }
      assertThrows(IOException.class, () -> open(alias));
      assertThat(Files.exists(alias.resolveSibling("hardlink.db.owner"))).isFalse();
    }
    assertThrows(IOException.class, () -> open(database));
  }

  @Test
  public void ownerFileSymlinkIsRejectedWithoutChangingItsTarget() throws Exception {
    Path database = temporary.getRoot().toPath().resolve("store.db");
    Path target = temporary.getRoot().toPath().resolve("unrelated.txt");
    Files.writeString(target, "untouched");
    createSymbolicLinkOrSkip(database.resolveSibling("store.db.owner"), target);
    assertThrows(IOException.class, () -> open(database));
    assertThat(Files.readString(target)).isEqualTo("untouched");
    assertThat(Files.exists(database)).isFalse();
  }

  private static void createSymbolicLinkOrSkip(Path link, Path target) throws IOException {
    try {
      Files.createSymbolicLink(link, target);
    } catch (UnsupportedOperationException | IOException e) {
      assumeNoException("filesystem must permit symbolic links for this regression", e);
    }
  }

  @Test
  public void crashAtEveryPublicationBoundaryIsAtomicAndRecoverable() throws Exception {
    for (var point : SqliteCompletionStore.CommitPoint.values()) {
      Path database = temporary.newFolder(point.name()).toPath().resolve("store.db");
      Path childTmp = temporary.newFolder("jvm-" + point.name()).toPath();
      var childBuilder =
          new ProcessBuilder(
                  Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                  "-XX:-UsePerfData",
                  "-Djava.io.tmpdir=" + childTmp,
                  "-cp",
                  System.getProperty("java.class.path"),
                  getClass().getName(),
                  database.toString(),
                  point.name())
              .redirectErrorStream(true);
      childBuilder.environment().put("TMPDIR", childTmp.toString());
      childBuilder.environment().put("TMP", childTmp.toString());
      childBuilder.environment().put("TEMP", childTmp.toString());
      var child = childBuilder.start();
      assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(child.exitValue()).isEqualTo(73);
      try (var store = open(database)) {
        var candidate = store.lookup(KEY);
        assertThat(candidate.isPresent())
            .isEqualTo(point == SqliteCompletionStore.CommitPoint.AFTER_COMMIT);
        if (candidate.isPresent()) {
          try (var pin = candidate.orElseThrow();
              var value = store.read(pin.candidate().value(), new ByteBudget(1024))) {
            assertThat(StandardCharsets.UTF_8.decode(value.bytes()).toString())
                .isEqualTo("crash-value");
          }
        }
      }
    }
  }

  @Test
  public void corruptDuplicateCannotBeRepublishedAsDurablyReady() throws Exception {
    for (boolean corruptAdjacency : List.of(false, true)) {
      Path database =
          temporary.newFolder("duplicate-" + corruptAdjacency).toPath().resolve("store.db");
      Digest original;
      Digest other;
      try (var store = open(database);
          var batch = store.newBatch()) {
        original = batch.put(bytes("original immutable payload"), List.of());
        other = batch.put(bytes("other payload"), List.of());
        batch.commit();
      }
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + database)) {
        if (corruptAdjacency) {
          try (var update = db.prepareStatement("INSERT INTO edges VALUES (?,?)")) {
            update.setString(1, original.hex());
            update.setString(2, other.hex());
            update.executeUpdate();
          }
        } else {
          try (var update = db.prepareStatement("UPDATE chunks SET data=? WHERE digest=?")) {
            update.setBytes(1, bytes("damaged bytes"));
            update.setString(2, original.hex());
            update.executeUpdate();
          }
        }
      }
      try (var store = open(database);
          var batch = store.newBatch()) {
        var repeated = batch.put(bytes("original immutable payload"), List.of());
        assertThat(repeated).isEqualTo(original);
        try (var ready = batch.complete(KEY, repeated, repeated)) {
          assertThrows(IOException.class, batch::commit);
          assertThrows(ExecutionException.class, () -> ready.durableReady().get());
          assertThat(store.lookup(KEY)).isEmpty();
          assertThat(store.pendingBytes().usedBytes()).isEqualTo(0);
        }
      }
    }
  }

  /** Subprocess fault injector: abrupt exit never executes Java close/rollback cleanup. */
  public static void main(String[] args) throws Exception {
    if (args.length == 5 && args[1].startsWith("MUTABLE_")) {
      var namespace = new GraphNamespace(UUID.fromString(args[3]), UUID.fromString(args[4]));
      try (var store = open(Path.of(args[0]))) {
        if (args[1].equals("MUTABLE_PUBLISH")) {
          store.registerGraphNamespace(namespace);
          long generation =
              store
                  .reserveGraphSequence(namespace, GraphSequence.PAYLOAD_GENERATION, 1)
                  .firstInclusive();
          var point = SqliteCompletionStore.CommitPoint.valueOf(args[2]);
          store.setCommitHookForTesting(
              reached -> {
                if (reached == point) {
                  Runtime.getRuntime().halt(73);
                }
              });
          try (var batch = store.newBatch()) {
            var identity = stageMutable(batch, namespace, generation, KEY, "crash publication");
            batch.completeMutable(identity, ClearState.NONE);
            batch.commit();
          }
        } else {
          MutableGeneration identity;
          try (var pin = store.lookup(KEY).orElseThrow()) {
            identity = new MutableGeneration(namespace, 1, MUTABLE_NATIVE_KEY, pin.candidate());
          }
          var point = SqliteCompletionStore.GraphOwnerCommitPoint.valueOf(args[2]);
          store.setClearStateCommitHookForTesting(
              reached -> {
                if (reached == point) {
                  Runtime.getRuntime().halt(73);
                }
              });
          if (args[1].equals("MUTABLE_CLEAR")) {
            store.advanceClearState(identity, ClearState.ALL);
          } else {
            store.removeMutableGeneration(identity);
          }
        }
      }
      throw new AssertionError("mutable crash hook was not reached");
    }
    if (args.length == 5 && args[1].equals("GRAPH_OWNER")) {
      var point = SqliteCompletionStore.GraphOwnerCommitPoint.valueOf(args[2]);
      var namespace = new GraphNamespace(UUID.fromString(args[3]), UUID.fromString(args[4]));
      try (var store = open(Path.of(args[0]))) {
        GraphRecord abandoned =
            graphRecord(store, namespace, new GraphOwner(namespace.ownerEpoch(), 7, 2), KEY);
        store.setGraphOwnerCommitHookForTesting(
            reached -> {
              if (reached == point) {
                Runtime.getRuntime().halt(73);
              }
            });
        store.retainGraphOwner(abandoned);
      }
      throw new AssertionError("owner crash hook was not reached");
    }
    var point = SqliteCompletionStore.CommitPoint.valueOf(args[1]);
    byte[] payload = bytes("crash-value");
    if (args.length == 3) {
      int size = Integer.parseInt(args[2]);
      if (size < payload.length) {
        throw new IllegalArgumentException("crash payload must retain its identifying prefix");
      }
      int prefixLength = payload.length;
      payload = java.util.Arrays.copyOf(payload, size);
      java.util.Arrays.fill(payload, prefixLength, size, (byte) 'x');
    }
    try (var store = open(Path.of(args[0]));
        var batch = store.newBatch()) {
      store.setCommitHookForTesting(
          reached -> {
            if (reached == point) {
              try {
                System.out.println(
                    "SKYWALKER_CRASH_CUTPOINT "
                        + reached
                        + " wal_bytes="
                        + java.nio.file.Files.size(Path.of(args[0] + "-wal")));
              } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
              Runtime.getRuntime().halt(73);
            }
          });
      var value = batch.put(payload, List.of());
      var certificate = batch.put(bytes("crash-evidence"), List.of(value));
      batch.complete(KEY, value, certificate);
      batch.commit();
    }
    throw new AssertionError("crash hook was not reached");
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static SqliteCompletionStore open(Path database) throws IOException {
    return SqliteCompletionStore.open(database, 1024 * 1024, 128);
  }
}
