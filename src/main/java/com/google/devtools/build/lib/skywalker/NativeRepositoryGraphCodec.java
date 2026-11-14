// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.cmdline.LabelSyntaxException;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Exact repository-directory observations for native filesystem consumers of the disk graph.
 *
 * <p>Decoded successes and failures retain the native NotComparableSkyValue contract: a refetch
 * must advance the version even when its directory is equal. This does not implement repository
 * fetching, repository mappings, or the remaining repository-function dependency closure. All roots
 * use the supplied filesystem; encoding and decoding perform no filesystem reads.
 */
public final class NativeRepositoryGraphCodec implements DiskBackedProcessableGraph.Codec {
  private static final int MAGIC = 0x53575231;
  private static final int KEY = 1;
  private static final int VALUE = 2;
  private final DiskBackedProcessableGraph.Codec ordinary;
  private final FileSystem fileSystem;
  private final int maximumBytes;
  private final String formatId;

  public NativeRepositoryGraphCodec(
      DiskBackedProcessableGraph.Codec ordinary, FileSystem fileSystem, int maximumBytes) {
    this.ordinary = Objects.requireNonNull(ordinary);
    this.fileSystem = Objects.requireNonNull(fileSystem);
    if (maximumBytes < 256 || maximumBytes > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Repository ceiling must be 256B..16MiB");
    }
    this.maximumBytes = maximumBytes;
    try {
      formatId =
          "native-repository-directory-v1:"
              + HexFormat.of()
                  .formatHex(
                      MessageDigest.getInstance("SHA-256")
                          .digest(ordinary.formatId().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  @Override
  public String formatId() {
    return formatId;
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
    if (key instanceof RepositoryDirectoryValue.Key repositoryKey) {
      out.writeByte(1);
      RepositoryName repository = repositoryKey.argument();
      writeRepositoryName(out, buffer, repository.getName());
      out.writeBoolean(repository.isVisible());
      if (!repository.isVisible()) {
        writeRepositoryName(out, buffer, repository.getContextRepoIfNotVisible().getName());
        writeText(out, buffer, repository.getDidYouMeanSuffix());
      }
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
    SkyKey key;
    switch (in.readUnsignedByte()) {
      case 0 -> key = ordinary.decodeKey(readBytes(in));
      case 1 -> {
        RepositoryName repository = repositoryName(readText(in));
        if (!readBoolean(in)) {
          repository = repository.toNonVisible(repositoryName(readText(in)), readText(in));
        }
        key = RepositoryDirectoryValue.key(repository);
      }
      default -> throw new IOException("Unknown repository key tag");
    }
    requireEnd(in);
    return key;
  }

  @Override
  public byte[] encodeValue(SkyValue value, int limit) throws IOException {
    var buffer = output(VALUE, limit);
    var out = new DataOutputStream(buffer);
    if (value instanceof RepositoryDirectoryValue.Success success) {
      out.writeByte(1);
      Root root = success.root();
      if (root.getFileSystem() != fileSystem) {
        throw new IOException("Repository root belongs to another filesystem");
      }
      out.writeBoolean(root.isAbsolute());
      if (!root.isAbsolute()) {
        String path = root.asPath().getPathString();
        validateAbsolutePath(path);
        writeText(out, buffer, path);
      }
      out.writeBoolean(success.excludeFromVendoring());
    } else if (value instanceof RepositoryDirectoryValue.Failure failure) {
      out.writeByte(2);
      writeText(out, buffer, failure.errorMsg());
    } else {
      out.writeByte(0);
      writeBytes(out, ordinary.encodeValue(value, buffer.remaining() - 4));
    }
    return buffer.finish();
  }

  @Override
  public SkyValue decodeValue(byte[] bytes) throws IOException {
    var in = input(VALUE, bytes);
    SkyValue value;
    switch (in.readUnsignedByte()) {
      case 0 -> value = ordinary.decodeValue(readBytes(in));
      case 1 -> {
        Root root;
        if (readBoolean(in)) {
          root = Root.absoluteRoot(fileSystem);
        } else {
          String path = readText(in);
          validateAbsolutePath(path);
          root = Root.fromPath(fileSystem.getPath(path));
        }
        value = new RepositoryDirectoryValue.Success(root, readBoolean(in));
      }
      case 2 -> value = new RepositoryDirectoryValue.Failure(readText(in));
      default -> throw new IOException("Unknown repository value tag");
    }
    requireEnd(in);
    return value;
  }

  private static void validateAbsolutePath(String path) throws IOException {
    PathFragment fragment = PathFragment.create(path);
    if (!fragment.isAbsolute()
        || !fragment.getPathString().equals(path)
        || path.indexOf('\0') >= 0) {
      throw new IOException("Noncanonical repository root path");
    }
  }

  private static void writeRepositoryName(DataOutputStream out, BoundedOutput buffer, String name)
      throws IOException {
    repositoryName(name);
    writeText(out, buffer, name);
  }

  private static RepositoryName repositoryName(String name) throws IOException {
    try {
      return RepositoryName.create(name);
    } catch (LabelSyntaxException e) {
      throw new IOException("Invalid repository name", e);
    }
  }

  private static boolean readBoolean(DataInputStream in) throws IOException {
    return switch (in.readUnsignedByte()) {
      case 0 -> false;
      case 1 -> true;
      default -> throw new IOException("Noncanonical repository boolean");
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
      throw new IOException("Repository record exceeds ceiling");
    }
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC || in.readUnsignedByte() != kind) {
      throw new IOException("Unknown repository record format");
    }
    return in;
  }

  private static void requireEnd(DataInputStream in) throws IOException {
    if (in.available() != 0) {
      throw new IOException("Trailing repository record data");
    }
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > in.available()) {
      throw new IOException("Invalid repository field length");
    }
    return in.readNBytes(length);
  }

  private static void writeText(DataOutputStream out, BoundedOutput buffer, String text)
      throws IOException {
    if (text.length() > buffer.remaining() - 4) {
      throw new IOException("Repository text exceeds record budget");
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
      throw new IOException("Repository text exceeds record budget");
    }
    var flush = encoder.flush(encoded);
    if (flush.isError()) {
      flush.throwException();
    }
    if (flush.isOverflow()) {
      throw new IOException("Repository text exceeds record budget");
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
        throw new IOException("Repository record exceeds budget");
      }
      bytes = new byte[limit];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Repository record exceeds budget");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Repository record exceeds budget");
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
