// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.actions.NativeExecutionTrace.Event;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Strict test reader. Production evidence validation additionally requires the final published
 * path.
 */
final class NativeTimingTestReader {
  record Identity(
      int kind,
      List<String> label,
      String configuration,
      List<String> platform,
      boolean transition,
      int index,
      boolean shareable) {}

  record Observation(
      Event event,
      long nanos,
      long thread,
      int spawn,
      String runner,
      Identity identity,
      Identity related) {}

  record Trace(
      String invocation,
      String clock,
      long start,
      List<Observation> events,
      boolean complete,
      long end) {}

  static Trace read(byte[] bytes) throws IOException {
    try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      require(in.readInt() == SkyWalkerNativeTimingRecorder.MAGIC);
      require(in.readInt() == SkyWalkerNativeTimingRecorder.VERSION);
      String invocation = in.readUTF();
      String clock = in.readUTF();
      long start = in.readLong();
      var events = new ArrayList<Observation>();
      int length;
      while ((length = in.readInt()) != SkyWalkerNativeTimingRecorder.FOOTER) {
        require(length > 0 && length <= 65536);
        byte[] frame = in.readNBytes(length);
        require(frame.length == length);
        try (var record = new DataInputStream(new ByteArrayInputStream(frame))) {
          int ordinal = record.readUnsignedByte();
          require(ordinal < Event.values().length);
          Event event = Event.values()[ordinal];
          long nanos = record.readLong();
          long thread = record.readLong();
          int spawn = record.readInt();
          String runner = text(record);
          Identity identity = identity(record);
          Identity related = record.readBoolean() ? identity(record) : null;
          require(record.read() == -1);
          events.add(new Observation(event, nanos, thread, spawn, runner, identity, related));
        }
      }
      boolean complete = in.readBoolean();
      require(in.readLong() == events.size());
      long end = in.readLong();
      require(in.read() == -1);
      return new Trace(invocation, clock, start, List.copyOf(events), complete, end);
    }
  }

  private static Identity identity(DataInputStream in) throws IOException {
    int kind = in.readUnsignedByte();
    require(kind == 1 || kind == 2);
    List<String> label = List.of();
    String configuration = null;
    List<String> platform = List.of();
    boolean transition = false;
    if (kind == 1) {
      label = label(in);
      configuration = in.readBoolean() ? text(in) : null;
      platform = in.readBoolean() ? label(in) : List.of();
      transition = in.readBoolean();
    }
    return new Identity(
        kind, label, configuration, platform, transition, in.readInt(), in.readBoolean());
  }

  private static List<String> label(DataInputStream in) throws IOException {
    return List.of(text(in), text(in), text(in));
  }

  private static String text(DataInputStream in) throws IOException {
    int length = in.readInt();
    require(length >= 0 && length <= in.available());
    byte[] bytes = in.readNBytes(length);
    String result = new String(bytes, StandardCharsets.UTF_8);
    require(java.util.Arrays.equals(bytes, result.getBytes(StandardCharsets.UTF_8)));
    return result;
  }

  private static void require(boolean condition) throws IOException {
    if (!condition) {
      throw new IOException("Malformed native timing evidence");
    }
  }
}
