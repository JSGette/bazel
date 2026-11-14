// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Finite native configuration records for the experimental graph's authenticated value pages.
 *
 * <p>All audited fragments, options, details, environments, directories and cached events use one
 * admitted local memo. Readers share the exact RuntimeBinding, never a live configuration baseline.
 * A new runtime binding rejects old records even if its paths happen to be equal. This is physical
 * recovery within a live runtime, not independent semantic reuse after restart. Other value
 * families delegate explicitly to the enclosing graph's ordinary codec; configurations never fall
 * back.
 *
 * <p>The caller must serialize a quiescent value and own the encoded input/output buffers
 * (including up to two maximum-sized output arrays). Per-operation limits cover the finite codecs'
 * declared allocations. Native interners, runtime services and all-owned heap remain separate
 * admission domains. This codec does not install a production graph factory.
 */
public final class NativeConfigurationGraphCodec implements DiskBackedProcessableGraph.Codec {
  private static final byte[] MAGIC = {'S', 'W', 'C', 'G', 1};
  private static final int HEADER_BYTES = MAGIC.length + 32 + 1;
  private static final String FORMAT = "strict-native-configuration-graph-v1";

  /** One explicit owner of the exact directory/filesystem constants shared by fresh readers. */
  public static final class RuntimeBinding {
    private final FileSystem fileSystem;
    private final BlazeDirectories directories;
    private final UUID identity = UUID.randomUUID();

    public RuntimeBinding(FileSystem fileSystem, BlazeDirectories directories) {
      this.fileSystem = Objects.requireNonNull(fileSystem);
      this.directories = Objects.requireNonNull(directories);
      if (directories.getOutputBase().getFileSystem() != fileSystem) {
        throw new IllegalArgumentException(
            "Configuration runtime belongs to a different filesystem");
      }
    }
  }

  private final DiskBackedProcessableGraph.Codec ordinary;
  private final RuntimeBinding runtime;
  private final SerializationLimits limits;
  private final int maximumBytes;
  private final ObjectCodecRegistry registry;
  private final byte[] identity;

  public NativeConfigurationGraphCodec(
      DiskBackedProcessableGraph.Codec ordinary,
      RuntimeBinding runtime,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String implementationIdentity,
      SerializationLimits limits,
      int maximumBytes) {
    this.ordinary = Objects.requireNonNull(ordinary);
    this.runtime = Objects.requireNonNull(runtime);
    this.limits = Objects.requireNonNull(limits);
    if (maximumBytes < 256 || maximumBytes > (64 << 20)) {
      throw new IllegalArgumentException("Configuration graph record limit must be 256B..64MiB");
    }
    this.maximumBytes = maximumBytes;
    var options = NativeBuildOptionsCodec.forSnapshots(optionClasses, implementationIdentity);
    var builder =
        ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false).computeChecksum(true);
    NativeAnalysisObjectCodecs.addTo(builder, options);
    NativeConfigurationFragmentsCodec.registerWith(builder);
    NativeShellAndCoverageFragmentCodecs.registerWith(builder);
    NativeTestConfigurationCodec.registerWith(builder);
    NativeProtoConfigurationCodec.registerWith(builder);
    NativeAndroidConfigurationCodec.registerWith(builder);
    NativePlatformConfigurationCodec.registerWith(builder);
    NativeAppleConfigurationCodec.registerWith(builder);
    NativeCppConfigurationCodec.registerWith(builder);
    NativeJavaConfigurationCodec.registerWith(builder);
    NativeActionEnvironmentCodec.registerWith(builder);
    NativeConfigurationAuxiliaryCodecs.registerWith(builder, runtime.directories);
    NativeStarlarkConfigurationCodecs.registerWith(builder, options);
    builder.add(new NativeBuildOptionDetailsCodec(options));
    NativeBuildConfigurationValueCodec.registerWith(builder);
    registry = builder.build();
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String field :
          new String[] {
            FORMAT,
            NativeBuildConfigurationValueCodec.FORMAT,
            NativeAnalysisObjectCodecs.FORMAT,
            options.formatId(),
            NativeConfigurationFragmentsCodec.FORMAT,
            NativeShellAndCoverageFragmentCodecs.FORMAT,
            NativeTestConfigurationCodec.FORMAT,
            NativeProtoConfigurationCodec.FORMAT,
            NativeAndroidConfigurationCodec.FORMAT,
            NativePlatformConfigurationCodec.FORMAT,
            NativeAppleConfigurationCodec.FORMAT,
            NativeCppConfigurationCodec.FORMAT,
            NativeJavaConfigurationCodec.FORMAT,
            NativeActionEnvironmentCodec.FORMAT,
            NativeConfigurationAuxiliaryCodecs.FORMAT,
            NativeStarlarkConfigurationCodecs.FORMAT,
            HexFormat.of().formatHex(registry.getChecksum()),
            ordinary.formatId(),
            runtime.identity.toString(),
            runtime.fileSystem.getClass().getName(),
            runtime.fileSystem.getDigestFunction().toString()
          }) {
        byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
      }
      identity = digest.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  @Override
  public String formatId() {
    return FORMAT + ":" + HexFormat.of().formatHex(identity);
  }

  @Override
  public byte[] encodeKey(SkyKey key, int limit) throws IOException {
    return ordinary.encodeKey(key, limit);
  }

  @Override
  public byte[] encodeKeyIdentity(SkyKey key, int limit) throws IOException {
    return ordinary.encodeKeyIdentity(key, limit);
  }

  @Override
  public SkyKey decodeKey(byte[] bytes) throws IOException {
    return ordinary.decodeKey(bytes);
  }

  @Override
  public byte[] encodeVersion(Version version, int limit) throws IOException {
    return ordinary.encodeVersion(version, limit);
  }

  @Override
  public Version decodeVersion(byte[] bytes) throws IOException {
    return ordinary.decodeVersion(bytes);
  }

  @Override
  public byte[] encodeValue(SkyValue value, int limit) throws IOException {
    Objects.requireNonNull(value);
    int bound = Math.min(limit, maximumBytes);
    if (bound < HEADER_BYTES) {
      throw new IOException("Configuration graph envelope exceeds record budget");
    }
    var out = new BoundedOutput(bound);
    out.write(MAGIC);
    out.write(identity);
    if (value instanceof BuildConfigurationValue) {
      out.write(1);
      try {
        NativeAnalysisObjectCodecs.operation(registry, runtime.fileSystem, limits, true)
            .serializeMemoizedToStream(value, out, 256);
      } catch (SerializationException | RuntimeException e) {
        throw new IOException("Cannot encode finite native configuration", e);
      }
    } else {
      out.write(0);
      out.write(ordinary.encodeValue(value, bound - HEADER_BYTES));
    }
    return out.finish();
  }

  @Override
  public SkyValue decodeValue(byte[] bytes) throws IOException {
    if (bytes == null || bytes.length < HEADER_BYTES || bytes.length > maximumBytes) {
      throw new IOException("Configuration graph record length is outside its bound");
    }
    for (int i = 0; i < MAGIC.length; i++) {
      if (bytes[i] != MAGIC[i]) {
        throw new IOException("Unknown configuration graph record format");
      }
    }
    for (int i = 0; i < identity.length; i++) {
      if (bytes[MAGIC.length + i] != identity[i]) {
        throw new IOException("Configuration graph schema or runtime binding differs");
      }
    }
    int tag = Byte.toUnsignedInt(bytes[HEADER_BYTES - 1]);
    if (tag == 0) {
      SkyValue value = ordinary.decodeValue(Arrays.copyOfRange(bytes, HEADER_BYTES, bytes.length));
      if (value instanceof BuildConfigurationValue) {
        throw new IOException("Configuration graph record bypassed its finite codec");
      }
      return value;
    }
    if (tag != 1) {
      throw new IOException("Unknown configuration graph value kind");
    }
    try {
      var operation =
          NativeAnalysisObjectCodecs.operation(registry, runtime.fileSystem, limits, true);
      Object value = operation.deserializeMemoized(operation.copyInput(bytes, HEADER_BYTES));
      if (!(value instanceof BuildConfigurationValue configuration)) {
        throw new IOException("Configuration graph record has the wrong root value");
      }
      return configuration;
    } catch (SerializationException | RuntimeException e) {
      throw new IOException("Cannot decode finite native configuration", e);
    }
  }

  private static final class BoundedOutput extends OutputStream {
    private final byte[] bytes;
    private int size;

    BoundedOutput(int capacity) {
      bytes = new byte[capacity];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Configuration graph value exceeds record budget");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Configuration graph value exceeds record budget");
      }
      System.arraycopy(source, offset, bytes, size, length);
      size += length;
    }

    byte[] finish() {
      return Arrays.copyOf(bytes, size);
    }
  }
}
