// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedSet;
import com.google.devtools.build.lib.analysis.TopLevelArtifactContext;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.skyframe.SkyWalkerDiscoveryCatalog.EventRow;
import com.google.devtools.build.lib.skyframe.SkyWalkerDiscoveryCatalog.Visit;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Real SQLite cursor, ordering, atomicity, and bounded-page acceptance tests. */
@RunWith(JUnit4.class)
public final class SkyWalkerDiscoveryCatalogTest {
  private static final BuildConfigurationKey CONFIGURATION =
      BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of()));
  private static final TopLevelArtifactContext ARTIFACTS =
      new TopLevelArtifactContext(false, ImmutableSortedSet.of("default"), false, false);
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Test
  public void coldFrontierPreservesDepthFirstJavaSiblingOrderingAndSeedOrder() throws Exception {
    try (var store = open()) {
      Visit root = seed(0, 0, "p");
      Visit a = child(root, "p/a");
      List<String> siblings = new ArrayList<>(List.of("a!", "a", "\ue000", "\ud800\udc00", "z"));
      // Insert in a different order; SQLite owns both the frontier and traversal ordering.
      var page = ImmutableList.<Visit>builder();
      for (String sibling : siblings) {
        page.add(child(root, "p/" + sibling));
      }
      page.add(seed(1, 1, "later"));
      store.enqueueVisits(page.build(), root).get(10, TimeUnit.SECONDS);
      var first = store.nextVisit().get(10, TimeUnit.SECONDS);
      assertThat(first.visit().fragment()).isEqualTo("p/a");
      store.enqueueVisits(ImmutableList.of(child(a, "p/a/z")), a).get(10, TimeUnit.SECONDS);
      List<String> observed = new ArrayList<>();
      for (var next = store.nextVisit().get(10, TimeUnit.SECONDS);
          next != null;
          next = store.nextVisit().get(10, TimeUnit.SECONDS)) {
        observed.add(next.visit().fragment());
      }
      Collections.sort(siblings);
      var expected = new ArrayList<>(List.of("p/a/z"));
      for (String sibling : siblings) {
        if (!sibling.equals("a")) {
          expected.add("p/" + sibling);
        }
      }
      expected.add("later");
      assertThat(observed).containsExactlyElementsIn(expected).inOrder();
    }
  }

  @Test
  public void thousandVisitsArePagedAndDeduplicatedByDirectoryAndPackageIdentity()
      throws Exception {
    try (var store = open()) {
      Visit root = seed(0, 0, "p");
      for (int start = 0; start < 1024; start += SkyWalkerDiscoveryCatalog.MAX_PAGE_ROWS) {
        var page = ImmutableList.<Visit>builder();
        for (int index = start; index < start + SkyWalkerDiscoveryCatalog.MAX_PAGE_ROWS; index++) {
          page.add(child(root, "p/d" + String.format("%04d", index)));
        }
        store.enqueueVisits(page.build(), start == 992 ? root : null).get(10, TimeUnit.SECONDS);
      }
      for (int index = 0; index < 1024; index++) {
        var next = store.nextVisit().get(10, TimeUnit.SECONDS);
        assertThat(next.visit().fragment()).isEqualTo("p/d" + String.format("%04d", index));
        assertThat(next.packageLoaded()).isFalse();
      }
      assertThat(store.nextVisit().get(10, TimeUnit.SECONDS)).isNull();
      store.finishPackage("p", ImmutableList.of()).get(10, TimeUnit.SECONDS);
      // An identical recursive root disappears; a different native root still needs discovery.
      // Explicit duplicate packages remain observable visits, but carry the durable loaded bit.
      store
          .enqueueVisits(ImmutableList.of(seed(1, 0, "p"), seed(2, 1, "p"), seed(3, -1, "p")), null)
          .get(10, TimeUnit.SECONDS);
      var otherRoot = store.nextVisit().get(10, TimeUnit.SECONDS);
      assertThat(otherRoot.visit().root()).isEqualTo(1);
      assertThat(otherRoot.packageLoaded()).isTrue();
      var explicit = store.nextVisit().get(10, TimeUnit.SECONDS);
      assertThat(explicit.visit().recursive()).isFalse();
      assertThat(explicit.packageLoaded()).isTrue();
      assertThat(store.nextVisit().get(10, TimeUnit.SECONDS)).isNull();
    }
  }

  @Test
  public void pagesRejectBothRowAndByteOverflowWithoutPublishingPartialRows() throws Exception {
    try (var store = open()) {
      var tooMany = ImmutableList.<Visit>builder();
      for (int index = 0; index <= SkyWalkerDiscoveryCatalog.MAX_PAGE_ROWS; index++) {
        tooMany.add(seed(index, 0, "p"));
      }
      assertThrows(
          ExecutionException.class,
          () -> store.enqueueVisits(tooMany.build(), null).get(10, TimeUnit.SECONDS));
      String wide = "x".repeat(SkyWalkerDiscoveryCatalog.MAX_PAGE_BYTES / 2);
      assertThrows(
          ExecutionException.class,
          () ->
              store
                  .enqueueVisits(ImmutableList.of(seed(0, 0, wide), seed(1, 0, wide)), null)
                  .get(10, TimeUnit.SECONDS));
      assertThat(store.nextVisit().get(10, TimeUnit.SECONDS)).isNull();

      var event = event("//p:a", true, 0);
      assertThrows(
          ExecutionException.class,
          () ->
              store
                  .appendEvents(ImmutableList.copyOf(Collections.nCopies(33, event)))
                  .get(10, TimeUnit.SECONDS));
      assertThrows(
          ExecutionException.class,
          () ->
              store
                  .appendEvents(
                      ImmutableList.of(
                          new EventRow("//p:a", wide, null, true, ImmutableList.of(0)),
                          new EventRow("//p:b", wide, null, true, ImmutableList.of(0))))
                  .get(10, TimeUnit.SECONDS));
      assertThat(snapshot(store).parsing().getLabels()).isEmpty();
    }
  }

  @Test
  public void fragmentsRejectLossyEncodingAndOrderBytesAreDefensivelyOwned() throws Exception {
    assertThrows(IOException.class, () -> seed(0, 0, "../escape"));
    assertThrows(IOException.class, () -> seed(0, 0, "bad\0name"));
    assertThrows(IOException.class, () -> seed(0, 0, "bad\ud800"));
    assertThrows(IOException.class, () -> SkyWalkerDiscoveryCatalog.utf8Bytes("bad\udfff"));
    assertThrows(IOException.class, () -> child(seed(0, 0, "p"), "other/child"));
    assertThrows(IOException.class, () -> child(seed(0, -1, "p"), "p/child"));
    Visit visit = child(seed(0, 0, "p"), "p/a");
    byte[] expected = visit.order();
    byte[] copy = visit.order();
    copy[0] = 100;
    assertThat(visit.order()).isEqualTo(expected);
    byte[] callerOwned = expected.clone();
    Visit constructed = new Visit(0, 0, "p/a", callerOwned);
    callerOwned[0] = 100;
    assertThat(constructed.order()).isEqualTo(expected);
  }

  @Test
  public void eventSnapshotPreservesOrderFilteredTargetsAndOriginalPatternMappings()
      throws Exception {
    try (var store = open()) {
      store
          .appendEvents(
              ImmutableList.of(
                  event("//p:selected", true, 0, 2, 3),
                  event("//p:excluded", false, 0),
                  new EventRow("//p:source", "source file", null, true, ImmutableList.of(0))))
          .get(10, TimeUnit.SECONDS);
      var patterns = ImmutableList.of("//p/...", "-//p:excluded", "//p:selected", "//p/...");
      var events =
          store.discoveryEvents(patterns, RepositoryMapping.EMPTY).get(10, TimeUnit.SECONDS);
      assertThat(events.parsing().getLabels())
          .containsExactly(label("//p:selected"), label("//p:source"))
          .inOrder();
      assertThat(events.parsing().getFilteredLabels()).containsExactly(label("//p:excluded"));
      assertThat(events.parsing().getOriginalTargetPattern()).isEqualTo(patterns);
      assertThat(events.parsing().getOriginalPatternsToLabels().get("//p/..."))
          .containsExactly(label("//p:selected"), label("//p:source"))
          .inOrder();
      assertThat(events.parsing().getOriginalPatternsToLabels().get("//p:selected"))
          .containsExactly(label("//p:selected"));
      assertThat(events.parsing().getOriginalPatternsToLabels().get("-//p:excluded")).isEmpty();
      assertThat(events.parsing().getTargets().asList().get(0).getRuleClass())
          .isEqualTo("filegroup");
      assertThat(events.parsing().getTargets().asList().get(1).getTargetKind())
          .isEqualTo("source file");
      assertThat(events.loading().getLabels())
          .containsExactlyElementsIn(events.parsing().getLabels());
      assertThat(events.loading().getFilteredLabels()).isEmpty();
      assertThat(events.loading().getMainRepositoryMapping()).isEqualTo(RepositoryMapping.EMPTY);
    }
  }

  @Test
  public void failedAdmissionRollsBackEventAndFailedPackageRollsBackLoadedMarker()
      throws Exception {
    Path database = database();
    try (var store = open(database)) {
      try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TRIGGER reject_admission BEFORE INSERT ON admitted BEGIN"
                + " SELECT RAISE(ABORT, 'injected admission failure'); END");
      }
      assertThrows(
          ExecutionException.class,
          () ->
              store
                  .admit(key("//p:target"), ImmutableList.of(event("//p:target", true, 0)))
                  .get(10, TimeUnit.SECONDS));
      assertThat(snapshot(store).parsing().getLabels()).isEmpty();
      assertThat(store.requestedKeys()).isEmpty();
      store
          .appendEvents(ImmutableList.of(event("//p:existing", true, 0)))
          .get(10, TimeUnit.SECONDS);
      assertThrows(
          ExecutionException.class,
          () ->
              store
                  .finishPackage(
                      "p",
                      ImmutableList.of(event("//p:new", true, 0), event("//p:existing", true, 0)))
                  .get(10, TimeUnit.SECONDS));
      store.enqueueVisits(ImmutableList.of(seed(0, -1, "p")), null).get(10, TimeUnit.SECONDS);
      assertThat(store.nextVisit().get(10, TimeUnit.SECONDS).packageLoaded()).isFalse();
      assertThat(snapshot(store).parsing().getLabels()).containsExactly(label("//p:existing"));
    }
  }

  @Test
  public void failedDirectoryPublicationRollsBackAllChildren() throws Exception {
    try (var store = open()) {
      Visit root = seed(0, 0, "p");
      store.enqueueVisits(ImmutableList.of(), root).get(10, TimeUnit.SECONDS);
      assertThrows(
          ExecutionException.class,
          () ->
              store
                  .enqueueVisits(ImmutableList.of(child(root, "p/a")), root)
                  .get(10, TimeUnit.SECONDS));
      assertThat(store.nextVisit().get(10, TimeUnit.SECONDS)).isNull();
    }
  }

  private Path database() {
    return temporary.getRoot().toPath().resolve(UUID.randomUUID() + ".sqlite");
  }

  private SkyWalkerRequestStore open() throws Exception {
    return open(database());
  }

  private SkyWalkerRequestStore open(Path path) throws Exception {
    UUID id = UUID.randomUUID();
    var store = new SkyWalkerRequestStore(id, path, CONFIGURATION, ARTIFACTS, false, false, 2);
    store.ready().get(10, TimeUnit.SECONDS);
    store.claim(id);
    return store;
  }

  private static Visit seed(long sequence, int root, String fragment) throws IOException {
    return SkyWalkerDiscoveryCatalog.seed(sequence, root, PathFragment.create(fragment));
  }

  private static Visit child(Visit parent, String fragment) throws IOException {
    return SkyWalkerDiscoveryCatalog.child(parent, PathFragment.create(fragment));
  }

  private static EventRow event(String label, boolean included, Integer... patterns) {
    return new EventRow(
        label, "filegroup rule", "filegroup", included, ImmutableList.copyOf(patterns));
  }

  private static Label label(String value) {
    return Label.parseCanonicalUnchecked(value);
  }

  private static BuildDriverKey key(String value) {
    return BuildDriverKey.ofConfiguredTarget(
        ConfiguredTargetKey.builder()
            .setLabel(label(value))
            .setConfigurationKey(CONFIGURATION)
            .build(),
        ARTIFACTS,
        true,
        false,
        false,
        false);
  }

  private static SkyWalkerDiscoveryCatalog.DiscoveryEvents snapshot(SkyWalkerRequestStore store)
      throws Exception {
    return store
        .discoveryEvents(ImmutableList.of("//p/..."), RepositoryMapping.EMPTY)
        .get(10, TimeUnit.SECONDS);
  }
}
