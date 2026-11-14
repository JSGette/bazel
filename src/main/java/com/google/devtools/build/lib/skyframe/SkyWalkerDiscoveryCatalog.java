// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.pkgcache.LoadingPhaseCompleteEvent;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent;
import com.google.devtools.build.lib.pkgcache.TargetParsingCompleteEvent.ThinTarget;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import javax.annotation.Nullable;

/** Invocation-only discovery metadata. All JDBC methods run on the request store's I/O worker. */
final class SkyWalkerDiscoveryCatalog {
  static final int MAX_PAGE_ROWS = 32;
  static final int MAX_PAGE_BYTES = 64 * 1024;

  /** Root indices refer to the request's fixed native package-root context, not a directory map. */
  record Visit(long seed, int root, String fragment, byte[] order) {
    Visit {
      if (seed < 0 || root < -1 || order.length > MAX_PAGE_BYTES - 24) {
        throw new IllegalArgumentException("Invalid discovery visit identity");
      }
      order = order.clone();
    }

    @Override
    public byte[] order() {
      return order.clone();
    }

    boolean recursive() {
      return root >= 0;
    }

    int encodedBytes() throws IOException {
      return Math.addExact(24 + order.length, utf8Bytes(fragment));
    }
  }

  record ClaimedVisit(Visit visit, boolean packageLoaded) {}

  /** Detached event data; no Target, Package, callback, or native graph value is captured. */
  record EventRow(
      String label,
      String targetKind,
      @Nullable String ruleClass,
      boolean included,
      ImmutableList<Integer> positivePatterns) {
    int encodedBytes() throws IOException {
      return Math.addExact(
          Math.addExact(24, Math.multiplyExact(4, positivePatterns.size())),
          Math.addExact(
              utf8Bytes(label),
              Math.addExact(utf8Bytes(targetKind), ruleClass == null ? 0 : utf8Bytes(ruleClass))));
    }
  }

  record DiscoveryEvents(TargetParsingCompleteEvent parsing, LoadingPhaseCompleteEvent loading) {}

  static Visit seed(long sequence, int root, PathFragment fragment) throws IOException {
    validateFragment(fragment.getPathString());
    return checked(new Visit(sequence, root, fragment.getPathString(), new byte[0]));
  }

  static Visit child(Visit parent, PathFragment fragment) throws IOException {
    PathFragment directory = PathFragment.create(parent.fragment());
    validateFragment(fragment.getPathString());
    if (!parent.recursive() || !directory.equals(fragment.getParentDirectory())) {
      throw new IOException("Discovery child is not directly beneath its parent");
    }
    String name = fragment.getBaseName();
    // Native sibling ordering compares Java strings (UTF-16 units). A zero unit terminates
    // each component, making every descendant of 'a' precede the sibling 'a!'. Ordinary UTF-8
    // path sorting would violate both that DFS order and supplementary-character ordering.
    long orderBytes = parent.order.length + 2L * (name.length() + 1);
    if (orderBytes > MAX_PAGE_BYTES - 24) {
      throw new IOException("One discovery visit exceeds the catalog page byte limit");
    }
    byte[] order = Arrays.copyOf(parent.order, (int) orderBytes);
    var encoded = ByteBuffer.wrap(order);
    encoded.position(parent.order.length);
    for (int i = 0; i < name.length(); i++) {
      encoded.putChar(name.charAt(i));
    }
    encoded.putChar((char) 0);
    return checked(new Visit(parent.seed(), parent.root(), fragment.getPathString(), order));
  }

  private static Visit checked(Visit visit) throws IOException {
    if (visit.encodedBytes() > MAX_PAGE_BYTES) {
      throw new IOException("One discovery visit exceeds the catalog page byte limit");
    }
    return visit;
  }

  static int utf8Bytes(String text) throws IOException {
    if (text.length() > MAX_PAGE_BYTES) {
      throw new IOException("Discovery catalog text exceeds the page byte limit");
    }
    try {
      var encoder =
          StandardCharsets.UTF_8
              .newEncoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT);
      var bytes = ByteBuffer.allocate((int) Math.min(MAX_PAGE_BYTES, 3L * text.length()));
      var result = encoder.encode(CharBuffer.wrap(text), bytes, true);
      if (result.isOverflow()) {
        throw new IOException("Discovery catalog text exceeds the page byte limit");
      }
      if (result.isError()) {
        result.throwException();
      }
      var flushed = encoder.flush(bytes);
      if (flushed.isError()) {
        flushed.throwException();
      }
      return bytes.position();
    } catch (CharacterCodingException e) {
      throw new IOException("Discovery catalog text is not valid UTF-8", e);
    }
  }

  private static void validateFragment(String fragment) throws IOException {
    PathFragment path = PathFragment.create(fragment);
    if (path.isAbsolute()
        || path.containsUplevelReferences()
        || fragment.indexOf('\0') >= 0
        || !path.getPathString().equals(fragment)) {
      throw new IOException("Noncanonical discovery package fragment");
    }
    utf8Bytes(fragment);
  }

  static void create(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE frontier (seed INTEGER NOT NULL, ordering BLOB NOT NULL, root INTEGER NOT"
              + " NULL, fragment TEXT NOT NULL, PRIMARY KEY(seed,ordering)) WITHOUT ROWID");
      statement.execute(
          "CREATE TABLE visited_directories (root INTEGER NOT NULL, fragment TEXT NOT NULL,"
              + " PRIMARY KEY(root,fragment)) WITHOUT ROWID");
      statement.execute("CREATE TABLE visited_packages (fragment TEXT PRIMARY KEY) WITHOUT ROWID");
      statement.execute(
          "CREATE TABLE event_targets (sequence INTEGER PRIMARY KEY, label TEXT NOT NULL UNIQUE,"
              + " kind TEXT NOT NULL, rule_class TEXT, included INTEGER NOT NULL CHECK(included"
              + " IN(0,1)))");
      statement.execute(
          "CREATE TABLE event_patterns (target INTEGER NOT NULL REFERENCES event_targets(sequence),"
              + " ordinal INTEGER NOT NULL, pattern INTEGER NOT NULL, PRIMARY KEY(target,ordinal))"
              + " WITHOUT ROWID");
    }
  }

  static void enqueue(Connection connection, List<Visit> visits) throws IOException, SQLException {
    checkVisitPage(visits);
    try (var insert =
        connection.prepareStatement(
            "INSERT INTO frontier(seed,ordering,root,fragment) VALUES (?,?,?,?)")) {
      for (Visit visit : visits) {
        insert.setLong(1, visit.seed());
        insert.setBytes(2, visit.order());
        insert.setInt(3, visit.root());
        insert.setString(4, visit.fragment());
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  static void checkVisitPage(List<Visit> visits) throws IOException {
    int bytes = 0;
    if (visits.size() > MAX_PAGE_ROWS) {
      throw new IOException("Too many discovery visits in one page");
    }
    for (Visit visit : visits) {
      validateFragment(visit.fragment());
      bytes = Math.addExact(bytes, checked(visit).encodedBytes());
    }
    if (bytes > MAX_PAGE_BYTES) {
      throw new IOException("Discovery visit page exceeds its byte limit");
    }
  }

  @Nullable
  static ClaimedVisit poll(Connection connection) throws IOException, SQLException {
    while (true) {
      Visit visit;
      try (var query = connection.createStatement();
          var row =
              query.executeQuery(
                  "SELECT seed,root,length(CAST(fragment AS BLOB)),length(ordering),"
                      + "fragment,ordering FROM frontier ORDER BY seed,ordering LIMIT 1")) {
        if (!row.next()) {
          return null;
        }
        if (row.getLong(3) + row.getLong(4) + 24 > MAX_PAGE_BYTES
            || row.getLong(3) < 0
            || row.getLong(4) < 0) {
          throw new IOException("Stored discovery visit exceeds its byte limit");
        }
        String fragment = row.getString(5);
        validateFragment(fragment);
        visit = checked(new Visit(row.getLong(1), row.getInt(2), fragment, row.getBytes(6)));
      }
      try (var delete =
          connection.prepareStatement("DELETE FROM frontier WHERE seed=? AND ordering=?")) {
        delete.setLong(1, visit.seed());
        delete.setBytes(2, visit.order());
        if (delete.executeUpdate() != 1) {
          throw new IOException("Discovery frontier changed while claiming a visit");
        }
      }
      if (visit.recursive() && directoryVisited(connection, visit)) {
        continue;
      }
      return new ClaimedVisit(visit, packageVisited(connection, visit.fragment()));
    }
  }

  private static boolean directoryVisited(Connection connection, Visit visit) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT 1 FROM visited_directories WHERE root=? AND fragment=?")) {
      query.setInt(1, visit.root());
      query.setString(2, visit.fragment());
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  private static boolean packageVisited(Connection connection, String fragment)
      throws SQLException {
    try (var query =
        connection.prepareStatement("SELECT 1 FROM visited_packages WHERE fragment=?")) {
      query.setString(1, fragment);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  static void directoryVisited(Connection connection, Visit visit, boolean complete)
      throws SQLException {
    if (complete) {
      try (var insert =
          connection.prepareStatement(
              "INSERT INTO visited_directories(root,fragment) VALUES (?,?)")) {
        insert.setInt(1, visit.root());
        insert.setString(2, visit.fragment());
        insert.executeUpdate();
      }
    }
  }

  static void packageVisited(Connection connection, String fragment, boolean complete)
      throws SQLException {
    if (complete) {
      try (var insert =
          connection.prepareStatement("INSERT INTO visited_packages(fragment) VALUES (?)")) {
        insert.setString(1, fragment);
        insert.executeUpdate();
      }
    }
  }

  static void checkEventPage(List<EventRow> events) throws IOException {
    int bytes = 0;
    if (events.size() > MAX_PAGE_ROWS) {
      throw new IOException("Too many discovery events in one page");
    }
    for (EventRow event : events) {
      bytes = Math.addExact(bytes, event.encodedBytes());
      if (event.positivePatterns().isEmpty()) {
        throw new IOException("Catalog event has no matching positive pattern");
      }
    }
    if (bytes > MAX_PAGE_BYTES) {
      throw new IOException("Discovery event page exceeds its byte limit");
    }
  }

  static void appendEvents(Connection connection, List<EventRow> events)
      throws IOException, SQLException {
    checkEventPage(events);
    try (var target =
            connection.prepareStatement(
                "INSERT INTO event_targets(label,kind,rule_class,included) VALUES (?,?,?,?)"
                    + " RETURNING sequence");
        var pattern =
            connection.prepareStatement(
                "INSERT INTO event_patterns(target,ordinal,pattern) VALUES (?,?,?)")) {
      for (EventRow event : events) {
        target.setString(1, event.label());
        target.setString(2, event.targetKind());
        target.setString(3, event.ruleClass());
        target.setInt(4, event.included() ? 1 : 0);
        long sequence;
        try (var row = target.executeQuery()) {
          if (!row.next()) {
            throw new IOException("Discovery event insert returned no identity");
          }
          sequence = row.getLong(1);
        }
        for (int i = 0; i < event.positivePatterns().size(); i++) {
          pattern.setLong(1, sequence);
          pattern.setInt(2, i);
          pattern.setInt(3, event.positivePatterns().get(i));
          pattern.addBatch();
        }
        pattern.executeBatch();
      }
    }
  }

  /** Native observer interfaces still require eager immutable results; this is not a heap bound. */
  static DiscoveryEvents events(
      Connection connection, ImmutableList<String> rawPatterns, RepositoryMapping mapping)
      throws Exception {
    var selected = ImmutableList.<ThinTarget>builder();
    var filtered = ImmutableList.<ThinTarget>builder();
    var labels = ImmutableSet.<Label>builder();
    var patterns = ImmutableSetMultimap.<String, Label>builder();
    try (var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT sequence,length(CAST(label AS BLOB)),"
                    + "length(CAST(kind AS BLOB)),coalesce(length(CAST(rule_class AS BLOB)),0),"
                    + "label,kind,rule_class,included FROM event_targets ORDER BY sequence");
        var match =
            connection.prepareStatement(
                "SELECT pattern FROM event_patterns WHERE target=? ORDER BY ordinal")) {
      while (rows.next()) {
        if (rows.getLong(2) + rows.getLong(3) + rows.getLong(4) + 24 > MAX_PAGE_BYTES) {
          throw new IOException("Stored discovery event exceeds its byte limit");
        }
        Label label = Label.parseCanonical(rows.getString(5));
        ThinTarget target = ThinTarget.fromMetadata(label, rows.getString(6), rows.getString(7));
        if (rows.getInt(8) == 0) {
          filtered.add(target);
          continue;
        }
        selected.add(target);
        labels.add(label);
        match.setLong(1, rows.getLong(1));
        try (var matches = match.executeQuery()) {
          while (matches.next()) {
            int index = matches.getInt(1);
            if (index < 0 || index >= rawPatterns.size()) {
              throw new IOException("Stored discovery event refers to an unknown input pattern");
            }
            patterns.put(rawPatterns.get(index), label);
          }
        }
      }
    }
    ImmutableList<ThinTarget> targets = selected.build();
    return new DiscoveryEvents(
        TargetParsingCompleteEvent.fromThinTargets(
            targets,
            filtered.build(),
            ImmutableList.of(),
            rawPatterns,
            targets,
            ImmutableList.of(),
            patterns.build(),
            ImmutableMap.of()),
        new LoadingPhaseCompleteEvent(labels.build(), ImmutableSet.of(), mapping));
  }
}
