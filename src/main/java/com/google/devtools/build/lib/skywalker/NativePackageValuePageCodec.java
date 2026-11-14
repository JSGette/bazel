// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.packages.NativePackageSerializer;
import com.google.devtools.build.lib.packages.PackageCodecDependencies;
import com.google.devtools.build.lib.packages.PackageCodecDependencies.SimplePackageCodecDependencies;
import com.google.devtools.build.lib.packages.RuleClassProvider;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * Bounded same-runtime pages for completed native genrule/filegroup packages.
 *
 * <p>The envelope binds the exact package key, pinned runtime/schema identity and codec registry.
 * It is not a semantic completion certificate or permission to reuse a package after inputs change.
 * Decode dependencies contain only the filesystem, native schemas and ordinary Package codec
 * dependencies; no original package, target, BUILD loader, graph or callback is captured. Ordinary
 * Label interning can still consult the runtime's global graph-backed label pool. These pages are
 * checksum-verified, internally generated same-runtime data, not an untrusted AutoRegistry parser.
 *
 * <p>The ceiling bounds encoded buffers, not decoded heap, memo tables, graph metadata, labels,
 * scheduler state or caller aliases. Encoding uses one maximum-sized buffer plus its returned copy;
 * decoding owns the input plus a bounded body copy. Live paging must separately reserve those
 * buffers and satisfy package/label ownership before eviction.
 */
public final class NativePackageValuePageCodec {
  private static final int MAGIC = 0x5357504b; // SWPK
  private static final int FORMAT = 1;
  private static final int MAXIMUM_PAGE_BYTES = 32 * 1024 * 1024;
  private static final int MAXIMUM_KEY_BYTES = 16 * 1024;
  private final FileSystem fileSystem;
  private final NativePackageSerializer serializer;
  private final ObjectCodecs codecs;
  private final int maximumBytes;
  private final String identity;
  private final byte[] identityBytes;

  public NativePackageValuePageCodec(
      FileSystem fileSystem, RuleClassProvider provider, String runtimeIdentity, int maximumBytes) {
    this.fileSystem = Objects.requireNonNull(fileSystem);
    Objects.requireNonNull(runtimeIdentity);
    if (runtimeIdentity.isEmpty()
        || runtimeIdentity.getBytes(StandardCharsets.UTF_8).length > 1024) {
      throw new IllegalArgumentException(
          "A pinned runtime/schema identity of 1..1024 bytes is required");
    }
    if (maximumBytes < 1 || maximumBytes > MAXIMUM_PAGE_BYTES) {
      throw new IllegalArgumentException(
          "native package page limit must be between 1 byte and 32 MiB");
    }
    this.maximumBytes = maximumBytes;
    serializer = new NativePackageSerializer(provider, runtimeIdentity);
    var registry =
        AutoRegistry.get()
            .getBuilder()
            .addReferenceConstant(fileSystem)
            .computeChecksum(true)
            .build();
    identity =
        "native-package-genrule-filegroup-v1:"
            + runtimeIdentity
            + ":"
            + HexFormat.of().formatHex(registry.getChecksum());
    identityBytes = identity.getBytes(StandardCharsets.UTF_8);
    codecs =
        new ObjectCodecs(
            registry,
            ImmutableClassToInstanceMap.builder()
                .put(FileSystem.class, fileSystem)
                .put(RootCodecDependencies.class, new RootCodecDependencies())
                .put(PackageCodecDependencies.class, new SimplePackageCodecDependencies(serializer))
                .build());
  }

  public String identity() {
    return identity;
  }

  public int maximumBytes() {
    return maximumBytes;
  }

  /**
   * Eligibility only; caller reports this reason and keeps unsupported values normally resident.
   */
  @Nullable
  public String unsupportedReason(PackageIdentifier key, PackageValue value) {
    Objects.requireNonNull(key);
    Objects.requireNonNull(value);
    if (value.getClass() != PackageValue.class) {
      return "PackageValue subtype or opaque state";
    }
    var pkg = value.getPackage();
    if (!pkg.getPackageIdentifier().equals(key)) {
      return "package key mismatch";
    }
    if (key.toString().getBytes(StandardCharsets.UTF_8).length > MAXIMUM_KEY_BYTES) {
      return "package key exceeds envelope limit";
    }
    if (pkg.getPackageDirectory().getFileSystem() != fileSystem) {
      return "package belongs to another filesystem";
    }
    return serializer.unsupportedReason(pkg);
  }

  public byte[] encode(PackageIdentifier key, PackageValue value) throws IOException {
    String reason = unsupportedReason(key, value);
    if (reason != null) {
      throw new IOException("unsupported package page: " + reason);
    }
    var output = new LimitedOutput(maximumBytes);
    var header = new DataOutputStream(output);
    header.writeInt(MAGIC);
    header.writeInt(FORMAT);
    writeBytes(header, identityBytes);
    writeBytes(header, key.toString().getBytes(StandardCharsets.UTF_8));
    try {
      codecs.serializeMemoizedToStream(value, output, 4096);
      return Arrays.copyOf(output.buffer, output.size);
    } catch (SerializationException | RuntimeException failure) {
      throw new IOException("could not encode native package page", failure);
    }
  }

  public PackageValue decode(PackageIdentifier key, byte[] payload) throws IOException {
    Objects.requireNonNull(key);
    Objects.requireNonNull(payload);
    if (payload.length > maximumBytes) {
      throw new IOException("native package payload exceeds configured page limit");
    }
    byte[] keyBytes = key.toString().getBytes(StandardCharsets.UTF_8);
    if (keyBytes.length > MAXIMUM_KEY_BYTES) {
      throw new IOException("package key exceeds envelope limit");
    }
    var input = new DataInputStream(new ByteArrayInputStream(payload));
    if (input.readInt() != MAGIC || input.readInt() != FORMAT) {
      throw new IOException("unknown native package page envelope");
    }
    expectBytes(input, identityBytes, "runtime/schema/registry identity");
    expectBytes(input, keyBytes, "package key");
    try {
      // ObjectCodecs.deserializeMemoized validates complete consumption, including trailing data.
      Object restored = codecs.deserializeMemoized(input.readAllBytes());
      if (!(restored instanceof PackageValue value)) {
        throw new IOException("package page contains another value type");
      }
      String reason = unsupportedReason(key, value);
      if (reason != null) {
        throw new IOException("decoded package page is unsupported: " + reason);
      }
      return value;
    } catch (SerializationException | RuntimeException failure) {
      throw new IOException("could not decode native package page", failure);
    }
  }

  private static void writeBytes(DataOutputStream output, byte[] bytes) throws IOException {
    output.writeInt(bytes.length);
    output.write(bytes);
  }

  private static void expectBytes(DataInputStream input, byte[] expected, String description)
      throws IOException {
    // Validate length before allocating, and compare exact UTF-8 bytes rather than accepting
    // replacement characters from malformed text. These lengths are bounded by constructor/key.
    if (input.readInt() != expected.length
        || !Arrays.equals(input.readNBytes(expected.length), expected)) {
      throw new IOException("native package page " + description + " mismatch");
    }
  }

  private static final class LimitedOutput extends OutputStream {
    private final byte[] buffer;
    private int size;

    LimitedOutput(int maximumBytes) {
      buffer = new byte[maximumBytes];
    }

    @Override
    public void write(int value) throws IOException {
      requireCapacity(1);
      buffer[size++] = (byte) value;
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, bytes.length);
      requireCapacity(length);
      System.arraycopy(bytes, offset, buffer, size, length);
      size += length;
    }

    private void requireCapacity(int length) throws IOException {
      if (length > buffer.length - size) {
        throw new IOException("native package payload exceeds configured page limit");
      }
    }
  }
}
