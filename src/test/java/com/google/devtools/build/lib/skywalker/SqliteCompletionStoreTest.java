// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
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
    Path database = temporary.getRoot().toPath().resolve("old-format.db");
    try (var store = open(database)) {}
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
        var statement = db.createStatement()) {
      statement.execute("PRAGMA user_version=1");
    }
    assertThrows(IOException.class, () -> open(database));
  }

  private static GraphRecord graphRecord(SqliteCompletionStore store, GraphOwner owner)
      throws Exception {
    try (var batch = store.newBatch()) {
      byte[] payload = bytes("graph-owned payload");
      Digest value = batch.put(payload, List.of());
      Digest certificate = batch.put(bytes("exact-key-binding"), List.of(value));
      try (var ready = batch.complete(KEY, value, certificate)) {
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
