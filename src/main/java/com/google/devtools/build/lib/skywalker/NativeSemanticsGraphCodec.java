// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.packages.semantics.BuildLanguageOptions.Utf8EnforcementMode;
import com.google.devtools.build.lib.skyframe.PrecomputedValue;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.Version;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import net.starlark.java.eval.StarlarkSemantics;

/**
 * Exact base Starlark semantics observations for the experimental graph.
 *
 * <p>The stored non-default map is preserved without inventing option defaults. Runtime subclasses
 * (including PathMapper's alternate builtin-manager cache key), callbacks, mutable containers and
 * unknown types are rejected. Known immutable string lists and Bazel's UTF-8 enforcement enum are
 * explicit types. Encoded and collection ceilings do not claim total decoded-heap accounting.
 */
public final class NativeSemanticsGraphCodec implements DiskBackedProcessableGraph.Codec {
  private static final int MAGIC = 0x53574d31;
  private static final int KEY = 1;
  private static final int VALUE = 2;
  private static final Class<?> EMPTY_IMMUTABLE_LIST = List.of().getClass();
  private static final Class<?> SMALL_IMMUTABLE_LIST = List.of("").getClass();
  private final DiskBackedProcessableGraph.Codec ordinary;
  private final int maximumBytes;

  public NativeSemanticsGraphCodec(DiskBackedProcessableGraph.Codec ordinary, int maximumBytes) {
    this.ordinary = Objects.requireNonNull(ordinary);
    if (maximumBytes < 256 || maximumBytes > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Semantics ceiling must be 256B..16MiB");
    }
    this.maximumBytes = maximumBytes;
  }

  @Override
  public String formatId() {
    return "native-starlark-semantics-v1:" + ordinary.formatId();
  }

  @Override
  public byte[] encodeKey(SkyKey key, int limit) throws IOException {
    return encodeKey(key, limit, false);
  }

  @Override
  public byte[] encodeKeyIdentity(SkyKey key, int limit) throws IOException {
    return encodeKey(key, limit, true);
  }

  private byte[] encodeKey(SkyKey key, int limit, boolean identity) throws IOException {
    var buffer = output(KEY, limit);
    var out = new DataOutputStream(buffer);
    if (key.equals(PrecomputedValue.STARLARK_SEMANTICS.getKey())) {
      out.writeByte(1);
    } else {
      out.writeByte(0);
      writeBytes(
          out,
          identity
              ? ordinary.encodeKeyIdentity(key, buffer.remaining() - 4)
              : ordinary.encodeKey(key, buffer.remaining() - 4));
    }
    return buffer.finish();
  }

  @Override
  public SkyKey decodeKey(byte[] bytes) throws IOException {
    var in = input(KEY, bytes);
    SkyKey key =
        switch (in.readUnsignedByte()) {
          case 0 -> ordinary.decodeKey(readBytes(in));
          case 1 -> PrecomputedValue.STARLARK_SEMANTICS.getKey();
          default -> throw new IOException("Unknown semantics key tag");
        };
    requireEnd(in);
    return key;
  }

  @Override
  public byte[] encodeValue(SkyValue value, int limit) throws IOException {
    var buffer = output(VALUE, limit);
    var out = new DataOutputStream(buffer);
    if (!(value instanceof PrecomputedValue precomputed)
        || !(precomputed.get() instanceof StarlarkSemantics semantics)) {
      out.writeByte(0);
      writeBytes(out, ordinary.encodeValue(value, buffer.remaining() - 4));
      return buffer.finish();
    }
    if (semantics.getClass() != StarlarkSemantics.class) {
      throw new IOException("Unsupported runtime StarlarkSemantics subclass/cache-key behavior");
    }
    out.writeByte(1);
    ImmutableMap<String, Object> entries = semantics.getNonDefaultValuesForSerialization();
    if (entries.size() > buffer.remaining() / 6) {
      throw new IOException("Semantics entry count exceeds record budget");
    }
    out.writeInt(entries.size());
    String previous = null;
    for (var entry : entries.entrySet()) {
      String name = entry.getKey();
      if (name.isEmpty() || (previous != null && previous.compareTo(name) >= 0)) {
        throw new IOException("Semantics entries must be nonempty and strictly ordered");
      }
      validateBooleanEntry(name, entry.getValue());
      writeText(out, buffer, name);
      writeOption(out, buffer, entry.getValue());
      previous = name;
    }
    return buffer.finish();
  }

  private static void validateBooleanEntry(String name, Object value) throws IOException {
    char prefix = name.charAt(0);
    if ((prefix == '+' || prefix == '-')
        && (!(value instanceof Boolean bool) || bool == (prefix == '+'))) {
      throw new IOException("Noncanonical prefixed boolean semantics entry");
    }
  }

  private static void writeOption(DataOutputStream out, BoundedOutput buffer, Object value)
      throws IOException {
    if (value instanceof Boolean bool) {
      out.writeByte(0);
      out.writeBoolean(bool);
    } else if (value instanceof Integer integer) {
      out.writeByte(1);
      out.writeInt(integer);
    } else if (value instanceof Long number) {
      out.writeByte(2);
      out.writeLong(number);
    } else if (value instanceof String text) {
      out.writeByte(3);
      writeText(out, buffer, text);
    } else if (value instanceof Utf8EnforcementMode mode) {
      out.writeByte(4);
      out.writeByte(
          switch (mode) {
            case OFF -> 0;
            case WARNING -> 1;
            case ERROR -> 2;
          });
    } else if (value instanceof ImmutableList<?>
        || value.getClass() == EMPTY_IMMUTABLE_LIST
        || value.getClass() == SMALL_IMMUTABLE_LIST) {
      List<?> list = (List<?>) value;
      if (list.size() > (buffer.remaining() - 5) / 4) {
        throw new IOException("Semantics list count exceeds record budget");
      }
      out.writeByte(5);
      out.writeInt(list.size());
      for (Object item : list) {
        if (!(item instanceof String text)) {
          throw new IOException("Only immutable string lists are supported semantics options");
        }
        writeText(out, buffer, text);
      }
    } else {
      throw new IOException("Unsupported semantics option type: " + value.getClass().getName());
    }
  }

  @Override
  public SkyValue decodeValue(byte[] bytes) throws IOException {
    var in = input(VALUE, bytes);
    int tag = in.readUnsignedByte();
    if (tag == 0) {
      SkyValue value = ordinary.decodeValue(readBytes(in));
      requireEnd(in);
      return value;
    }
    if (tag != 1) {
      throw new IOException("Unknown semantics value tag");
    }
    int count = in.readInt();
    if (count < 0 || count > in.available() / 6) {
      throw new IOException("Invalid semantics entry count");
    }
    var entries = ImmutableMap.<String, Object>builderWithExpectedSize(count);
    String previous = null;
    for (int i = 0; i < count; i++) {
      String name = readText(in);
      if (name.isEmpty() || (previous != null && previous.compareTo(name) >= 0)) {
        throw new IOException("Semantics entries must be nonempty and strictly ordered");
      }
      Object value = readOption(in);
      validateBooleanEntry(name, value);
      entries.put(name, value);
      previous = name;
    }
    requireEnd(in);
    try {
      return new PrecomputedValue(
          StarlarkSemantics.fromNonDefaultValuesForSerialization(entries.buildOrThrow()));
    } catch (IllegalArgumentException e) {
      throw new IOException("Invalid semantics observation", e);
    }
  }

  private static Object readOption(DataInputStream in) throws IOException {
    return switch (in.readUnsignedByte()) {
      case 0 -> {
        int value = in.readUnsignedByte();
        if (value > 1) {
          throw new IOException("Noncanonical semantics boolean");
        }
        yield value != 0;
      }
      case 1 -> in.readInt();
      case 2 -> in.readLong();
      case 3 -> readText(in);
      case 4 ->
          switch (in.readUnsignedByte()) {
            case 0 -> Utf8EnforcementMode.OFF;
            case 1 -> Utf8EnforcementMode.WARNING;
            case 2 -> Utf8EnforcementMode.ERROR;
            default -> throw new IOException("Unknown semantics UTF-8 enforcement mode");
          };
      case 5 -> {
        int count = in.readInt();
        if (count < 0 || count > in.available() / 4) {
          throw new IOException("Invalid semantics list count");
        }
        var list = ImmutableList.<String>builderWithExpectedSize(count);
        for (int i = 0; i < count; i++) {
          list.add(readText(in));
        }
        yield list.build();
      }
      default -> throw new IOException("Unknown semantics option tag");
    };
  }

  @Override
  public byte[] encodeVersion(Version version, int limit) throws IOException {
    return ordinary.encodeVersion(version, limit);
  }

  @Override
  public Version decodeVersion(byte[] bytes) throws IOException {
    return ordinary.decodeVersion(bytes);
  }

  private BoundedOutput output(int kind, int limit) throws IOException {
    var buffer = new BoundedOutput(Math.min(limit, maximumBytes));
    var out = new DataOutputStream(buffer);
    out.writeInt(MAGIC);
    out.writeByte(kind);
    return buffer;
  }

  private DataInputStream input(int kind, byte[] bytes) throws IOException {
    if (bytes.length > maximumBytes) {
      throw new IOException("Semantics record exceeds ceiling");
    }
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC || in.readUnsignedByte() != kind) {
      throw new IOException("Unknown semantics record format");
    }
    return in;
  }

  private static void requireEnd(DataInputStream in) throws IOException {
    if (in.available() != 0) {
      throw new IOException("Trailing semantics record data");
    }
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > in.available()) {
      throw new IOException("Invalid semantics field length");
    }
    return in.readNBytes(length);
  }

  private static void writeText(DataOutputStream out, BoundedOutput buffer, String text)
      throws IOException {
    if (text.length() > buffer.remaining() - 4) {
      throw new IOException("Semantics text exceeds record budget");
    }
    ByteBuffer encoded =
        ByteBuffer.allocate((int) Math.min(buffer.remaining() - 4, 3L * text.length()));
    var encoder =
        StandardCharsets.UTF_8
            .newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    var result = encoder.encode(CharBuffer.wrap(text), encoded, true);
    if (result.isError()) {
      result.throwException();
    }
    if (result.isOverflow()) {
      throw new IOException("Semantics text exceeds record budget");
    }
    var flush = encoder.flush(encoded);
    if (flush.isError()) {
      flush.throwException();
    }
    if (flush.isOverflow()) {
      throw new IOException("Semantics text exceeds record budget");
    }
    out.writeInt(encoded.position());
    out.write(encoded.array(), 0, encoded.position());
  }

  private static String readText(DataInputStream in) throws IOException {
    return StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(readBytes(in)))
        .toString();
  }

  private static final class BoundedOutput extends OutputStream {
    private final byte[] bytes;
    private int size;

    BoundedOutput(int limit) throws IOException {
      if (limit < 6) {
        throw new IOException("Semantics record exceeds budget");
      }
      bytes = new byte[limit];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Semantics record exceeds budget");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Semantics record exceeds budget");
      }
      System.arraycopy(source, offset, bytes, size, length);
      size += length;
    }

    int remaining() {
      return bytes.length - size;
    }

    byte[] finish() {
      return Arrays.copyOf(bytes, size);
    }
  }
}
