// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.LabelSyntaxException;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.FileSystem;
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

/**
 * Canonical configuration, configured-target and action identities plus ordinary graph records.
 * Lookup identity follows native configuration checksum equality; full representatives also carry
 * options for reconstruction without a process-local checksum cache. Unsupported owner families and
 * option representations fail explicitly; action values use the external bridge. Configuration
 * representatives use the supplied finite option schema and a fresh admitted memo operation,
 * without the automatic codec registry or a live checksum cache. Bounds cover the codec's declared
 * allocation domain, not native interner retention or all JVM heap.
 */
public final class NativeActionGraphCodec implements DiskBackedProcessableGraph.Codec {
  private static final int MAGIC = 0x53574134;
  private final DiskBackedProcessableGraph.Codec ordinary;
  private final ObjectCodecRegistry optionsRegistry;
  private final FileSystem fileSystem;
  private final SerializationLimits serializationLimits;
  private final int maximumBytes;
  private final String formatId;

  public NativeActionGraphCodec(
      DiskBackedProcessableGraph.Codec ordinary,
      FileSystem fileSystem,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String runtimeIdentity,
      SerializationLimits serializationLimits,
      int maximumBytes) {
    this.ordinary = java.util.Objects.requireNonNull(ordinary);
    this.fileSystem = java.util.Objects.requireNonNull(fileSystem);
    this.serializationLimits = java.util.Objects.requireNonNull(serializationLimits);
    if (maximumBytes < 256 || maximumBytes > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Native action key ceiling must be 256B..16MiB");
    }
    this.maximumBytes = maximumBytes;
    var options = NativeBuildOptionsCodec.forSnapshots(optionClasses, runtimeIdentity);
    var registry =
        ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false).computeChecksum(true);
    NativeAnalysisObjectCodecs.addTo(registry, options);
    optionsRegistry = registry.build();
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String field :
          new String[] {
            options.formatId(),
            NativeAnalysisObjectCodecs.FORMAT,
            HexFormat.of().formatHex(optionsRegistry.getChecksum()),
            fileSystem.getClass().getName(),
            fileSystem.getDigestFunction().toString(),
            ordinary.formatId()
          }) {
        byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
      }
      formatId = "native-configured-action-keys-v4:" + HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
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
    var buffer = new BoundedOutput(Math.min(limit, maximumBytes));
    var out = new DataOutputStream(buffer);
    out.writeInt(MAGIC);
    if (key instanceof ConfiguredTargetKey target) {
      out.writeByte(2);
      writeTarget(out, buffer, target, identity);
      return buffer.finish();
    }
    if (key instanceof BuildConfigurationKey configuration) {
      out.writeByte(3);
      writeOptions(out, buffer, configuration.getOptions(), identity);
      return buffer.finish();
    }
    if (!(key instanceof ActionLookupData action)) {
      out.writeByte(0);
      int remaining = Math.min(limit, maximumBytes) - 9;
      byte[] encoded =
          identity
              ? ordinary.encodeKeyIdentity(key, remaining)
              : ordinary.encodeKey(key, remaining);
      out.writeInt(encoded.length);
      out.write(encoded);
      return buffer.finish();
    }
    if (!(action.getActionLookupKey() instanceof ConfiguredTargetKey target)) {
      throw new IOException(
          "Unsupported native action owner: " + action.getActionLookupKey().getClass().getName());
    }
    out.writeByte(1);
    out.writeInt(action.getActionIndex());
    out.writeBoolean(action.valueIsShareable());
    writeTarget(out, buffer, target, identity);
    return buffer.finish();
  }

  private void writeTarget(
      DataOutputStream out, BoundedOutput buffer, ConfiguredTargetKey target, boolean identity)
      throws IOException {
    writeText(out, target.getLabel().getCanonicalForm());
    out.writeBoolean(target.getExecutionPlatformLabel() != null);
    if (target.getExecutionPlatformLabel() != null) {
      writeText(out, target.getExecutionPlatformLabel().getCanonicalForm());
    }
    out.writeBoolean(target.shouldApplyRuleTransition());
    out.writeBoolean(target.getConfigurationKey() != null);
    if (target.getConfigurationKey() != null) {
      writeOptions(out, buffer, target.getConfigurationKey().getOptions(), identity);
    }
  }

  private void writeOptions(
      DataOutputStream out, BoundedOutput buffer, BuildOptions options, boolean identity)
      throws IOException {
    writeText(out, options.checksum());
    if (identity) {
      return;
    }
    // Avoid BuildOptions.Codec, which writes only a checksum and requires a live options map.
    try {
      NativeAnalysisObjectCodecs.operation(
              optionsRegistry, fileSystem, serializationLimits, /* snapshotValues= */ true)
          .serializeMemoizedToStream(options, buffer, 256);
    } catch (SerializationException | RuntimeException e) {
      throw new IOException("Unsupported native action configuration", e);
    }
  }

  @Override
  public SkyKey decodeKey(byte[] bytes) throws IOException {
    if (bytes.length > maximumBytes) {
      throw new IOException("Native action graph key is too large");
    }
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC) {
      throw new IOException("Unknown native action graph key format");
    }
    SkyKey result;
    int tag = in.readUnsignedByte();
    if (tag == 0) {
      int length = in.readInt();
      if (length < 0 || length != in.available()) {
        throw new IOException("Invalid delegated native key length");
      }
      result = ordinary.decodeKey(in.readNBytes(length));
    } else if (tag == 1) {
      int index = in.readInt();
      if (index < 0) {
        throw new IOException("Negative native action index");
      }
      boolean shareable = readBoolean(in);
      var owner = readTarget(in, bytes);
      result =
          shareable
              ? ActionLookupData.create(owner, index)
              : ActionLookupData.createUnshareable(owner, index);
    } else if (tag == 2) {
      result = readTarget(in, bytes);
    } else if (tag == 3) {
      result = BuildConfigurationKey.create(readOptions(in, bytes));
    } else {
      throw new IOException("Unknown native action key tag");
    }
    // Memoized options preserve their object topology, not one canonical byte representation.
    // Equal configurations can also intern to an existing representative with different sharing.
    // Strict field parsing, complete payload consumption and the checksum above establish identity.
    if (in.available() != 0) {
      throw new IOException("Trailing native action graph key data");
    }
    return result;
  }

  private ConfiguredTargetKey readTarget(DataInputStream in, byte[] record) throws IOException {
    var target = ConfiguredTargetKey.builder().setLabel(readLabel(in));
    if (readBoolean(in)) {
      target.setExecutionPlatformLabel(readLabel(in));
    }
    boolean applyTransition = readBoolean(in);
    target.setShouldApplyRuleTransition(applyTransition);
    boolean hasConfiguration = readBoolean(in);
    if (!applyTransition && !hasConfiguration) {
      throw new IOException("Final configured target requires a configuration");
    }
    if (hasConfiguration) {
      target.setConfigurationKey(BuildConfigurationKey.create(readOptions(in, record)));
    }
    return target.build();
  }

  private BuildOptions readOptions(DataInputStream in, byte[] record) throws IOException {
    String expectedChecksum = readText(in);
    if (!expectedChecksum.matches("[0-9a-f]{64}")) {
      throw new IOException("Invalid native action configuration checksum");
    }
    try {
      var operation =
          NativeAnalysisObjectCodecs.operation(
              optionsRegistry, fileSystem, serializationLimits, /* snapshotValues= */ true);
      byte[] body = operation.copyInput(record, record.length - in.available());
      in.skipNBytes(body.length);
      Object decoded = operation.deserializeMemoized(body);
      if (!(decoded instanceof BuildOptions options)) {
        throw new IOException("Invalid native action configuration record");
      }
      if (!options.checksum().equals(expectedChecksum)) {
        throw new IOException("Native action configuration checksum mismatch");
      }
      return options;
    } catch (SerializationException | RuntimeException e) {
      throw new IOException("Could not reconstruct native action configuration", e);
    }
  }

  private static boolean readBoolean(DataInputStream in) throws IOException {
    int value = in.readUnsignedByte();
    if (value > 1) {
      throw new IOException("Invalid native action boolean");
    }
    return value != 0;
  }

  private static void writeText(DataOutputStream out, String value) throws IOException {
    ByteBuffer bytes =
        StandardCharsets.UTF_8
            .newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(value));
    out.writeInt(bytes.remaining());
    if (bytes.hasArray()) {
      out.write(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining());
    } else {
      while (bytes.hasRemaining()) {
        out.writeByte(bytes.get());
      }
    }
  }

  private static Label readLabel(DataInputStream in) throws IOException {
    try {
      String text = readText(in);
      Label label = Label.parseCanonical(text);
      if (!label.getCanonicalForm().equals(text)) {
        throw new IOException("Noncanonical native action label");
      }
      return label;
    } catch (LabelSyntaxException e) {
      throw new IOException("Invalid native action label", e);
    }
  }

  private static String readText(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > in.available()) {
      throw new IOException("Invalid native action text length");
    }
    return StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(in.readNBytes(length)))
        .toString();
  }

  @Override
  public byte[] encodeValue(SkyValue value, int limit) throws IOException {
    return ordinary.encodeValue(value, limit);
  }

  @Override
  public SkyValue decodeValue(byte[] bytes) throws IOException {
    return ordinary.decodeValue(bytes);
  }

  @Override
  public byte[] encodeVersion(Version version, int limit) throws IOException {
    return ordinary.encodeVersion(version, limit);
  }

  @Override
  public Version decodeVersion(byte[] bytes) throws IOException {
    return ordinary.decodeVersion(bytes);
  }

  private static final class BoundedOutput extends OutputStream {
    private final byte[] bytes;
    private int size;

    BoundedOutput(int maximumBytes) throws IOException {
      if (maximumBytes < 9) {
        throw new IOException("Native action key exceeds record budget");
      }
      bytes = new byte[maximumBytes];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Native action key exceeds record budget");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      java.util.Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Native action key exceeds record budget");
      }
      System.arraycopy(source, offset, bytes, size, length);
      size += length;
    }

    byte[] finish() {
      return Arrays.copyOf(bytes, size);
    }
  }
}
